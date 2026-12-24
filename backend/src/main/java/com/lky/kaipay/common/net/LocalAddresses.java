package com.lky.kaipay.common.net;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Addresses of servers on this computer that a merchant may name: up to four exact origins, listed by the operator, each
 * followed by a simple path. An empty list allows nothing.
 */
public record LocalAddresses(List<String> origins) {
    private static final Pattern ORIGIN = Pattern.compile("http://127\\.0\\.0\\.1:([1-9][0-9]{0,4})");
    private static final Pattern PATH = Pattern.compile("/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]*");

    /** configured is the comma-separated value of property. KaiPay's own ports are refused. */
    public static LocalAddresses of(String property, String configured, Set<Integer> ownPorts) {
        List<String> origins = Arrays.stream(configured.split(",", -1)).map(String::strip).toList();
        if (origins.size() > 4 || origins.stream().distinct().count() != origins.size()) {
            throw new IllegalStateException(property + " needs one to four different origins");
        }
        for (String origin : origins) {
            var parts = ORIGIN.matcher(origin);
            if (!parts.matches() || Integer.parseInt(parts.group(1)) > 65_535 || ownPorts.contains(Integer.parseInt(parts.group(1)))) {
                throw new IllegalStateException("Each origin in " + property + " must be exactly http://127.0.0.1:<port>, and not a port of KaiPay itself");
            }
        }
        return new LocalAddresses(origins);
    }

    /** Compares text, so no other spelling of an address can pass. Refuses anything but a listed origin and a simple path. */
    public boolean allows(String url) {
        return url != null && origins.stream().anyMatch(origin -> url.startsWith(origin)
                && url.length() - origin.length() <= 255 && PATH.matcher(url.substring(origin.length())).matches());
    }
}
