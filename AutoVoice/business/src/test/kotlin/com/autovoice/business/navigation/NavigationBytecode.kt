package com.autovoice.business.navigation

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.ASM9

/** Source spellings cannot identify implicit receivers, aliases or method handles. */
internal object NavigationBytecode {
    private const val APP = "com/autovoice/app/"
    private const val NAV = "${APP}navigation/"
    private const val BUSINESS = "com/autovoice/business/navigation/"

    fun verify(bytes: ByteArray) {
        val reader = ClassReader(bytes)
        val caller = reader.className
        val seen = mutableSetOf<String>()
        fun checkSite(method: String, owner: String, name: String, descriptor: String) {
            val allowed = when {
                name == "start" && descriptor == "(L${BUSINESS}MapStart;)Z" ->
                    caller == "${NAV}NavigationRuntime" && method == "launchSdk" && owner == "${NAV}AndroidNavigationMap"
                name == "dispatchStart" && owner == "${NAV}NavigationRuntime" ->
                    caller.startsWith("${APP}MainViewModel\$navigationDispatch\$") && method == "invoke"
                name == "handoffUri" && owner == "${BUSINESS}NavigationHandoff" ->
                    caller == "${NAV}NavigationRuntime" && method == "handoff"
                owner.startsWith("com/amap/") && name.startsWith("startNavi") ->
                    caller == "${NAV}AmapNavigationMap" && method == "start" && name == "startNaviWithPath"
                else -> return
            }
            check(allowed && seen.add(name)) {
                "[ARCH-GUARD-A21] $caller.$method calls $owner.$name. Remediation: route launches through NavigationEffects."
            }
        }
        reader.accept(object : ClassVisitor(ASM9) {
            override fun visitMethod(access: Int, method: String, desc: String, signature: String?,
                                     exceptions: Array<out String>?) = object : MethodVisitor(ASM9) {
                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                    checkSite(method, owner, name, descriptor)
                }

                private fun inspect(value: Any) {
                    if (value is Handle) checkSite(method, value.owner, value.name, value.desc)
                }

                override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg args: Any) {
                    inspect(bootstrap)
                    args.forEach(::inspect)
                }

                override fun visitLdcInsn(value: Any) = inspect(value)
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }
}
