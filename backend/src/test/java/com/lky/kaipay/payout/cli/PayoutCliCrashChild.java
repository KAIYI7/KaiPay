package com.lky.kaipay.payout.cli;

import com.lky.kaipay.payout.domain.Payout;
import com.lky.kaipay.payout.domain.PayoutStatus;
import com.lky.kaipay.payout.repository.PayoutRepository;
import com.lky.kaipay.payout.service.PayoutService;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Disposable child process: stops with Runtime.halt (no shutdown hooks, no context close) between payout steps.
 * The database connection comes from DB_URL, DB_USERNAME and DB_PASSWORD, as for the real command.
 */
public final class PayoutCliCrashChild {
    public static void main(String[] args) throws Exception {
        Instant cutoff = Instant.parse(args[0]);
        switch (args[1]) {
            case "AFTER_CREATE" -> {
                int status = PayoutCli.execute(new String[]{"create", "--cutoff", cutoff.toString()}, List.of(),
                        Clock.systemUTC(), System.out, System.err);
                Runtime.getRuntime().halt(status == 0 ? 19 : 3);
            }
            case "MID_SETTLE" -> {
                var context = PayoutCli.start(List.of());
                Payout first = context.getBean(PayoutRepository.class).findByCutoffOrderByIdAsc(cutoff).stream()
                        .filter(p -> p.getStatus() == PayoutStatus.PENDING).findFirst().orElseThrow();
                context.getBean(PayoutService.class).complete(first.getId(), PayoutStatus.PAID);
                Runtime.getRuntime().halt(19);
            }
            default -> Runtime.getRuntime().halt(4);
        }
    }
}
