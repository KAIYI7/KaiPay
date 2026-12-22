package com.lky.kaipay.merchant.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lky.kaipay.integration.IntegrationKeyStore;
import com.lky.kaipay.merchant.domain.MerchantStatus;
import com.lky.kaipay.merchant.service.MerchantLifecycleService;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.Attribution;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.ChangeResult;
import com.lky.kaipay.merchant.service.MerchantLifecycleService.MerchantRef;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.PrintStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.LogManager;

/**
 * Explicit operator command for simulated merchants and their API keys; not an endpoint or startup task. It starts no
 * Spring context, server or worker.
 *
 * <p>The database connection comes from DB_URL, DB_USERNAME and DB_PASSWORD. Output is one JSON line of identifiers
 * and statuses. The operator name is recorded as given, not authenticated. Exit status: 0 done; 1 the command failed
 * and its result is unknown; 2 refused, nothing changed.
 */
public final class MerchantCli {

    static final String USAGE = """
            Usage:
              create --name <name> --operator <name> --reason <CODE> [--allow-duplicate-name]
              suspend --merchant <uuid> --operator <name> --reason <CODE>
              reactivate --merchant <uuid> --from <SUSPENDED|INACTIVE> --operator <name> --reason <CODE>
              deactivate --merchant <uuid> --from <ACTIVE|SUSPENDED> --operator <name> --reason <CODE>
              revoke-keys --merchant <uuid> --operator <name> --reason <CODE>
            Operator: 1 to 100 letters, digits, '_' or '-'. Reason: 1 to 40 of A-Z and '_'.""";
    private static final String REVOKE_KEYS = "revoke-keys";
    private static final String DUPLICATE_FLAG = "--allow-duplicate-name";
    private static final Duration LOCK_TIMEOUT = Duration.ofSeconds(10);

    private MerchantCli() {
    }

    public static void main(String[] args) {
        // No Spring Boot startup configures logging here, and the library default prints SQL and the URL to stdout.
        LoggingSystem.get(MerchantCli.class.getClassLoader()).setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.OFF);
        // The PostgreSQL driver logs through java.util.logging, which prints a malformed URL to stderr.
        LogManager.getLogManager().reset();
        int status = execute(args, System.getenv(), LOCK_TIMEOUT, System.out, System.err);
        if (status != 0) {
            System.exit(status);
        }
    }

    /** name is set for create only, merchantId for all others, from and to for a status change only. */
    private record Command(String verb, String name, boolean allowDuplicateName, UUID merchantId, MerchantStatus from,
                           MerchantStatus to, Attribution by) {
    }

    static int execute(String[] args, Map<String, String> environment, Duration lockTimeout, PrintStream out, PrintStream err) {
        Command command;
        try {
            command = parse(args);
        } catch (IllegalArgumentException invalid) {
            err.println(USAGE);
            return 2;
        }
        SingleConnectionDataSource database = null;
        try {
            database = new SingleConnectionDataSource(required(environment, "DB_URL"),
                    required(environment, "DB_USERNAME"), required(environment, "DB_PASSWORD"), true);
            JdbcTemplate jdbc = new JdbcTemplate(database);
            // Never wait indefinitely behind another transaction.
            jdbc.execute("SET lock_timeout = " + lockTimeout.toMillis());
            jdbc.execute("SET statement_timeout = 30000");
            var transactions = new DataSourceTransactionManager(database);
            var merchants = new MerchantLifecycleService(jdbc, transactions);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("command", command.verb());
            boolean done = switch (command.verb()) {
                case "create" -> create(merchants, command, summary);
                case REVOKE_KEYS -> revokeKeys(new IntegrationKeyStore(jdbc), new TransactionTemplate(transactions), command, summary);
                default -> changeStatus(merchants, command, summary);
            };
            out.println(new ObjectMapper().writeValueAsString(summary));
            if (!done) {
                err.println("Refused: nothing was changed. See the result.");
            }
            return done ? 0 : 2;
        } catch (Exception failure) {
            // Never render exception messages, SQL, row values or credentials.
            err.println("Merchant command did not complete and its result is unknown. "
                    + "Check the merchant before running it again.");
            return 1;
        } finally {
            if (database != null) {
                database.destroy();
            }
        }
    }

    private static boolean create(MerchantLifecycleService merchants, Command command, Map<String, Object> summary) {
        // Catches an accidental repeat. It is a check, not a constraint: two commands at the same moment can both pass.
        List<MerchantRef> existing = command.allowDuplicateName() ? List.of() : merchants.findByName(command.name());
        if (!existing.isEmpty()) {
            summary.put("result", "NAME_EXISTS");
            summary.put("existing", existing.stream().map(MerchantCli::view).toList());
            return false;
        }
        summary.put("result", "CREATED");
        summary.putAll(view(merchants.create(command.name(), command.by())));
        return true;
    }

    private static boolean changeStatus(MerchantLifecycleService merchants, Command command, Map<String, Object> summary) {
        var change = merchants.changeStatus(command.merchantId(), command.from(), command.to(), command.by());
        summary.put("result", change.result().name());
        summary.put("merchantId", command.merchantId().toString());
        if (change.status() != null) {
            summary.put("status", change.status().name());
        }
        return change.result() == ChangeResult.CHANGED;
    }

    /** Works for a suspended merchant too, whose users can't sign in to it and revoke their own keys. */
    private static boolean revokeKeys(IntegrationKeyStore keys, TransactionTemplate transactions, Command command,
                                      Map<String, Object> summary) {
        Optional<List<String>> revoked = transactions.execute(status ->
                keys.revokeAll(command.merchantId(), command.by().actor(), command.by().reasonCode()));
        List<String> keyIds = revoked.orElse(List.of());
        summary.put("result", revoked.isEmpty() ? "NOT_FOUND" : keyIds.isEmpty() ? "NO_ACTIVE_KEYS" : "REVOKED");
        summary.put("merchantId", command.merchantId().toString());
        summary.put("keyIds", keyIds);
        return !keyIds.isEmpty();
    }

    private static Map<String, Object> view(MerchantRef merchant) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("merchantId", merchant.merchantId().toString());
        if (merchant.customerId() != null) {
            view.put("customerId", merchant.customerId().toString());
        }
        view.put("status", merchant.status().name());
        return view;
    }

    private static Command parse(String[] args) {
        String verb = args.length == 0 ? "" : args[0];
        Set<String> expected = switch (verb) {
            case "create" -> Set.of("--name", "--operator", "--reason");
            case "suspend", REVOKE_KEYS -> Set.of("--merchant", "--operator", "--reason");
            case "reactivate", "deactivate" -> Set.of("--merchant", "--from", "--operator", "--reason");
            default -> throw new IllegalArgumentException("Unknown command");
        };
        Map<String, String> options = new HashMap<>();
        boolean allowDuplicateName = false;
        for (int i = 1; i < args.length; i++) {
            if (verb.equals("create") && args[i].equals(DUPLICATE_FLAG) && !allowDuplicateName) {
                allowDuplicateName = true;
            } else if (!expected.contains(args[i]) || i + 1 >= args.length || args[i + 1].startsWith("--")
                    || options.put(args[i], args[++i]) != null) {
                throw new IllegalArgumentException("Unexpected, repeated or incomplete option");
            }
        }
        if (!options.keySet().equals(expected)) {
            throw new IllegalArgumentException("Missing option");
        }
        var by = new Attribution(options.get("--operator"), options.get("--reason"));
        if (verb.equals("create")) {
            return new Command(verb, MerchantLifecycleService.normalizeName(options.get("--name")), allowDuplicateName,
                    null, null, null, by);
        }
        UUID merchantId = UUID.fromString(options.get("--merchant"));
        if (!merchantId.toString().equalsIgnoreCase(options.get("--merchant"))) {
            throw new IllegalArgumentException("Merchant ID must be a full UUID");
        }
        if (verb.equals(REVOKE_KEYS)) {
            return new Command(verb, null, false, merchantId, null, null, by);
        }
        // Suspending always starts from ACTIVE. The others have two possible starts, so the operator names one.
        MerchantStatus from = verb.equals("suspend") ? MerchantStatus.ACTIVE : MerchantStatus.valueOf(options.get("--from"));
        MerchantStatus to = switch (verb) {
            case "suspend" -> MerchantStatus.SUSPENDED;
            case "reactivate" -> MerchantStatus.ACTIVE;
            default -> MerchantStatus.INACTIVE;
        };
        if (!from.canTransitionTo(to)) {
            throw new IllegalArgumentException("Not an allowed change");
        }
        return new Command(verb, null, false, merchantId, from, to, by);
    }

    private static String required(Map<String, String> environment, String key) {
        String value = environment.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing " + key);
        }
        return value;
    }
}
