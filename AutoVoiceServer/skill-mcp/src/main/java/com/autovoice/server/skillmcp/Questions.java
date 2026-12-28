package com.autovoice.server.skillmcp;

import java.time.DayOfWeek;
import java.util.List;

/** A negative offset excludes that question. An open weather question without a city needs clarification. */
record Questions(int dateOffset, boolean weekday, int weatherOffset, List<String> cities,
                 boolean compareHigh, DayOfWeek condition, String fixedReply, boolean umbrellaAdvice) {
    Questions(int dateOffset, boolean weekday, int weatherOffset, List<String> cities,
              boolean compareHigh, DayOfWeek condition) {
        this(dateOffset, weekday, weatherOffset, cities, compareHigh, condition, null, false);
    }
    static Questions withoutTools(String reply) { return new Questions(-1, false, 0, List.of(), false, null, reply, false); }
    Questions withUmbrellaAdvice() {
        return new Questions(dateOffset, weekday, weatherOffset, cities, compareHigh, condition, fixedReply, true);
    }
    boolean dateOnly() { return weatherOffset < 0; }
    boolean needsMetric() { return cities.size() == 2 && !compareHigh; }
    Questions { cities = List.copyOf(cities); }
}
