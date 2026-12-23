package com.lky.kaipay.sharedstate;

public final class SharedStateFixtures {
    private SharedStateFixtures() {}
    public static SharedStateUnavailableException outage() { return new SharedStateUnavailableException("test outage", null); }
}
