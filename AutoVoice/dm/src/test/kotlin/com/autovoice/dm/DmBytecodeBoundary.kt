package com.autovoice.dm

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.Frame
import org.objectweb.asm.tree.analysis.SourceInterpreter
import org.objectweb.asm.tree.analysis.SourceValue

internal object DmBytecodeBoundary {
    private const val INTENT = "com/autovoice/voicecore/Intent"
    private const val OPERATION = "com/autovoice/business/api/OperationId"
    private val decisions = setOf("getDomain", "getIntent", "component2", "component3", "isWindowPower",
        "isNavigationStop", "isDialogueExit", "isImmediateLocalCommand")

    private val commandOwners = setOf("com/autovoice/voicecore/DeviceCommand", "com/autovoice/voicecore/DeviceCandidate")

    private fun decision(owner: String, name: String): Boolean =
        (owner == INTENT && name in decisions) ||
            owner.substringBefore('$') in commandOwners

    private const val TASK = "com/autovoice/business/api/DialogueTask"
    private val domains by lazy {
        System.getProperty("dm.taskDomains").split(',').toSet().also {
            check("navigation" in it && "window" in it && "" !in it) { "Missing task domains in operations.json" }
        }
    }

    // Retain the original producer through loads, stores, DUP and casts. SourceInterpreter
    // unions producers at control-flow joins, so either side of an alias can carry the domain.
    private class Producers : SourceInterpreter(Opcodes.ASM9) {
        // SourceInterpreter normally gives every parameter an empty origin set.
        // Keep this and each reference parameter distinct, including through local aliases.
        override fun newParameterValue(isInstanceMethod: Boolean, local: Int, type: Type): SourceValue =
            if (type.sort == Type.OBJECT) SourceValue(1, VarInsnNode(Opcodes.ALOAD, local))
            else super.newParameterValue(isInstanceMethod, local, type)

        override fun copyOperation(insn: AbstractInsnNode, value: SourceValue) = value
        override fun unaryOperation(insn: AbstractInsnNode, value: SourceValue): SourceValue =
            if (insn.opcode == Opcodes.CHECKCAST) value else super.unaryOperation(insn, value)

        // Kotlin lowercase/uppercase compile to String methods. The first value is
        // the receiver for both the no-argument and explicit Locale overloads.
        override fun naryOperation(insn: AbstractInsnNode, values: MutableList<out SourceValue>): SourceValue =
            if (insn is MethodInsnNode && insn.owner == "java/lang/String" &&
                (insn.name == "toLowerCase" || insn.name == "toUpperCase")
            ) values.first() else super.naryOperation(insn, values)
    }

    private fun AbstractInsnNode.readsDomain() = this is MethodInsnNode && owner == TASK &&
        name in setOf("getDomain", "component2") && desc == "()Ljava/lang/String;"

    // Position of the left operand relative to the top of the JVM stack.
    private fun AbstractInsnNode.comparisonOffset(): Int? = when {
        opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE -> 2
        this !is MethodInsnNode -> null
        owner == "kotlin/jvm/internal/Intrinsics" && name == "areEqual" -> 2
        owner == "java/util/Objects" && name == "equals" -> 2
        owner in setOf("java/lang/String", "java/lang/Object") &&
            name in setOf("equals", "equalsIgnoreCase", "compareTo", "compareToIgnoreCase") -> 2
        owner.startsWith("kotlin/text/StringsKt") &&
            name in setOf("equals", "equals\$default", "compareTo", "compareTo\$default") ->
            Type.getArgumentTypes(desc).size
        else -> null
    }

    private val initializers = setOf("<clinit>", "<init>")

    private fun taskDecisions(
        owner: String, method: MethodNode, collections: CollectionMembers,
    ): List<String> = buildList {
        if (method.name !in initializers &&
            method.instructions.none { it.readsDomain() || collections.stringSources(it).any { src -> src.readsDomain() } }
        ) return@buildList
        collections.beginMethod()
        val frames = Analyzer(Producers()).analyze(owner, method)
        var straightLine = method.tryCatchBlocks.isEmpty()
        var line = -1
        method.instructions.forEachIndexed { index, instruction ->
            if (instruction is LineNumberNode) line = instruction.line
            val frame = frames[index] ?: return@forEachIndexed
            if (instruction.type == AbstractInsnNode.JUMP_INSN || instruction.type == AbstractInsnNode.TABLESWITCH_INSN ||
                instruction.type == AbstractInsnNode.LOOKUPSWITCH_INSN
            ) straightLine = false
            collections.record(instruction, frame, straightLine)
            val lookup = collections.lookupOffset(instruction)
            val offset = lookup ?: instruction.comparisonOffset() ?: return@forEachIndexed
            val receiver = frame.getStack(frame.stackSize - offset).insns
            val first = if (lookup != null) collections.elements(receiver) else receiver
            val second = frame.getStack(frame.stackSize - offset + 1).insns
            fun checkOperands(value: Set<AbstractInsnNode>, other: Set<AbstractInsnNode>) {
                if (value.none { it.readsDomain() }) return
                for (producer in other.filterIsInstance<LdcInsnNode>()) {
                    val literal = producer.cst as? String ?: continue
                    if (literal.lowercase() in domains) {
                        add("[ARCH-GUARD-A24] $owner.${method.name}:$line compares DialogueTask.domain to $literal. " +
                            "Remediation: delegate business decisions to :business.")
                    }
                }
            }
            val left = collections.resolveStrings(first)
            val right = collections.resolveStrings(second)
            checkOperands(left, right)
            checkOperands(right, left)
        }
    }

    fun violations(bytes: ByteArray) = violations(listOf(bytes))

    fun violations(classes: List<ByteArray>): List<String> = buildList {
        val types = classes.map { bytes ->
            ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES) }
        }
        val collections = CollectionMembers(types)
        // Kotlin top-level properties may be initialized in a separate file class.
        val methods = types.flatMap { type -> type.methods.map { type to it } }
        for ((type, method) in methods.sortedBy { (_, method) -> method.name !in initializers }) {
            addAll(taskDecisions(type.name, method, collections))
            val caller = "${type.name}.${method.name}"
            method.accept(object : MethodVisitor(Opcodes.ASM9) {
                override fun visitMethodInsn(
                    opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean,
                ) {
                    if (decision(owner, name)) add("$caller calls ${owner.substringAfterLast('/')}.$name")
                }

                private fun inspect(value: Any) {
                    if (value is Handle && decision(value.owner, value.name))
                        add("$caller references ${value.owner.substringAfterLast('/')}.${value.name}")
                }

                override fun visitLdcInsn(value: Any) = inspect(value)

                override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg args: Any) {
                    inspect(bootstrap)
                    args.forEach(::inspect)
                }

                override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                    if (decision(owner, name)) add("$caller reads $owner.$name")
                    if (opcode == Opcodes.GETSTATIC && owner == OPERATION && descriptor == "L$OPERATION;" &&
                        name != "CONVERSATION_EXIT_CHAT"
                    ) add("$caller reads OperationId.$name")
                }
            })
        }
    }
}

// SourceInterpreter tracks the array reference, but AASTORE does not produce a value.
// Associate elements with that allocation, never with all literals in the enclosing method.
private class CollectionMembers(types: List<ClassNode>) {
    // Only resolve trivial field readers found in the supplied class files.
    // Never load classes or execute getters while checking production outputs.
    private val getters = buildMap {
        for (type in types) for (method in type.methods) {
            if (!method.desc.startsWith("()")) continue
            val body = method.instructions.filter { it.opcode >= 0 }
            if (body.size !in 2..3 || body.last().opcode != Opcodes.ARETURN) continue
            val field = body[body.size - 2] as? FieldInsnNode ?: continue
            if (field.owner != type.name) continue
            val load = body.first() as? VarInsnNode
            val readsThis = body.size == 3 && method.access and Opcodes.ACC_STATIC == 0 &&
                load?.opcode == Opcodes.ALOAD && load.`var` == 0 && field.opcode == Opcodes.GETFIELD
            if (readsThis || (body.size == 2 && field.opcode == Opcodes.GETSTATIC)) {
                put("${type.name}.${method.name}${method.desc}", field)
            }
        }
    }

    private fun AbstractInsnNode.field() = when (this) {
        is FieldInsnNode -> this
        is MethodInsnNode -> getters["$owner.$name$desc"]
        else -> null
    }

    private val FieldInsnNode.id get() = "$owner.$name:$desc"

    private val members = mutableMapOf<AbstractInsnNode, MutableSet<AbstractInsnNode>>()
    private val fields = mutableMapOf<String, MutableSet<AbstractInsnNode>>()

    // A clear only kills prior keys for the same receiver in this method. A write
    // can reach an alias, so retain new keys for all possible receivers of that field.
    private data class Location(val field: String, val receiver: AbstractInsnNode?)
    private val locations = mutableMapOf<AbstractInsnNode, Location>()
    private val cleared = mutableMapOf<Location, MutableSet<AbstractInsnNode>>()

    fun beginMethod() {
        locations.clear()
        cleared.clear()
    }

    private fun addField(id: String, added: Set<AbstractInsnNode>) {
        fields.getOrPut(id, ::mutableSetOf) += added
        for ((location, keys) in cleared) if (location.field == id) keys += added
    }

    fun stringSources(source: AbstractInsnNode): Set<AbstractInsnNode> {
        val field = source.field()
        return if (field?.desc == "Ljava/lang/String;") fields[field.id].orEmpty() else emptySet()
    }

    fun resolveStrings(sources: Set<AbstractInsnNode>) = sources.flatMapTo(mutableSetOf()) {
        stringSources(it).ifEmpty { setOf(it) }
    }

    private fun Frame<SourceValue>.fromTop(n: Int) = getStack(stackSize - n).insns

    fun elements(sources: Set<AbstractInsnNode>) = sources.flatMapTo(mutableSetOf()) {
        val field = it.field()
        if (field != null) cleared[locations[it]] ?: fields[field.id].orEmpty()
        else members[it].orEmpty()
    }

    fun record(insn: AbstractInsnNode, frame: Frame<SourceValue>, straightLine: Boolean) {
        val read = insn.field()
        if (read?.opcode == Opcodes.GETFIELD) {
            frame.fromTop(1).singleOrNull()?.let { locations[insn] = Location(read.id, it) }
        } else if (read?.opcode == Opcodes.GETSTATIC) {
            locations[insn] = Location(read.id, null)
        }
        when {
            insn.opcode == Opcodes.AASTORE -> {
                for (array in frame.fromTop(3)) members.getOrPut(array, ::mutableSetOf) += frame.fromTop(1)
            }
            insn is FieldInsnNode &&
                insn.opcode in setOf(Opcodes.PUTFIELD, Opcodes.PUTSTATIC) -> {
                val value = frame.fromTop(1)
                val assigned = if (insn.desc == "Ljava/lang/String;") resolveStrings(value) else elements(value)
                addField(insn.id, assigned)
            }
            insn is MethodInsnNode && insn.isMapFactory() -> recordKeys(insn, frame)
            insn is MethodInsnNode && insn.isFactory() -> {
                val result = members.getOrPut(insn, ::mutableSetOf)
                val types = Type.getArgumentTypes(insn.desc)
                for ((index, type) in types.withIndex()) {
                    val arg = frame.fromTop(types.size - index)
                    // Only spread varargs and copies. A nested collection is itself a single item.
                    if (type.sort == Type.ARRAY || type.internalName in setOf("java/lang/Iterable", "java/util/Collection")) {
                        result += elements(arg)
                    } else {
                        result += arg
                    }
                }
            }
            insn is MethodInsnNode && insn.owner.startsWith("java/util/") -> {
                // A conditional clear cannot erase evidence from the path that skipped it.
                if (straightLine && insn.name == "clear" && insn.desc == "()V") {
                    val target = frame.fromTop(1).singleOrNull() ?: return
                    val location = locations[target]
                    if (location != null) cleared[location] = mutableSetOf()
                    else members.remove(target)
                    return
                }
                val added = when (insn.name + insn.desc) {
                    "add(Ljava/lang/Object;)Z" -> frame.fromTop(1)
                    "addAll(Ljava/util/Collection;)Z", "<init>(Ljava/util/Collection;)V" ->
                        elements(frame.fromTop(1))
                    "putAll(Ljava/util/Map;)V", "<init>(Ljava/util/Map;)V" -> elements(frame.fromTop(1))
                    "put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    "putIfAbsent(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" -> frame.fromTop(2)
                    else -> return
                }
                for (receiver in frame.fromTop(Type.getArgumentTypes(insn.desc).size + 1)) {
                    val field = receiver.field()
                    if (field != null) {
                        addField(field.id, added)
                    } else {
                        members.getOrPut(receiver, ::mutableSetOf) += added
                    }
                }
            }
        }
    }

    // For a map we track only keys. Kotlin varargs are arrays of Pair objects,
    // so unwrap the array and each pair separately. Values never enter this set.
    private fun MethodInsnNode.isMapFactory(): Boolean = when {
        owner == "kotlin/TuplesKt" -> name == "to"
        owner == "kotlin/Pair" -> name == "<init>"
        owner.startsWith("kotlin/collections/MapsKt") -> name in setOf(
            "mapOf", "mutableMapOf", "hashMapOf", "linkedMapOf", "sortedMapOf",
            "toMap", "toMutableMap", "toSortedMap", "build",
        )
        owner == "java/util/Map" -> name in setOf("of", "entry", "ofEntries", "copyOf", "keySet")
        owner == "java/util/Collections" -> name in setOf("singletonMap", "unmodifiableMap")
        owner.startsWith("java/util/") -> name == "keySet" && desc == "()Ljava/util/Set;"
        else -> false
    }

    private fun recordKeys(call: MethodInsnNode, frame: Frame<SourceValue>) {
        val args = Type.getArgumentTypes(call.desc)
        val keys = when (call.name) {
            "<init>" -> {
                for (pair in frame.fromTop(3)) members.getOrPut(pair, ::mutableSetOf) += frame.fromTop(2)
                return
            }
            "to", "singletonMap", "entry" -> frame.fromTop(2)
            "of" -> args.indices.step(2).flatMapTo(mutableSetOf()) { frame.fromTop(args.size - it) }
            "keySet" -> elements(frame.fromTop(1))
            else -> {
                val source = args.indexOfFirst { it.internalName != "java/util/Comparator" }
                if (source < 0) return
                val input = frame.fromTop(args.size - source)
                val contents = elements(input)
                when (args[source].internalName) {
                    "[Lkotlin/Pair;", "[Ljava/util/Map\$Entry;", "java/lang/Iterable", "java/util/List" ->
                        elements(contents)
                    else -> contents
                }
            }
        }
        members.getOrPut(call, ::mutableSetOf) += keys
    }

    // Receiver and key are adjacent, but getOrDefault also pushes a fallback after the key.
    fun lookupOffset(insn: AbstractInsnNode): Int? {
        if (insn !is MethodInsnNode) return null
        if (insn.owner.startsWith("java/util/")) return when (insn.name + insn.desc) {
            "contains(Ljava/lang/Object;)Z", "containsKey(Ljava/lang/Object;)Z",
            "get(Ljava/lang/Object;)Ljava/lang/Object;" -> 2
            "getOrDefault(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" -> 3
            else -> null
        }
        if (!insn.owner.startsWith("kotlin/collections/")) return null
        return when {
            insn.name == "contains" && insn.desc in setOf(
                "([Ljava/lang/Object;Ljava/lang/Object;)Z", "(Ljava/lang/Iterable;Ljava/lang/Object;)Z",
            ) -> 2
            insn.name == "getValue" && insn.desc == "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;" -> 2
            else -> null
        }
    }

    private fun MethodInsnNode.isFactory(): Boolean = opcode == Opcodes.INVOKESTATIC && when {
        owner.startsWith("kotlin/collections/") -> name in setOf(
            "setOf", "mutableSetOf", "hashSetOf", "linkedSetOf", "sortedSetOf",
            "listOf", "mutableListOf", "arrayListOf", "toSet", "toList", "asList",
            "toMutableSet", "toMutableList", "toHashSet", "toSortedSet",
        )
        owner == "java/util/Set" || owner == "java/util/List" -> name == "of" || name == "copyOf"
        owner == "java/util/Arrays" -> name == "asList"
        owner == "java/util/Collections" -> name == "singleton" || name == "singletonList"
        else -> false
    }
}
