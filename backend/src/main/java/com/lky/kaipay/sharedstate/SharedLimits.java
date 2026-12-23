package com.lky.kaipay.sharedstate;

import java.time.Duration;
import java.util.List;

/** Counts attempts together with the other instances. Each instance also keeps its own count, so losing this is bounded. */
@FunctionalInterface
public interface SharedLimits {
    /** One instance needs no shared count. */
    SharedLimits NONE = (window, budgets) -> Duration.ZERO;

    /**
     * Takes one attempt from every budget, or from none of them if one is used up.
     *
     * @return zero if the attempt was taken, otherwise the time until the first used-up budget starts again
     * @throws SharedStateUnavailableException if nobody knows
     */
    Duration take(Duration window, List<Budget> budgets);

    record Budget(String name, int limit) {}
}
