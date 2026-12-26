package com.autovoice.server.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import static org.objectweb.asm.Opcodes.*;

/** Trace the actual value written to each record component, not unrelated copies or local builders. */
final class ContractCollections extends BasicInterpreter {
    private static final String JSON = "com/autovoice/server/contracts/DialogueJson";
    private static final Set<String> CONTAINERS = Set.of("java/util/List", "java/util/Set", "java/util/Map");
    private static final Set<String> MUTATIONS = Set.of("add", "addAll", "clear", "remove", "removeIf", "removeAll",
            "set", "sort", "replace", "replaceAll", "retainAll", "put", "putAll", "putIfAbsent", "merge",
            "compute", "computeIfPresent", "computeIfAbsent", "setValue", "addFirst", "addLast", "removeFirst", "removeLast");
    private static final BasicValue SNAPSHOT = marker("Snapshot");
    private static final BasicValue WIRE = marker("Wire");
    private static final BasicValue RETAINED = marker("Retained");
    private static BasicValue marker(String name) { return new BasicValue(Type.getObjectType("guard/" + name)); }

    private final ClassNode owner;

    private ContractCollections(ClassNode owner) {
        super(ASM9);
        this.owner = owner;
    }

    static void verify(Path output) {
        try (var files = Files.walk(output)) {
            for (var file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_DEBUG);
                if ((type.access & ACC_RECORD) == 0 || type.fields.stream().noneMatch(f -> collection(f.desc))) continue;
                for (var method : type.methods)
                    new Analyzer<>(new ContractCollections(type)).analyze(type.name, method);
            }
        } catch (IOException | AnalyzerException e) {
            throw new AssertionError("[ARCH-GUARD-S14] Cannot verify contract collections: " + e.getMessage(), e);
        }
    }

    private static boolean collection(String descriptor) {
        return CONTAINERS.contains(Type.getType(descriptor).getInternalName());
    }

    @Override public BasicValue unaryOperation(AbstractInsnNode insn, BasicValue value) throws AnalyzerException {
        if (insn.getOpcode() == CHECKCAST) return value;
        if (insn instanceof FieldInsnNode field && field.getOpcode() == GETFIELD && collection(field.desc))
            return RETAINED;
        return super.unaryOperation(insn, value);
    }

    @Override public BasicValue binaryOperation(AbstractInsnNode insn, BasicValue target, BasicValue value)
            throws AnalyzerException {
        if (insn instanceof FieldInsnNode field && field.getOpcode() == PUTFIELD && collection(field.desc)) {
            var component = owner.fields.stream().filter(f -> f.name.equals(field.name)).findFirst().orElseThrow();
            String signature = component.signature;
            boolean flat = signature != null && signature.matches(
                    "Ljava/util/(List|Set|Map)<(L(java/lang/(String|Boolean|Byte|Short|Integer|Long|Float|Double)|com/autovoice/server/contracts/[a-zA-Z0-9_$/]+);)+>;");
            if (value != WIRE && !(flat && value == SNAPSHOT)) throw new AnalyzerException(insn,
                    owner.name + "." + field.name + " Remediation: snapshot each component including nested values.");
        }
        return super.binaryOperation(insn, target, value);
    }

    @Override public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> args)
            throws AnalyzerException {
        if (insn instanceof MethodInsnNode call) {
            var result = Type.getReturnType(call.desc);
            if (call.getOpcode() == INVOKESTATIC) {
                if (JSON.equals(call.owner) && Set.of("snapshot", "attributes", "snapshotStops").contains(call.name))
                    return WIRE;
                if (CONTAINERS.contains(call.owner) && call.name.equals("of") && args.isEmpty()) return WIRE;
                if (CONTAINERS.contains(call.owner) && call.name.equals("copyOf")) return SNAPSHOT;
            } else if (args.getFirst() == RETAINED) {
                if (MUTATIONS.contains(call.name))
                    throw new AnalyzerException(insn, owner.name + " Remediation: keep contract state read-only.");
                if (result.getSort() == Type.OBJECT) return RETAINED;
            } else if (call.owner.equals(owner.name) && collection(result.getDescriptor())) return RETAINED;
        }
        return super.naryOperation(insn, args);
    }

    @Override public BasicValue merge(BasicValue left, BasicValue right) {
        if (left == RETAINED || right == RETAINED) return RETAINED;
        if ((left == WIRE && right == SNAPSHOT) || (left == SNAPSHOT && right == WIRE)) return SNAPSHOT;
        return super.merge(left, right);
    }
}
