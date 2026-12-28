package com.autovoice.server.gateway;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AC-ARCH-6：网关处理器只保留生命周期与路由，主构造器参数不超过 6 个。 */
class GatewayArchitectureTest {

    @Test
    void voiceGatewayHandlerStaysSmallAndUsesGatewayOptionsConstructor() throws Exception {
        Path source = locateHandlerSource();
        long lines = Files.readAllLines(source).size();
        assertTrue(lines < 450, "VoiceGatewayHandler.java must stay below 450 lines, was " + lines);

        Constructor<?>[] constructors = VoiceGatewayHandler.class.getDeclaredConstructors();
        for (Constructor<?> constructor : constructors) {
            assertTrue(constructor.getParameterCount() <= 6,
                    "VoiceGatewayHandler constructor has " + constructor.getParameterCount() + " parameters");
        }
        Constructor<?> main = VoiceGatewayHandler.class.getConstructor(
                com.autovoice.server.businesscatalog.speech.OnlineSpeechProvider.class,
                com.autovoice.server.contracts.dialogue.TtsProvider.class,
                TurnRecognizer.class,
                com.autovoice.server.session.SessionRegistry.class,
                GatewayOptions.class);
        assertEquals(5, main.getParameterCount());
    }

    @Test
    void recognizerImplementationIsNotOnTheGatewaySurface() {
        for (var c : VoiceGatewayHandler.class.getConstructors()) {
            for (var type : c.getParameterTypes()) {
                assertTrue(!type.getName().startsWith("com.autovoice.server.nlu."), c.toString());
            }
        }
    }

    private static Path locateHandlerSource() {
        String relative = "com/autovoice/server/gateway/VoiceGatewayHandler.java";
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 5 && dir != null; depth++, dir = dir.getParent()) {
            for (String prefix : new String[]{"src/main/java/", "gateway/src/main/java/",
                    "AutoVoiceServer/gateway/src/main/java/"}) {
                Path candidate = dir.resolve(prefix + relative);
                if (Files.exists(candidate)) return candidate;
            }
        }
        throw new IllegalStateException("cannot locate VoiceGatewayHandler.java from " + Path.of("").toAbsolutePath());
    }
}
