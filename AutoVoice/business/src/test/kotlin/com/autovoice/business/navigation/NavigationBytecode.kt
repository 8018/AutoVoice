package com.autovoice.business.navigation

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.ASM9
import org.objectweb.asm.Opcodes.IFEQ
import org.objectweb.asm.Opcodes.IFNE

/** Source spellings cannot identify implicit receivers, aliases or method handles. */
internal object NavigationBytecode {
    private const val APP = "com/autovoice/app/"
    private const val NAV = "${APP}navigation/"
    private const val BUSINESS = "com/autovoice/business/navigation/"

    fun verify(bytes: ByteArray) {
        val reader = ClassReader(bytes)
        val caller = reader.className
        val seen = mutableSetOf<String>()
        fun checkSite(method: String, owner: String, rawName: String, rawDescriptor: String, authorized: Boolean = false) {
            val name = rawName.removeSuffix("\$default")
            // Kotlin static default bridges prepend the dispatch receiver to the descriptor.
            val descriptor = if (name == rawName) rawDescriptor else
                rawDescriptor.replaceFirst("(L${owner.removeSuffix("\$DefaultImpls")};", "(")
            if (owner == "${BUSINESS}InTripEditing") {
                val entry = name.removeSuffix("\$business")
                val required = when (entry) {
                    "accept" -> "adopt"
                    "presented" -> "presented"
                    "click" -> "click"
                    "fromMap" -> "editRoute"
                    "fromExternal" -> "editExternalRoute"
                    else -> return
                }
                check(caller == "${BUSINESS}NavigationInputSession" && method == required && seen.add(entry)) {
                    "[ARCH-GUARD-A22] $caller.$method calls $owner.$rawName. Remediation: use typed navigation actions."
                }
                return
            }
            val allowed = when {
                name == "prepareEditVerification" ->
                    caller == "${APP}MainViewModel" && method == "commitEdit" && owner == "${NAV}NavigationRuntime"
                name == "prepareVerification" && owner == "${BUSINESS}NavigationEditCoordinator" ->
                    caller == "${BUSINESS}NavigationMapCoordinator" && method == "prepareEditVerification"
                name == "issue" && owner == "${BUSINESS}InTripEditing\$Ticket\$Companion" ->
                    caller == "${BUSINESS}InTripEditing" && method == "confirm"
                name == "start" && descriptor.startsWith("(L${BUSINESS}MapStart;") ->
                    caller == "${BUSINESS}NavigationMapCoordinator" && method == "launchSdk" && owner == "${BUSINESS}NavigationMapPort"
                name == "commitEdit" && "Ljava/lang/String;L${BUSINESS}NavigationTrip;" in descriptor -> false
                name == "commitEdit" && descriptor.startsWith("(L${BUSINESS}MapEdit;") ->
                    caller == "${BUSINESS}NavigationEditCoordinator" && method == "commitEdit" && owner == "${BUSINESS}NavigationMapPort"
                owner.startsWith("com/amap/") && name == "calculateDriveRoute" ->
                    caller == "${NAV}AmapNavigationMap" && method == "commitEdit" && authorized
                name == "open" && owner == "${BUSINESS}PreparedNavigationUri" ->
                    caller == "${BUSINESS}ExternalNavigationHandoff" && method in setOf("handoff", "restore")
                name == "dispatchStart" ->
                    caller.startsWith("${APP}MainViewModel\$navigationDispatch\$") && method == "invoke"
                name == "handoffUri" && owner == "${BUSINESS}NavigationHandoff" ->
                    caller == "${BUSINESS}NavigationMapCoordinator" && method == "handoff"
                owner.startsWith("com/amap/") && name.startsWith("startNavi") ->
                    caller == "${NAV}AmapNavigationMap" && method == "start" && name == "startNaviWithPath" && authorized
                else -> return
            }
            val site = if (name == "open") "$method.$name" else name
            check(allowed && seen.add(site)) {
                "[ARCH-GUARD-A21] $caller.$method calls $owner.$name. Remediation: route launches through NavigationEffects."
            }
        }
        reader.accept(object : ClassVisitor(ASM9) {
            override fun visitMethod(access: Int, method: String, desc: String, signature: String?,
                                     exceptions: Array<out String>?) = object : MethodVisitor(ASM9) {
                private var claim = false
                private var authorized = false

                // A discarded return value is not a check. Further SDK work invalidates the sample.
                override fun visitJumpInsn(opcode: Int, label: org.objectweb.asm.Label) {
                    if (claim && (opcode == IFEQ || opcode == IFNE)) authorized = true
                    claim = false
                }

                override fun visitInsn(opcode: Int) { claim = false }

                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                    claim = owner == "${BUSINESS}MapAuthorization" && name == "invoke" && descriptor == "()Z"
                    checkSite(method, owner, name, descriptor, authorized)
                    if (owner.startsWith("com/amap/")) authorized = false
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
