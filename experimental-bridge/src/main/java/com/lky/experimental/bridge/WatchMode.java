package com.lky.experimental.bridge;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Chooses the beans of a process: either everything about checkouts, or only the watches. BridgeAccess validates the value. */
final class WatchMode {
    static final String PROPERTY = "bridge.integration.observed-watches";
    private WatchMode() {}
    static boolean on(Environment env) { return "true".equals(env.getProperty(PROPERTY, "")); }
    static final class On implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) { return on(context.getEnvironment()); }
    }
    static final class Off implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) { return !on(context.getEnvironment()); }
    }
}
