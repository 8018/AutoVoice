package com.autovoice.dm

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

internal object DmBytecodeBoundary {
    private const val INTENT = "com/autovoice/voicecore/Intent"
    private const val OPERATION = "com/autovoice/business/api/OperationId"
    private val decisions = setOf("getDomain", "getIntent", "component2", "component3", "isWindowPower", "isNavigationStop")

    fun violations(bytes: ByteArray): List<String> = buildList {
        val reader = ClassReader(bytes)
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor {
                val caller = "${reader.className}.$name"
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(
                        opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean,
                    ) {
                        if (owner == INTENT && name in decisions) add("$caller calls Intent.$name")
                    }

                    private fun inspect(value: Any) {
                        if (value is Handle && value.owner == INTENT && value.name in decisions)
                            add("$caller references Intent.${value.name}")
                    }

                    override fun visitLdcInsn(value: Any) = inspect(value)

                    override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg args: Any) {
                        inspect(bootstrap)
                        args.forEach(::inspect)
                    }

                    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                        if (opcode == Opcodes.GETSTATIC && owner == OPERATION && descriptor == "L$OPERATION;" &&
                            name != "CONVERSATION_EXIT_CHAT"
                        ) add("$caller reads OperationId.$name")
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }
}
