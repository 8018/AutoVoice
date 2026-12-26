package com.autovoice.server.skillmcp;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Shared policy for historical URLs and independent query credentials (query:name + env:/file:). */
public final class EndpointCredentials {
    private EndpointCredentials() {}

    private static URI endpoint(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getHost() != null && ("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) return uri;
        } catch (IllegalArgumentException | NullPointerException invalid) { /* opaque */ }
        return null;
    }

    public static boolean sensitive(String url) {
        URI uri = endpoint(url);
        return uri == null || uri.getRawQuery() != null || uri.getRawUserInfo() != null || uri.getRawFragment() != null;
    }

    public static String clean(String url) {
        URI uri = endpoint(url);
        if (uri == null) return "";
        String authority = uri.getRawAuthority();
        return uri.getScheme() + "://" + authority.substring(authority.lastIndexOf('@') + 1) + uri.getRawPath();
    }

    public static String mask(String url) {
        return url == null || url.isBlank() || !sensitive(url) ? url : clean(url) + "?****";
    }

    public static boolean query(String header) {
        return header != null && header.startsWith("query:");
    }

    public static String inject(String url, String header, String secret) {
        if (!query(header)) return url;
        if (!header.matches("query:[A-Za-z0-9_.~-]+") || sensitive(url) || secret == null || secret.isBlank())
            throw new IllegalArgumentException("invalid query credential");
        return url + "?" + header.substring(6) + "=" + URLEncoder.encode(secret, StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    /** Compare values across carriers, even when a query is reordered, renamed or escaped. */
    public static Set<String> values(String url, String reference) {
        var values = new HashSet<String>();
        if (reference != null && !reference.isBlank()) values.add(reference.strip());
        if (url == null || url.isBlank()) return values;
        URI uri = endpoint(url);
        if (uri == null) {
            values.add(url);
            return values;
        }
        if (uri.getUserInfo() != null) Collections.addAll(values, uri.getUserInfo().split(":"));
        if (uri.getFragment() != null) values.add(uri.getFragment());
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("[&;]")) {
                String value = pair.substring(pair.indexOf('=') + 1);
                values.add(URLDecoder.decode(value, StandardCharsets.UTF_8).strip());
                values.add(URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8).strip());
            }
        }
        values.remove("");
        return values;
    }
}
