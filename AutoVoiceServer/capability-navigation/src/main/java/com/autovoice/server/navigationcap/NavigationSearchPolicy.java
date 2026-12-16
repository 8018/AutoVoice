package com.autovoice.server.navigationcap;

/** Immutable limits shared by all invocations of one published capability. */
public record NavigationSearchPolicy(int recallLimit, int detailLimit, int railLimit,
                                     int referenceRadiusMeters, int vehicleRadiusMeters,
                                     int minimumIntervalMs, int backoffMs) {
    public static final NavigationSearchPolicy DEFAULT = new NavigationSearchPolicy(20, 5, 25, 5000, 50000, 400, 1000);

    public NavigationSearchPolicy {
        check("recallLimit", recallLimit, 100);
        check("detailLimit", detailLimit, 25);
        check("railLimit", railLimit, 100);
        check("referenceRadiusMeters", referenceRadiusMeters, 50000);
        check("vehicleRadiusMeters", vehicleRadiusMeters, 50000);
        check("minimumIntervalMs", minimumIntervalMs, 10000);
        check("backoffMs", backoffMs, 60000);
    }

    private static void check(String name, int value, int max) {
        if (value < 1 || value > max) throw new IllegalArgumentException(name + " outside 1.." + max);
    }
}
