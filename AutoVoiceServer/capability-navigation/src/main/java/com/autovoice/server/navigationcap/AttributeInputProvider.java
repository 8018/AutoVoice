package com.autovoice.server.navigationcap;

import com.autovoice.server.navigation.NavigationAttributeVerifier.*;
import java.time.Clock;
import java.util.function.Function;

/** Future authoritative adapter. Ordinary map name/category and model output cannot implement this authority. */
record AttributeInputProvider(Function<Query, Snapshot> current, Clock clock) {
    static final AttributeInputProvider UNAVAILABLE = new AttributeInputProvider(query -> null, Clock.systemUTC());
}
