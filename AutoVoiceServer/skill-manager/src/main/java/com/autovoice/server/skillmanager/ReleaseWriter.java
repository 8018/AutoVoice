package com.autovoice.server.skillmanager;

import static com.autovoice.server.skillmanager.SkillPlatformModel.*;
import com.autovoice.server.contracts.skill.RuntimeManifest;
import java.util.List;

/** The sole insertion path. Pins, release and target evidence commit or roll back together. */
record ReleaseWriter(SkillPlatformStore store) {
    ReleaseView create(RuntimeManifest manifest, Long parentSeq, String baseHash, String candidateHash,
                       String status, Long rollbackTargetSeq, String reason, String actor, String sessionId,
                       String idempotencyKey, String sourceCandidateHash, List<String> targets) {
        if (manifest == null || !manifest.intact() || manifest.releaseId().isBlank())
            throw SkillPlatformRules.conflict("发布清单无效");
        return store.legacy().withinTransaction(() -> {
            new ConnectionPinWriter(store).freeze(manifest);
            return store.releaseStore().createRelease(manifest.releaseId(), parentSeq, baseHash, candidateHash,
                    manifest.contentHash(), canonical(manifest), status, rollbackTargetSeq, reason, actor,
                    sessionId, idempotencyKey, sourceCandidateHash, targets);
        });
    }
}
