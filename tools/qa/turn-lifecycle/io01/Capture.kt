private lateinit var prefixQ: String
private val heldQ = ConcurrentHashMap<String, Thread>()

private fun captureQ(stage: String) {
    check(heldQ.size == 2 && unstall.count == 1L)
    val stem = "$prefixQ.$stage"
    val management = java.lang.management.ManagementFactory.getThreadMXBean()
    java.lang.management.ManagementFactory.getPlatformMXBean(
        com.sun.management.HotSpotDiagnosticMXBean::class.java
    ).dumpThreads(File("$stem.json").absolutePath,
        com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON)
    val states = management.dumpAllThreads(true, true).filter { it.threadName == "gateway-arbiter" }
    File("$stem.platform.txt").writeText(states.joinToString("\n") {
        "id=${it.threadId} state=${it.threadState} owner=${it.lockOwnerId} lock=${it.lockInfo}\n" +
            it.stackTrace.joinToString("\n")
    })
    check(heldQ.size == 2 && unstall.count == 1L)
    println("OBS Q stage=$stage ns=${System.nanoTime()} held=" +
        heldQ.entries.sortedBy { it.key }.joinToString(",") { (session, t) ->
            "$session/${t.threadId()}/${t.isVirtual}"
        })
}
