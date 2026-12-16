package com.autovoice.server.telemetry;

record QualityWindow(String device, long from, long to) {
    QualityWindow {
        if (device != null && device.isBlank()) device = null;
        if (from < 0 || to <= from || to - from > 604800000L) throw new IllegalArgumentException();
    }
}
