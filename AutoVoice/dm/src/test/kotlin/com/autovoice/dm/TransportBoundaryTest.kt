package com.autovoice.dm

import java.io.File
import javax.tools.ToolProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

class TransportBoundaryTest {
    @Test
    fun rejectsJdkIoAndMethodReferences(@TempDir dir: File) {
        // javac emits real LambdaMetafactory method handles. Never load or execute this fixture.
        val source = File(dir, "Calls.java")
        source.writeText("""
            import java.net.*;
            import java.net.http.*;
            import java.io.*;
            import javax.net.SocketFactory;
            import javax.net.ssl.SSLSocketFactory;
            class Calls {
                interface Ref<A, B> { B apply(A arg) throws Exception; }
                interface Pair<A, B, C> { C apply(A a, B b) throws Exception; }
                interface Layer { Socket apply(Socket s, String host, int port, boolean close) throws Exception; }
                interface Connect { void apply(Socket s, SocketAddress a) throws Exception; }
                void direct(URL u, Socket s, SocketAddress a, HttpClient c, HttpRequest r,
                            HttpResponse.BodyHandler<String> h) throws Exception {
                    u.openStream();
                    u.openConnection();
                    s.connect(a);
                    SocketFactory.getDefault().createSocket("localhost", 443);
                    ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, "localhost", 443, true);
                    new Socket("localhost", 80);
                    c.send(r, h);
                    c.sendAsync(r, h);
                    c.newWebSocketBuilder().buildAsync(URI.create("ws://localhost"), new WebSocket.Listener() {});
                }
                void refs(HttpClient c) {
                    Ref<URL, InputStream> stream = URL::openStream;
                    Ref<URL, URLConnection> connection = URL::openConnection;
                    Pair<InetAddress, Integer, Socket> plain = SocketFactory.getDefault()::createSocket;
                    Layer tls = ((SSLSocketFactory) SSLSocketFactory.getDefault())::createSocket;
                    Connect connect = Socket::connect;
                    Pair<String, Integer, Socket> socket = Socket::new;
                    Pair<HttpRequest, HttpResponse.BodyHandler<String>, ?> sync = c::send;
                    Pair<HttpRequest, HttpResponse.BodyHandler<String>, ?> async = c::sendAsync;
                }
                void webSocketRefs(HttpClient c) {
                    Pair<URI, WebSocket.Listener, ?> bound = c.newWebSocketBuilder()::buildAsync;
                    WebSocketConnect unbound = WebSocket.Builder::buildAsync;
                }
                interface WebSocketConnect {
                    Object apply(WebSocket.Builder builder, URI address, WebSocket.Listener listener);
                }
                void local(String value, HttpClient c) throws Exception {
                    c.newWebSocketBuilder().header("name", value);
                    java.util.function.Supplier<WebSocket.Builder> factory = c::newWebSocketBuilder;
                    new Socket();
                    SocketFactory.getDefault().createSocket();
                    ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket();
                    new Socket(Proxy.NO_PROXY);
                    URLEncoder.encode(new URI(value).getPath(), "UTF-8");
                }
            }
        """.trimIndent())
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", source.path))
        val issues = violations(File(dir, "Calls.class").readBytes())
        val targets = listOf("URL.openStream", "URL.openConnection", "Socket.connect",
            "javax/net/SocketFactory.createSocket", "javax/net/ssl/SSLSocketFactory.createSocket",
            "Socket.<init>", "HttpClient.send", "HttpClient.sendAsync")
        for (method in listOf("direct", "refs")) {
            for (target in targets) {
                assertTrue(issues.any { "Calls.$method(" in it && "$target(" in it }, "$method $target: $issues")
            }
        }
        val sockets = issues.filter { "java/net/http/WebSocket\$Builder.buildAsync(" in it }
        assertEquals(1, sockets.count { "Calls.direct(" in it }, issues.toString())
        assertEquals(2, sockets.count { "Calls.webSocketRefs(" in it }, issues.toString())
        assertEquals(2 * targets.size + 3, issues.size, issues.toString())
    }

    @Test
    fun productionUsesPorts() {
        val modules = System.getProperty("transport.modules").split(',')
        val issues = modules.flatMap { module ->
            val classes = System.getProperty("transport.$module").split(File.pathSeparatorChar)
                .flatMap { File(it).walkTopDown().filter { f -> f.isFile && f.extension == "class" }.toList() }
            assertTrue(classes.isNotEmpty(), "Missing compiled production classes for $module")
            classes.flatMap { file ->
                violations(file.readBytes()).map { "[ARCH-GUARD-A25] $module $it" }
            }
        }
        assertTrue(issues.isEmpty(), issues.joinToString("\n") +
            "\nRemediation: delegate network I/O to the injected gateway port.")
    }

    fun violations(classBytes: ByteArray): List<String> {
        val issues = mutableListOf<String>()
        val reader = ClassReader(classBytes)
        val caller = reader.className.replace('/', '.')
        reader.accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String,
                                     signature: String?, exceptions: Array<out String>?): MethodVisitor {
                fun inspect(owner: String, target: String, desc: String) {
                    if (isNetworkCall(owner, target, desc)) {
                        issues += "$caller.$name$descriptor -> $owner.$target$desc"
                    }
                }
                fun inspectConstant(constant: Any) {
                    when (constant) {
                        is Handle -> inspect(constant.owner, constant.name, constant.desc)
                        is ConstantDynamic -> {
                            inspectConstant(constant.bootstrapMethod)
                            repeat(constant.bootstrapMethodArgumentCount) {
                                inspectConstant(constant.getBootstrapMethodArgument(it))
                            }
                        }
                    }
                }
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String,
                                                 descriptor: String, isInterface: Boolean) =
                        inspect(owner, name, descriptor)

                    override fun visitLdcInsn(value: Any) = inspectConstant(value)

                    override fun visitInvokeDynamicInsn(name: String, descriptor: String,
                                                        bootstrapMethodHandle: Handle, vararg args: Any) {
                        inspectConstant(bootstrapMethodHandle)
                        args.forEach(::inspectConstant)
                    }
                }
            }
        }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return issues
    }

    private fun isNetworkCall(owner: String, name: String, descriptor: String): Boolean = when (owner) {
        "java/net/URL" -> name in setOf("openStream", "openConnection", "getContent")
        "java/net/URLConnection", "java/net/HttpURLConnection", "javax/net/ssl/HttpsURLConnection" ->
            name in setOf("connect", "getInputStream", "getOutputStream", "getContent", "getResponseCode")
        "java/net/Socket", "javax/net/ssl/SSLSocket" -> name == "connect" ||
            (name == "<init>" && (descriptor.startsWith("(Ljava/lang/String;I") ||
                descriptor.startsWith("(Ljava/net/InetAddress;I")))
        "javax/net/SocketFactory", "javax/net/ssl/SSLSocketFactory" ->
            name == "createSocket" && !descriptor.startsWith("()")
        "java/net/http/HttpClient" -> name == "send" || name == "sendAsync"
        "java/net/http/WebSocket\$Builder" -> name == "buildAsync" &&
            descriptor == "(Ljava/net/URI;Ljava/net/http/WebSocket\$Listener;)Ljava/util/concurrent/CompletableFuture;"
        "java/nio/channels/SocketChannel", "java/nio/channels/AsynchronousSocketChannel" ->
            name == "connect" || (name == "open" && descriptor.startsWith("(Ljava/net/SocketAddress;"))
        "java/net/DatagramSocket", "java/net/MulticastSocket", "java/nio/channels/DatagramChannel" ->
            name in setOf("connect", "send", "receive")
        else -> false
    }
}
