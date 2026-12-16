package com.autovoice.server.skillmanager;

import com.autovoice.server.safety.SafetyPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SafetyPolicyStoreTest {
    @Test void concurrentEditorsCannotOverwriteEachOtherAndSnapshotSurvivesRestart(@TempDir Path temp)
            throws Exception {
        String file = temp.resolve("safety.db").toString();
        var db = new SqliteSkillStore(file);
        db.init();
        var a = new SafetyPolicyStore(db, new ObjectMapper());
        var b = new SafetyPolicyStore(new SqliteSkillStore(file), new ObjectMapper());
        var start = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = workers.submit(publish(a, start, "星河计划"));
            var two = workers.submit(publish(b, start, "银河计划"));
            assertNotEquals(one.get(), two.get());
            var restart = new SqliteSkillStore(file);
            restart.init();
            var loaded = new SafetyPolicyStore(restart, new ObjectMapper()).workspace();
            assertEquals(1, loaded.history().size());
            assertEquals(1, loaded.policy().version());
            assertEquals(List.of(one.get() ? "星河计划" : "银河计划"), loaded.policy().words());
        }
    }

    private Callable<Boolean> publish(SafetyPolicyStore store, CyclicBarrier start, String term) {
        return () -> {
            start.await(5, java.util.concurrent.TimeUnit.SECONDS);
            try {
                store.publish(0, new SafetyPolicy(0, SafetyPolicy.Mode.ENFORCE, List.of(term)), null);
                return true;
            } catch (SafetyPolicyStore.Conflict stale) {
                return false;
            }
        };
    }
}
