package com.autovoice.server.loopback;

import com.autovoice.server.app.AutoVoiceServerApplication;
import com.autovoice.server.llm.DeepSeekLlmProvider;
import okhttp3.OkHttpClient;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.net.Proxy;

/** Test-only Spring source loaded alongside app.jar by InviteLoopbackTest, outside component scanning. */
public class InviteLoopbackApp {
    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{AutoVoiceServerApplication.class, InviteLoopbackApp.class}, args);
    }

    @Bean
    @Primary
    OkHttpClient loopbackClient() {
        int port = Integer.parseInt(System.getenv("LOCAL_MODEL_PORT"));
        return new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
                .addInterceptor(chain -> {
                    var request = chain.request();
                    if (!DeepSeekLlmProvider.DEFAULT_ENDPOINT.equals(request.url().toString())) {
                        throw new IOException("Unexpected outbound request");
                    }
                    return chain.proceed(request.newBuilder().url("http://127.0.0.1:" + port + "/chat").build());
                })
                .dns(host -> {
                    if (!"127.0.0.1".equals(host)) throw new java.net.UnknownHostException("External DNS disabled");
                    return java.util.List.of(java.net.InetAddress.getByName(host));
                })
                .build();
    }
}
