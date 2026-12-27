package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;

import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.List;
import java.util.Map;

/** Local reads only. Commands and observations validate exactly the same durable evidence. */
interface ReleaseReadView {
    void requireTransaction();
    ReleaseView release(long seq);
    List<ReleaseView> releases();
    long latestReleaseSeq();
    long releaseWatermark();
    ReleaseWatermark releaseWatermark(long seq);
    String setting(String key, String fallback);
    Map<String, Long> revocationWatermarks();
    ConnectionRevision connectionRevision(String id, int revision);
    boolean migrationAllowed();
    RuntimeManifest activeManifest();
    RuntimeManifest manifestForHash(String hash);
    String promptForManifest(RuntimeManifest manifest, String scope);
    PlatformManifests.Prompt publishedPrompt(RuntimeManifest manifest, String scope);
}
