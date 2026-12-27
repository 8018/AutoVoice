package com.autovoice.dm

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.analysis.Analyzer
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

    private fun taskDecisions(owner: String, method: MethodNode): List<String> = buildList {
        if (method.instructions.none { it.readsDomain() }) return@buildList
        val frames = Analyzer(Producers()).analyze(owner, method)
        var line = -1
        method.instructions.forEachIndexed { index, instruction ->
            if (instruction is LineNumberNode) line = instruction.line
            val offset = instruction.comparisonOffset() ?: return@forEachIndexed
            val frame = frames[index] ?: return@forEachIndexed
            val first = frame.getStack(frame.stackSize - offset)
            val second = frame.getStack(frame.stackSize - offset + 1)
            fun checkOperands(value: SourceValue, other: SourceValue) {
                if (value.insns.none { it.readsDomain() }) return
                for (producer in other.insns.filterIsInstance<LdcInsnNode>()) {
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
        for (method in type.methods) {
            addAll(taskDecisions(type.name, method))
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
