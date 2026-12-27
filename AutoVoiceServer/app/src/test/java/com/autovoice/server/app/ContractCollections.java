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
    private static final String JSON = "com/autovoice/server/contracts/WireSnapshot";
    private static final String EVENT = "com/autovoice/server/contracts/telemetry/TelemetryEvent";
    private static final Set<String> CONTAINERS = Set.of("java/util/List", "java/util/Set", "java/util/Map");
    private static final Set<String> MUTATIONS = Set.of("add", "addAll", "clear", "remove", "removeIf", "removeAll",
            "set", "sort", "replace", "replaceAll", "retainAll", "put", "putAll", "putIfAbsent", "merge",
            "compute", "computeIfPresent", "computeIfAbsent", "setValue", "addFirst", "addLast", "removeFirst", "removeLast");
    private static final BasicValue ARRAY_COPY = marker("ArrayCopy");
    private static final BasicValue ARRAY_FIELD = marker("ArrayField");
    private static final BasicValue SCALAR = marker("Scalar");
    private static final BasicValue SNAPSHOT = marker("Snapshot");
    private static final BasicValue WIRE = marker("Wire");
    private static final BasicValue PAYLOAD = marker("TelemetryPayload");
    private static final BasicValue RETAINED = marker("Retained");
    private static BasicValue marker(String name) { return new BasicValue(Type.getObjectType("guard/" + name)); }

    private final ClassNode owner;

    private final Set<String> values;

    private ContractCollections(ClassNode owner, Set<String> values) {
        super(ASM9);
        this.owner = owner;
        this.values = values;
    }

    static void verify(Path output, Set<String> values) {
        try (var files = Files.walk(output)) {
            for (var file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                var type = new ClassNode();
                new ClassReader(Files.readAllBytes(file)).accept(type, ClassReader.SKIP_DEBUG);
                if ((type.access & ACC_RECORD) == 0 || type.fields.stream().noneMatch(f -> collection(f.desc)
                        || f.desc.startsWith("[") || f.desc.equals("Ljava/lang/Object;"))) continue;
                for (var method : type.methods)
                    new Analyzer<>(new ContractCollections(type, values)).analyze(type.name, method);
            }
        } catch (IOException | AnalyzerException e) {
            throw new AssertionError("[ARCH-GUARD-S14] Cannot verify contract snapshots: " + e.getMessage(), e);
        }
    }

    private static boolean collection(String descriptor) {
        return CONTAINERS.contains(Type.getType(descriptor).getInternalName());
    }

    @Override public BasicValue unaryOperation(AbstractInsnNode insn, BasicValue value) throws AnalyzerException {
        if (insn instanceof FieldInsnNode f && f.getOpcode() == GETFIELD && f.desc.startsWith("["))
            return ARRAY_FIELD;
        if (value == ARRAY_FIELD && (insn.getOpcode() == ARETURN || insn.getOpcode() == PUTSTATIC))
            throw new AnalyzerException(insn, owner.name + " Remediation: return a detached array.");
        if (insn.getOpcode() == CHECKCAST) return value;
        if (insn instanceof FieldInsnNode field && field.getOpcode() == GETFIELD && collection(field.desc))
            return RETAINED;
        return super.unaryOperation(insn, value);
    }

    @Override public BasicValue binaryOperation(AbstractInsnNode insn, BasicValue target, BasicValue value)
            throws AnalyzerException {
        if (insn instanceof FieldInsnNode f && f.getOpcode() == PUTFIELD) {
            if (f.desc.startsWith("[") && value != ARRAY_COPY)
                throw new AnalyzerException(insn, owner.name + " Remediation: store the cloned array.");
            if (f.desc.equals("Ljava/lang/Object;") && value != SCALAR)
                throw new AnalyzerException(insn, owner.name + " Remediation: constrain Object to immutable scalars.");
        }
        if (insn instanceof FieldInsnNode field && field.getOpcode() == PUTFIELD && collection(field.desc)) {
            var component = owner.fields.stream().filter(f -> f.name.equals(field.name)).findFirst().orElseThrow();
            String signature = component.signature;
            boolean flat = signature != null && signature.matches(
                    "Ljava/util/(List|Set|Map)<(L(java/lang/(String|Boolean|Byte|Short|Integer|Long|Float|Double)|com/autovoice/server/contracts/[a-zA-Z0-9_$/]+);)+>;");
            if (flat) {
                var nested = java.util.regex.Pattern.compile("L(com/autovoice/server/contracts/[^;]+);").matcher(signature);
                while (nested.find()) flat &= values.contains(nested.group(1).replace('/', '.'));
            }
            boolean telemetryPayload = EVENT.equals(field.owner) && field.name.equals("payload");
            boolean safe = telemetryPayload ? value == PAYLOAD : value == WIRE || (flat && value == SNAPSHOT);
            if (!safe) throw new AnalyzerException(insn,
                    owner.name + "." + field.name + " Remediation: snapshot each component including nested values.");
        }
        return super.binaryOperation(insn, target, value);
    }

    @Override public BasicValue newOperation(AbstractInsnNode insn) throws AnalyzerException {
        if (insn.getOpcode() == ACONST_NULL) return ARRAY_COPY; // null carries no alias
        return super.newOperation(insn);
    }

    @Override public BasicValue ternaryOperation(AbstractInsnNode insn, BasicValue array, BasicValue index,
                                                  BasicValue value) throws AnalyzerException {
        if (array == ARRAY_FIELD || value == ARRAY_FIELD)
            throw new AnalyzerException(insn, owner.name + " Remediation: do not mutate or expose a stored array.");
        return super.ternaryOperation(insn, array, index, value);
    }

    @Override public BasicValue naryOperation(AbstractInsnNode insn, List<? extends BasicValue> args)
            throws AnalyzerException {
        if (insn instanceof MethodInsnNode clone && clone.owner.startsWith("[") && clone.name.equals("clone"))
            return ARRAY_COPY;
        if (args.contains(ARRAY_FIELD))
            throw new AnalyzerException(insn, owner.name + " Remediation: only pass detached arrays.");
        if (insn instanceof MethodInsnNode call) {
            var result = Type.getReturnType(call.desc);
            if (call.getOpcode() == INVOKESTATIC) {
                if (EVENT.equals(owner.name) && EVENT.equals(call.owner) && call.name.equals("snapshotPayload")
                        && call.desc.equals("(Ljava/util/Map;)Ljava/util/Map;")
                        && owner.methods.stream().anyMatch(m -> m.name.equals(call.name) && m.desc.equals(call.desc)
                            && (m.access & (ACC_PRIVATE | ACC_STATIC)) == (ACC_PRIVATE | ACC_STATIC))) return PAYLOAD;
                if (JSON.equals(call.owner) && call.name.equals("scalar")) return SCALAR;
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
        if (left == ARRAY_FIELD || right == ARRAY_FIELD) return ARRAY_FIELD;
        if (left == RETAINED || right == RETAINED) return RETAINED;
        if ((left == WIRE && right == SNAPSHOT) || (left == SNAPSHOT && right == WIRE)) return SNAPSHOT;
        return super.merge(left, right);
    }
}
