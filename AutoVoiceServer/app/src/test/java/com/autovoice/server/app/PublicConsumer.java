package com.autovoice.server.app;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import static org.objectweb.asm.Opcodes.*;

/** Generate source calls, not reflective lookups. javac must resolve package-private overloads too. */
final class PublicConsumer {
    private static String name(String binary) {
        return binary.replace('/', '.').replace('$', '.');
    }

    private static String argument(Type type) {
        String value = switch (type.getSort()) {
            case Type.BOOLEAN -> "false";
            case Type.ARRAY, Type.OBJECT -> "null";
            default -> "0";
        };
        return switch (type.getSort()) {
            case Type.INT, Type.BOOLEAN -> value;
            default -> "(" + name(type.getClassName()) + ")" + value;
        };
    }

    static String source(Path output) throws IOException {
        var calls = new ArrayList<String>();
        try (var files = Files.walk(output)) {
            for (var path : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                var reader = new ClassReader(Files.readAllBytes(path));
                if ((reader.getAccess() & ACC_PUBLIC) == 0) continue;
                String owner = name(reader.getClassName());
                reader.accept(new ClassVisitor(ASM9) {
                    private boolean exported(int flags) {
                        return (flags & (ACC_PUBLIC | ACC_SYNTHETIC)) == ACC_PUBLIC;
                    }

                    private String receiver(int flags) {
                        return (flags & ACC_STATIC) != 0 ? owner : "((" + owner + ")null)";
                    }

                    @Override public FieldVisitor visitField(int access, String field, String desc, String sig, Object v) {
                        if (exported(access)) calls.add("Object value = " + receiver(access) + "." + field);
                        return null;
                    }

                    @Override public MethodVisitor visitMethod(int flags, String method, String desc,
                                                                String signature, String[] exceptions) {
                        if (!exported(flags) || (flags & ACC_BRIDGE) != 0) return null;
                        boolean ctor = method.equals("<init>");
                        if (ctor && (reader.getAccess() & ACC_ABSTRACT) != 0) return null;
                        var args = Arrays.stream(Type.getArgumentTypes(desc)).map(PublicConsumer::argument).toList();
                        String target = ctor ? "new " + owner : receiver(flags) + "." + method;
                        calls.add(target + "(" + String.join(", ", args) + ")");
                        return null;
                    }
                }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            }
        }
        if (calls.isEmpty()) throw new AssertionError("[ARCH-GUARD-S22] Empty public surface " + output);
        // ASM descriptors contain erased types. Leave missing-class and annotation
        // diagnostics enabled for every call. The typed consumer has no suppressions.
        var source = new StringBuilder("@SuppressWarnings({\"rawtypes\", \"unchecked\"}) class Calls {\n");
        for (int i = 0; i < calls.size(); i++)
            source.append("void call").append(i).append("() throws Throwable { ").append(calls.get(i)).append("; }\n");
        return source.append("}\n").toString();
    }
}
