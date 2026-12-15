package com.autovoice.server.skillmanager;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Expose only the status and digests to the administration UI. */
@RestController
public class RuntimeStatusController {
    private final RuntimeManifestClient client;
    public RuntimeStatusController(RuntimeManifestClient client) { this.client = client; }

    @GetMapping("/api/admin/runtime")
    public RuntimeManifestClient.Status status() { return client.status(); }
}
