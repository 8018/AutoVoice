package com.autovoice.server.gateway;

/** Keep the original instance for callbacks. Legacy audio may have no wire segment ID. */
record TurnRef(long epoch, String utteranceId, String segmentId, String requestId, long order) {}
