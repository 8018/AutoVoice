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
        if (method.name !in initializers && method.instructions.none { it.readsDomain() }) return@buildList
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
            val elements = collections.comparedElements(instruction, frame)
            val offset = if (elements != null) 2 else instruction.comparisonOffset() ?: return@forEachIndexed
            val first = elements ?: frame.getStack(frame.stackSize - offset).insns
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
            checkOperands(first, second)
            checkOperands(second, first)
        }
    }

    fun violations(bytes: ByteArray): List<String> = buildList {
        val type = ClassNode()
        ClassReader(bytes).accept(type, ClassReader.SKIP_FRAMES)
        val collections = CollectionMembers(type.name)
        // Kotlin object and top-level properties are often assigned in a trailing <clinit>.
        for (method in type.methods.sortedBy { it.name !in initializers }) {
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
private class CollectionMembers(private val owner: String) {
    private val members = mutableMapOf<AbstractInsnNode, MutableSet<AbstractInsnNode>>()
    private val fields = mutableMapOf<String, MutableSet<AbstractInsnNode>>()

    private fun Frame<SourceValue>.fromTop(n: Int) = getStack(stackSize - n).insns

    private fun elements(sources: Set<AbstractInsnNode>) = sources.flatMapTo(mutableSetOf()) {
        if (it is FieldInsnNode && it.owner == owner) fields[it.name].orEmpty()
        else members[it].orEmpty()
    }

    fun record(insn: AbstractInsnNode, frame: Frame<SourceValue>, straightLine: Boolean) {
        when {
            insn.opcode == Opcodes.AASTORE -> {
                for (array in frame.fromTop(3)) members.getOrPut(array, ::mutableSetOf) += frame.fromTop(1)
            }
            insn is FieldInsnNode && insn.owner == owner &&
                insn.opcode in setOf(Opcodes.PUTFIELD, Opcodes.PUTSTATIC) -> {
                fields.getOrPut(insn.name, ::mutableSetOf) += elements(frame.fromTop(1))
            }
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
                    frame.fromTop(1).singleOrNull()?.let { members.remove(it) }
                }
                val added = when (insn.name + insn.desc) {
                    "add(Ljava/lang/Object;)Z" -> frame.fromTop(1)
                    "addAll(Ljava/util/Collection;)Z", "<init>(Ljava/util/Collection;)V" ->
                        elements(frame.fromTop(1))
                    else -> return
                }
                for (receiver in frame.fromTop(2)) {
                    if (receiver is FieldInsnNode && receiver.owner == owner) {
                        fields.getOrPut(receiver.name, ::mutableSetOf) += added
                    } else {
                        members.getOrPut(receiver, ::mutableSetOf) += added
                    }
                }
            }
        }
    }

    fun comparedElements(insn: AbstractInsnNode, frame: Frame<SourceValue>): Set<AbstractInsnNode>? {
        if (insn !is MethodInsnNode || insn.name != "contains") return null
        val instance = insn.owner.startsWith("java/util/") && insn.desc == "(Ljava/lang/Object;)Z"
        val extension = insn.owner.startsWith("kotlin/collections/") &&
            insn.desc in setOf("([Ljava/lang/Object;Ljava/lang/Object;)Z", "(Ljava/lang/Iterable;Ljava/lang/Object;)Z")
        return if (instance || extension) elements(frame.fromTop(2)) else null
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
