package com.autovoice.server.llm;

import java.io.IOException;
import java.io.Reader;

/** Each operation represents one cancellable, non-retryable paid POST. */
public interface ModelTransport {
    Call newCall(String endpoint, String authorization, byte[] json, long timeoutMs);

    interface Call {
        Response execute() throws IOException;
        boolean isCanceled();
        void cancel();
    }

    record Result(int code, Reader stream) implements Response {
        public String text() throws IOException {
            var buffer = new java.io.StringWriter();
            stream.transferTo(buffer);
            return buffer.toString();
        }
        public void close() throws IOException { stream.close(); }
    }

    interface Response extends AutoCloseable {
        int code();
        default boolean isSuccessful() { return code() >= 200 && code() < 300; }
        String text() throws IOException;
        Reader stream() throws IOException;
        @Override void close() throws IOException;
    }
}
