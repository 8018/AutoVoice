package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.StudioStore.JSON;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.io.IOException;

/** Integrity-checked decoding independent of the manager store and runtime. */
final class ManifestCodec {
    private ManifestCodec() {}

    static RuntimeManifest parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            RuntimeManifest manifest = JSON.readValue(json, RuntimeManifest.class);
            return manifest != null && manifest.intact() ? manifest : null;
        } catch (IOException e) { return null; }
    }
}
