package com.deepseekharness.app.util;

import java.net.URI;
import java.util.Locale;

/** WebView navigation stays within the configured HTTP origin and mount, not just its host. */
public final class DshNavigationPolicy {
    private DshNavigationPolicy() {}

    public static boolean isInternal(String configuredUrl, String targetUrl) {
        URI base = parseHttp(configuredUrl);
        if (base == null || targetUrl == null || targetUrl.isEmpty()) return false;
        try {
            URI target = parseHttp(base.resolve(new URI(targetUrl)).toString());
            if (target == null || !base.getScheme().equalsIgnoreCase(target.getScheme())
                    || !base.getHost().equalsIgnoreCase(target.getHost())
                    || port(base) != port(target)) return false;
            String mount = path(base);
            String destination = path(target);
            return mount != null && destination != null && ("/".equals(mount)
                    || destination.equals(mount) || destination.startsWith(mount + "/"));
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Root-relative app home; strips credentials without losing a reverse proxy mount. */
    public static String homePath(String configuredUrl) {
        URI base = parseHttp(configuredUrl);
        String mount = base == null ? null : path(base);
        return mount == null || "/".equals(mount) ? "/" : mount + "/";
    }

    private static URI parseHttp(String value) {
        if (value == null || value.isEmpty() || value.indexOf('\\') >= 0) return null;
        try {
            URI uri = new URI(value);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            return uri;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    private static String path(URI uri) {
        String raw = uri.getRawPath();
        if (raw == null || raw.isEmpty()) return "/";
        // Fail closed on parser/proxy ambiguities: encoded separators/dots, duplicate slashes,
        // or traversal may be decoded/normalised differently by WebView and the remote proxy.
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e")
                || raw.contains("//") || raw.indexOf(';') >= 0) return null;
        for (String segment : raw.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) return null;
        }
        while (raw.length() > 1 && raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
        return raw;
    }
}
