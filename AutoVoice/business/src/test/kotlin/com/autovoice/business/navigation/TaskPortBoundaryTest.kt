package com.autovoice.business.navigation

import com.autovoice.business.api.BoundTaskPort
import java.io.File
import java.io.ByteArrayOutputStream
import javax.tools.ToolProvider
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class TaskPortBoundaryTest {
    @Test fun businessCanStampButCannotAbortTheGlobalSlot(@TempDir directory: File) {
        val compiler = ToolProvider.getSystemJavaCompiler()
        val source = File(directory, "Consumer.java")
        val api = File(BoundTaskPort::class.java.protectionDomain.codeSource.location.toURI())
        fun compile(call: String): Pair<Int, String> {
            source.writeText("""
                import com.autovoice.business.api.*;
                class Consumer {
                    void submit(BoundTaskPort<Object> port) { port.$call; }
                }
            """.trimIndent())
            val errors = ByteArrayOutputStream()
            val exit = compiler.run(null, null, errors, "-XDrawDiagnostics", "-proc:none",
                "-classpath", api.absolutePath, source.absolutePath)
            return exit to errors.toString()
        }
        val good = compile("stamp(\"record\")")
        assertEquals(0, good.first, good.second)
        val bad = compile("abortActive(TaskEndReason.ABORTED)")
        assertNotEquals(0, bad.first)
        assertTrue("cant.resolve" in bad.second && "abortActive" in bad.second, bad.second)
    }
}
