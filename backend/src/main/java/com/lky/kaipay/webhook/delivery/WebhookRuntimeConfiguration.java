package com.lky.kaipay.webhook.delivery;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Clock;
import java.util.Set;

@Configuration
public class WebhookRuntimeConfiguration {
    @Bean WebhookSecrets webhookSecrets(JdbcTemplate jdbc,Environment env){
        // The local-demo mode never sends to an operator-enrolled endpoint, so it doesn't load their secrets either.
        return new WebhookSecrets(jdbc,localDemo(env)?"":env.getProperty("kaipay.webhooks.secret-directory",""));
    }
    /** Empty unless the local-demo mode is on, which needs the local profile, a loopback address and listed origins. */
    @Bean LocalWebhookOrigins localWebhookOrigins(Environment env){
        if(!localDemo(env))return LocalWebhookOrigins.none();
        if(!env.acceptsProfiles(Profiles.of("local"))||!Set.of("127.0.0.1","::1","localhost").contains(env.getProperty("server.address","")))
            throw new IllegalStateException("The local-demo webhook mode requires the local profile and a loopback bind address");
        return LocalWebhookOrigins.of(env.getProperty("kaipay.webhooks.local-demo.origins",""),env.getProperty("server.port",Integer.class,8080));
    }
    @Bean PortalWebhookSecrets portalWebhookSecrets(LocalWebhookOrigins origins,Environment env){
        return origins.enabled()?PortalWebhookSecrets.load(env.getProperty("kaipay.webhooks.secret-directory","")):PortalWebhookSecrets.none();
    }
    @Bean LocalWebhookTransport localWebhookTransport(LocalWebhookOrigins origins){return new LocalWebhookTransport(origins);}
    @Bean WebhookWorker webhookWorker(WebhookDeliveryStore store,WebhookSecrets secrets,LocalWebhookOrigins origins,
                                      PortalWebhookSecrets portalSecrets,LocalWebhookTransport local){
        return origins.enabled()?WebhookWorker.localDemo(store,portalSecrets,local,Clock.systemUTC())
                :new WebhookWorker(store,secrets,new PinnedWebhookTransport(),Clock.systemUTC());
    }
    private static boolean localDemo(Environment env){
        String mode=env.getProperty("kaipay.webhooks.mode","disabled");
        if(!Set.of("disabled","local-demo").contains(mode))
            throw new IllegalStateException("Nonlocal webhook activation requires separate operational approval; local fixtures are test-only");
        return "local-demo".equals(mode);
    }
    @Bean(name="webhookScheduler") ThreadPoolTaskScheduler webhookScheduler(){return scheduler("webhook-worker-");}
    // Explicit default keeps existing outbox work off the webhook scheduler when Boot backs off auto-configuration.
    @Bean(name="taskScheduler") @org.springframework.context.annotation.Primary
    ThreadPoolTaskScheduler taskScheduler(){return scheduler("task-");}
    private static ThreadPoolTaskScheduler scheduler(String prefix){
        var scheduler=new ThreadPoolTaskScheduler();scheduler.setPoolSize(1);scheduler.setThreadNamePrefix(prefix);
        scheduler.setErrorHandler(e->org.slf4j.LoggerFactory.getLogger(WebhookRuntimeConfiguration.class)
                .error("Scheduled task failed: {}",com.lky.kaipay.common.observability.FailureDiagnostics.summary(e)));
        return scheduler;
    }
}
