package com.lky.kaipay.common.config;

import com.lky.kaipay.common.observability.FailureDiagnostics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@EnableScheduling
@Slf4j
public class SchedulingConfig {
    // Includes transaction completion failures outside the scheduled method body.
    @Bean ThreadPoolTaskSchedulerCustomizer safeScheduledFailures() {
        return scheduler -> scheduler.setErrorHandler(SchedulingConfig::reportFailure);
    }
    @Bean SimpleAsyncTaskSchedulerCustomizer safeAsyncScheduledFailures() {
        return scheduler -> scheduler.setErrorHandler(SchedulingConfig::reportFailure);
    }
    /** A thread of its own: a slow search for unfinished payments must not delay the publisher. */
    @Bean ThreadPoolTaskScheduler recoveryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("recovery-");
        scheduler.setErrorHandler(SchedulingConfig::reportFailure);
        return scheduler;
    }
    private static void reportFailure(Throwable failure) {
        log.error("Scheduled task failed: {}", FailureDiagnostics.summary(failure));
        // Repeating tasks retain the framework's default continue-after-failure behavior.
    }
}
