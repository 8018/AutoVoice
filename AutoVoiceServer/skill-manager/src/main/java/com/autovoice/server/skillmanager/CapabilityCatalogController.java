package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.tools.FunctionTool.CapabilityDescriptor;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Project one verified installation, without source schemas, endpoint details or prompts. */
@RestController
public class CapabilityCatalogController {
    private final RuntimeManifestClient runtime;

    public CapabilityCatalogController(RuntimeManifestClient runtime) {
        this.runtime = runtime;
    }

    public record Catalog(List<CapabilityDescriptor> capabilities, List<RuntimeManifest.Binding> bindings,
                          Map<String, Long> revisions) {}

    @GetMapping("/api/admin/capabilities")
    public ResponseEntity<Catalog> catalog() {
        var manifest = runtime.installation();
        var revisions = new LinkedHashMap<String, Long>();
        manifest.sources().forEach(source -> revisions.put(source.id(), source.revision()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Catalog(manifest.capabilities(), manifest.bindings(), revisions));
    }
}
