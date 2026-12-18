package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import com.autovoice.safety.ContentRules.Category;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Small local multi-label intent model. Fit independent logistic heads once from the
 * packaged labelled sentences. No customer traffic enters the corpus. Synonyms share
 * a concept, and pair features capture relationships independent of word order.
 */
final class SemanticClassifier {
    static final String VERSION = "intent-1";
    private static final int WINDOW = 48;
    private static final Category[] LABELS = Category.values();
    private final Map<String, Integer> terms = new HashMap<>();
    private final int dimensions;
    private final double[][] weights;
    private record Sample(int[] features, String label) {}

    SemanticClassifier() {
        var concepts = lines("concepts.txt");
        dimensions = concepts.size();
        if (dimensions > 63 || dimensions == 0) throw new IllegalStateException("invalid feature count");
        for (int index = 0; index < dimensions; index++) {
            for (String alias : concepts.get(index).split("\\s+")) {
                String term = ContentRules.compact(alias);
                if (term.isEmpty()) throw new IllegalStateException("empty feature");
                var previous = terms.put(term, index);
                if (previous != null && previous != index) throw new IllegalStateException("ambiguous feature");
            }
        }
        weights = new double[LABELS.length][1 + dimensions + dimensions * dimensions];
        var data = new ArrayList<Sample>();
        for (String row : lines("training.txt")) {
            String[] parts = row.split(" ", 2);
            if (!"ALLOW".equals(parts[0])) Category.valueOf(parts[0]);
            long mask = 0;
            for (var hit : hits(ContentRules.compact(parts[1])).values()) mask |= hit;
            if (mask == 0) throw new IllegalStateException("empty training features: " + row);
            data.add(new Sample(features(mask), parts[0]));
        }
        fit(data);
    }

    private static List<String> lines(String name) {
        try (var input = SemanticClassifier.class.getResourceAsStream("/safety/" + name)) {
            return new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8)
                    .lines().map(String::strip).filter(s -> !s.isEmpty() && !s.startsWith("#")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // Keep a sparse index of concept positions. A long neutral prefix cannot dilute a short clause.
    private NavigableMap<Integer, Long> hits(String text) {
        var result = new TreeMap<Integer, Long>();
        terms.forEach((term, index) -> {
            for (int i = text.indexOf(term); i >= 0; i = text.indexOf(term, i + 1))
                result.merge(i, 1L << index, (a, b) -> a | b);
        });
        return result;
    }

    private int[] features(long mask) {
        int n = Long.bitCount(mask);
        int[] vector = new int[1 + n + n * (n - 1) / 2]; // feature zero is the intercept
        int at = 1;
        for (long x = mask; x != 0; x &= x - 1) {
            int i = Long.numberOfTrailingZeros(x);
            vector[at++] = 1 + i;
            for (long y = x & (x - 1); y != 0; y &= y - 1)
                vector[at++] = 1 + dimensions + i * dimensions + Long.numberOfTrailingZeros(y);
        }
        return vector;
    }

    private static double score(double[] head, int[] features) {
        double sum = 0;
        for (int i : features) sum += head[i];
        return sum;
    }

    private void fit(List<Sample> samples) {
        // Deterministic full-batch gradient steps, with L2 regularization except on the intercept.
        for (Category label : LABELS) {
            double[] head = weights[label.ordinal()];
            double[] gradient = new double[head.length];
            for (int step = 0; step < 300; step++) {
                Arrays.fill(gradient, 0);
                for (Sample row : samples) {
                    double expected = label.name().equals(row.label()) ? 1 : 0;
                    double error = expected - 1 / (1 + Math.exp(-score(head, row.features())));
                    for (int i : row.features()) gradient[i] += error;
                }
                for (int i = 0; i < head.length; i++)
                    head[i] += .08 * (gradient[i] - (i == 0 ? 0 : .04 * head[i]));
            }
        }
    }

    Set<Category> classify(String text) {
        var hits = hits(text);
        if (hits.size() < 2) return Set.of();
        var labels = EnumSet.noneOf(Category.class);
        long previous = 0;
        for (int start : hits.keySet()) {
            long mask = 0;
            for (long hit : hits.subMap(start, true, start + WINDOW, false).values()) mask |= hit;
            if (mask != previous && Long.bitCount(mask) >= 2) {
                int[] vector = features(mask);
                for (Category label : LABELS)
                    if (score(weights[label.ordinal()], vector) >= 0) labels.add(label);
            }
            previous = mask;
        }
        return Set.copyOf(labels);
    }
}
