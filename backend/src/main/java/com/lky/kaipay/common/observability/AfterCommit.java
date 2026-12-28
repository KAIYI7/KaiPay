package com.lky.kaipay.common.observability;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** For log lines that say something was done: a transaction that rolls back, for example after a lost race, must not leave one. */
public final class AfterCommit {
    private AfterCommit() {}

    /** Runs at once without a transaction. The line must not fail: its caller would get the exception although the work is committed. */
    public static void log(Runnable line) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            line.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                line.run();
            }
        });
    }
}
