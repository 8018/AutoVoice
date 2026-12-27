package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Optional;

/** A plan is complete before it reaches admission. Generic questions still require the model to emit 1. */
public record TravelPlan(String city, int days) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public TravelPlan {
        if (city == null || city.isBlank() || city.codePointCount(0, city.length()) > 30 || days < 1 || days > 3) {
            throw new IllegalArgumentException("invalid travel plan");
        }
        city = city.strip();
    }

    public static Optional<TravelPlan> fromTool(String json) {
        if (json == null) return Optional.empty();
        try {
            var args = JSON.readTree(json);
            if (args == null || !args.isObject() || args.size() != 2) return Optional.empty();
            return parse(args.path("city").textValue(), args.path("days").numberValue());
        } catch (IOException invalid) {
            return Optional.empty();
        }
    }

    public static Optional<TravelPlan> fromIntent(Intent intent) {
        if (intent == null || !"travel".equals(intent.domain()) || !"plan_guide".equals(intent.intent())
                || intent.slots().size() != 2) return Optional.empty();
        var city = intent.slots().get("city");
        var days = intent.slots().get("days");
        if (city == null || !"string".equals(city.type()) || city.unit() != null
                || days == null || !"number".equals(days.type()) || days.unit() != null) return Optional.empty();
        return parse(city.value(), days.value());
    }

    private static Optional<TravelPlan> parse(Object city, Object days) {
        if (!(city instanceof String name) || !(days instanceof Number number)) return Optional.empty();
        try {
            return Optional.of(new TravelPlan(name, new BigDecimal(number.toString()).intValueExact()));
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }
}
