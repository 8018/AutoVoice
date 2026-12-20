package com.autovoice.server.navigation;

import java.util.regex.Pattern;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Objects;
import java.util.stream.Collectors;

/** City prefixes recognized in navigation destinations and explicit search scope. */
public final class NavigationCity {
    private NavigationCity() {}
    public static final Pattern PREFIX = loadPrefixes();

    private static Pattern loadPrefixes() {
        var source = Objects.requireNonNull(NavigationCity.class.getResourceAsStream("/navigation/prefecture-cities.txt"));
        try (var reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
            String names = reader.lines().filter(name -> !name.isBlank() && !name.startsWith("#"))
                    .sorted(Comparator.comparingInt(String::length).reversed())
                    .map(Pattern::quote).collect(Collectors.joining("|"));
            return Pattern.compile("^(" + names + ")(?:市)?(?:的)?(.+)$|^([\\p{IsHan}]{2,10}?市)(?:的)?(.+)$");
        } catch (java.io.IOException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }
}
