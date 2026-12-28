package com.autovoice.server.skillmcp;

import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Parser approvals are source and tool revision specific. */
public record ReadPolicy(String verification, boolean independentReads, boolean weekdayCondition,
                         Clock clock, Set<Source> approved, Set<Source> dayNightForecasts) {
    public record Source(String id, long revision, String tool, long toolRevision) {}
    static final ReadPolicy OFF = new ReadPolicy("off", false, false, Clock.systemUTC(), Set.of());
    public ReadPolicy(String verification, boolean independentReads, boolean weekdayCondition,
                      Clock clock, Set<Source> approved) {
        this(verification, independentReads, weekdayCondition, clock, approved, Set.of());
    }

    public ReadPolicy {
        Objects.requireNonNull(clock);
        approved = Set.copyOf(approved);
        dayNightForecasts = dayNightForecasts.stream().filter(approved::contains).collect(Collectors.toUnmodifiableSet());
        independentReads &= "enforce".equals(verification);
        weekdayCondition &= independentReads;
    }
    boolean observe() { return "observe".equals(verification); }
    boolean enabled() { return !approved.isEmpty() && (observe() || "enforce".equals(verification)); }

    public static ReadPolicy replay(String verification, boolean independentReads, boolean weekdayCondition, Clock clock) {
        return new ReadPolicy(verification, independentReads, weekdayCondition, clock, Set.of(
                new Source("weather-src", 1, "maps_weather", 1),
                new Source("datetime-src", 1, "get_current_datetime", 1)));
    }
}
