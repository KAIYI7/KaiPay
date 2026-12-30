package com.lky.experimental.bridge;

import static org.assertj.core.api.Assertions.*;
import java.io.BufferedReader;
import java.lang.ref.WeakReference;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the gateway process prints about requests that Tomcat rejects or cannot read. It runs in a JVM of its own: once
 * Tomcat's classes are loaded they keep their loggers alive, so an earlier test in the same JVM would hide a lost level.
 */
class PayerGatewayLogTest {
    private static final String SECRET = "leak-marker", END = "Connection: close\r\n\r\n";

    @Test @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void malformedRequestsNeverReachTheOutputEvenAfterGarbageCollection(@TempDir Path directory) throws Exception {
        Map<String, String> requests = new LinkedHashMap<>(); // raw request -> expected status
        requests.put("GET /" + SECRET + "\\b HTTP/1.1\r\nHost: local\r\n", "400");
        requests.put("GET /checkout?secret=" + SECRET + "|\"def HTTP/1.1\r\nHost: local\r\n", "400");
        requests.put("GET(" + SECRET + " /checkout HTTP/1.1\r\nHost: local\r\n", "400");
        requests.put("GET /checkout HTTP/1.1\r\nHost: " + SECRET + "/x\r\n", "400");
        requests.put("GET /checkout HTTP/1.1\r\nHost: local:" + SECRET + "\r\n", "400");
        requests.put("GET http://" + SECRET + "../checkout HTTP/1.1\r\nHost: " + SECRET + "..\r\n", "400");
        requests.put("GET /checkout HTTP/1.1\r\nHost: local\r\nX(" + SECRET + ": 1\r\n", "400");
        // Tomcat skips a cookie that it cannot read and still serves the page, but would print that cookie.
        requests.put("GET /checkout HTTP/1.1\r\nHost: local\r\nCookie: access=" + SECRET + "\"x\r\n", "200");

        // A file, not a pipe: a full pipe would block the gateway while it answers.
        Path errors = directory.resolve("errors.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                // Tomcat normally prints the first such message and hides later ones. Print each of them here.
                "-Dorg.apache.juli.logging.UserDataHelper.CONFIG=INFO_ALL",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-cp", System.getProperty("java.class.path"), GatewayProcess.class.getName()).redirectError(errors.toFile()).start();
        // A read from a stalled process can't be interrupted, so the process itself gets a time limit.
        CompletableFuture.delayedExecutor(45, TimeUnit.SECONDS).execute(process::destroyForcibly);
        try (BufferedReader reader = process.inputReader()) {
            String port = reader.readLine(); // the only line this process prints itself
            assertThat(port).as(Files.readString(errors, StandardCharsets.ISO_8859_1)).matches("[0-9]+");
            for (var request : requests.entrySet())
                assertThat(raw(Integer.parseInt(port), request.getKey() + END)).as(request.getKey()).startsWith("HTTP/1.1 " + request.getValue());
            process.getOutputStream().close(); // the gateway process stops at the end of its input
            String output = reader.lines().collect(Collectors.joining("\n"));
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            output += Files.readString(errors, StandardCharsets.ISO_8859_1);
            assertThat(process.exitValue()).as(output).isZero();
            // Tomcat's own start message proves that its INFO messages do arrive here.
            assertThat(output).contains("http-nio-127.0.0.1").doesNotContain(SECRET);
        } finally { process.destroyForcibly(); }
    }

    private static String raw(int port, String request) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(8000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII)); socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static final class GatewayProcess {
        public static void main(String[] args) throws Exception {
            try (var gateway = new PayerGateway(0, 1)) { // no request of this test reaches a backend
                var collected = new WeakReference<>(new Object());
                while (collected.get() != null) System.gc();
                gateway.start();
                System.out.println(gateway.port());
                while (System.in.read() != -1) { /* wait for the end of the input */ }
            }
        }
    }
}
