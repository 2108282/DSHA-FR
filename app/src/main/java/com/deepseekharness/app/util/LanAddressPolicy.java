package com.deepseekharness.app.util;

import java.util.List;
import java.util.Locale;

/** Matches the backend LAN selector: WLAN/WiFi, Ethernet, then radio; RFC1918 IPv4 only. */
public final class LanAddressPolicy {
    private LanAddressPolicy() {}

    public static final class Candidate {
        public final String interfaceName;
        public final String address;
        public final boolean internal;

        public Candidate(String interfaceName, String address, boolean internal) {
            this.interfaceName = interfaceName;
            this.address = address;
            this.internal = internal;
        }
    }

    public static String select(List<Candidate> candidates) {
        Candidate best = null;
        if (candidates == null) return null;
        for (Candidate candidate : candidates) {
            if (candidate == null || candidate.internal || tier(candidate.interfaceName) < 0
                    || privateIpv4(candidate.address) < 0) continue;
            if (best == null || compare(candidate, best) < 0) best = candidate;
        }
        return best == null ? null : best.address;
    }

    private static int compare(Candidate a, Candidate b) {
        int result = Integer.compare(tier(a.interfaceName), tier(b.interfaceName));
        if (result == 0) result = a.interfaceName.compareTo(b.interfaceName);
        if (result == 0) result = Long.compare(privateIpv4(a.address), privateIpv4(b.address));
        return result;
    }

    private static int tier(String name) {
        if (name == null) return -1;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("wlan") || lower.startsWith("wifi")) return 0;
        if (lower.startsWith("eth")) return 1;
        if (lower.startsWith("radio")) return 2;
        return -1;
    }

    private static long privateIpv4(String address) {
        if (address == null) return -1;
        String[] octets = address.split("\\.", -1);
        if (octets.length != 4) return -1;
        int[] bytes = new int[4];
        long value = 0;
        for (int i = 0; i < 4; i++) {
            if (!octets[i].matches("0|[1-9][0-9]{0,2}")) return -1;
            bytes[i] = Integer.parseInt(octets[i]);
            if (bytes[i] > 255) return -1;
            value = (value << 8) | bytes[i];
        }
        return bytes[0] == 10 || (bytes[0] == 172 && bytes[1] >= 16 && bytes[1] <= 31)
                || (bytes[0] == 192 && bytes[1] == 168) ? value : -1;
    }
}
