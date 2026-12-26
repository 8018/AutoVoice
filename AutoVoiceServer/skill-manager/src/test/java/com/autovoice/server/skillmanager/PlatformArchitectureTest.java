package com.autovoice.server.skillmanager;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PlatformArchitectureTest {
    @Test
    void platformComponentsCannotDependBackOnTheFacadeOrFormCycles() {
        visit(SkillPlatformService.class, new LinkedHashSet<>(), new HashSet<>());
    }

    private static void visit(Class<?> type, Set<Class<?>> path, Set<Class<?>> checked) {
        if (!type.getPackageName().equals(SkillPlatformService.class.getPackageName())
                || checked.contains(type)) return;
        assertFalse(path.contains(type), () -> "[ARCH-GUARD-S16] " + path + " -> " + type
                + ". Remediation: inject a narrower collaborator instead of the owning service.");
        path.add(type);
        for (var field : type.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) visit(field.getType(), path, checked);
        }
        for (var constructor : type.getDeclaredConstructors()) {
            for (var parameter : constructor.getParameterTypes()) visit(parameter, path, checked);
        }
        path.remove(type);
        checked.add(type);
    }
}
