package com.lky.kaipay;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Stands between KaiPay and the test database and takes the database away at one exact statement: every connection
 * breaks and new ones are refused until {@link #restore()}. It reads PostgreSQL's message format, so the driver must
 * not use TLS or named prepared statements, whose later executions carry no SQL. {@link #jdbcUrl()} sees to both.
 */
public final class BreakablePostgresProxy implements AutoCloseable {

    public enum Break {
        /** The statement never reaches the server and the connections are reset. */
        BEFORE_STATEMENT,
        /** The server carries the statement out, but the connections are reset before its answer arrives. */
        ANSWER_LOST,
        /** The server ends the sessions itself, as in a restart, and says so with SQLSTATE 57P01. */
        SERVER_SHUTDOWN
    }

    /** Applies once, to the first statement containing {@code statement} in a transaction that also ran {@code earlier}. */
    private record Trigger(String earlier, String statement, Break how, CountDownLatch broken) {}

    private final PostgreSQLContainer database;
    private final ServerSocket listener;
    private final Set<Link> links = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Trigger> armed = new AtomicReference<>();
    private volatile boolean down;

    public BreakablePostgresProxy(PostgreSQLContainer database) {
        this.database = database;
        try {
            listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
        Thread.ofVirtual().start(this::accept);
    }

    public String jdbcUrl() {
        return "jdbc:postgresql://127.0.0.1:" + listener.getLocalPort() + "/" + database.getDatabaseName()
                + "?sslmode=disable&prepareThreshold=0";
    }

    public CountDownLatch breakAt(String earlier, String statement, Break how) {
        var trigger = new Trigger(earlier, statement, how, new CountDownLatch(1));
        armed.set(trigger);
        return trigger.broken();
    }

    public void restore() {
        armed.set(null);
        down = false;
    }

    @Override public void close() throws IOException {
        listener.close();
        cutAll();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                if (down) { client.close(); continue; }
                var link = new Link(client, new Socket());
                links.add(link);
                try {
                    link.server.connect(new InetSocketAddress(database.getHost(), database.getMappedPort(5432)), 5000);
                    link.server.setTcpNoDelay(true);
                    client.setTcpNoDelay(true);
                } catch (IOException refused) {
                    link.cut();
                    continue;
                }
                if (down) { link.cut(); continue; }
                Thread.ofVirtual().start(link::fromClient);
                Thread.ofVirtual().start(link::fromServer);
            } catch (IOException ignored) {
                // The listener was closed.
            }
        }
    }

    private void cutAll() {
        links.forEach(Link::cut);
    }

    private final class Link {
        private final Socket client;
        private final Socket server;
        private volatile int processId;
        private volatile Trigger withholdAnswer;
        private volatile boolean discardStatements;
        private String transaction = "";

        private Link(Socket client, Socket server) { this.client = client; this.server = server; }

        private void fromClient() {
            try (client; server) {
                var in = new DataInputStream(client.getInputStream());
                var out = new DataOutputStream(new BufferedOutputStream(server.getOutputStream()));
                // The startup message is the only one without a type.
                int startup = in.readInt();
                out.writeInt(startup);
                out.write(in.readNBytes(startup - 4));
                out.flush();
                for (int type = in.read(); type >= 0; type = in.read()) {
                    int length = in.readInt();
                    byte[] body = in.readNBytes(length - 4);
                    String sql = sql(type, body);
                    if (sql != null) {
                        transaction = sql.startsWith("begin") ? "" : transaction + sql + ";";
                        Trigger trigger = armed.get();
                        if (trigger != null && sql.contains(trigger.statement())
                                && (trigger.earlier() == null || transaction.contains(trigger.earlier()))
                                && armed.compareAndSet(trigger, null)) {
                            breakNow(trigger);
                        }
                    }
                    if (discardStatements) continue;
                    out.writeByte(type);
                    out.writeInt(length);
                    out.write(body);
                    out.flush();
                }
            } catch (IOException ignored) {
                // Either side closed the connection.
            } finally {
                links.remove(this);
            }
        }

        private void fromServer() {
            try {
                var in = new DataInputStream(server.getInputStream());
                var out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream()));
                for (int type = in.read(); type >= 0; type = in.read()) {
                    int length = in.readInt();
                    byte[] body = in.readNBytes(length - 4);
                    if (type == 'K') processId = ByteBuffer.wrap(body).getInt();
                    Trigger trigger = withholdAnswer;
                    if (trigger != null) {
                        // ReadyForQuery: the server has finished, so a commit is now durable.
                        if (type != 'Z') continue;
                        down = true;
                        cutAll();
                        trigger.broken().countDown();
                        return;
                    }
                    out.writeByte(type);
                    out.writeInt(length);
                    out.write(body);
                    out.flush();
                }
                // Lets the driver read the server's last words before it notices the end.
                client.shutdownOutput();
            } catch (IOException ignored) {
                // Either side closed the connection.
            }
        }

        private void breakNow(Trigger trigger) {
            switch (trigger.how()) {
                case BEFORE_STATEMENT -> {
                    down = true;
                    cutAll();
                    trigger.broken().countDown();
                }
                case ANSWER_LOST -> withholdAnswer = trigger;
                case SERVER_SHUTDOWN -> {
                    down = true;
                    discardStatements = true;
                    terminate(links.stream().map(link -> link.processId).toList());
                    trigger.broken().countDown();
                }
            }
        }

        private void cut() {
            try {
                client.setSoLinger(true, 0);
            } catch (IOException ignored) {
                // Already closed.
            }
            try (client; server) {
                links.remove(this);
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    private void terminate(List<Integer> processIds) {
        try (var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
             var statement = connection.prepareStatement("SELECT pg_terminate_backend(?)")) {
            for (int processId : processIds) {
                statement.setInt(1, processId);
                statement.execute();
            }
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** The text of a Parse or Query message, in lower case and with single spaces; null for any other message. */
    private static String sql(int type, byte[] body) {
        if (type != 'P' && type != 'Q') return null;
        int start = 0;
        if (type == 'P') while (body[start++] != 0) { /* skip the statement's name */ }
        int end = start;
        while (body[end] != 0) end++;
        return new String(body, start, end - start, StandardCharsets.UTF_8).strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
