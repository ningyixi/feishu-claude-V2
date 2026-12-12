package com.lark.oapi.sample.ws.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RouterA2aTransportTest {
    @Test
    void usesContextForge03WireFormatAndRejectsRpcFailuresEvenOnHttpSuccess() throws Exception {
        var request = new ObjectMapper().readTree(RouterA2aTransport.request("req", "询价"));
        assertEquals("2.0", request.path("jsonrpc").asText());
        assertEquals("req", request.path("id").asText());
        assertEquals("message/send", request.path("method").asText());
        var message = request.at("/params/message");
        assertEquals("message", message.path("kind").asText());
        assertEquals("user", message.path("role").asText());
        assertFalse(message.path("messageId").asText().isBlank());
        assertEquals("text", message.at("/parts/0/kind").asText());
        assertEquals("询价", message.at("/parts/0/text").asText());

        String reply = """
                {"jsonrpc":"2.0","id":"req","result":{"kind":"message","messageId":"reply",
                "role":"agent","parts":[{"kind":"text","text":"ok"}]}}
                """;
        assertEquals("ok", RouterA2aTransport.answer("req", reply.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> RouterA2aTransport.answer("other", reply.getBytes(StandardCharsets.UTF_8)));
        for (String bad : new String[]{reply.replace("agent", "user"), reply.replace("ok", ""),
                reply.replace("messageId", "other"), reply.replace("result", "error"),
                reply.replace("\"result\"", "\"error\":{},\"result\"")}) {
            assertThrows(IOException.class, () -> RouterA2aTransport.answer("req", bad.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    void rejectsDirectCallsAndDoesNotRetryFailedTurns() throws Exception {
        try (var transport = new RouterA2aTransport();
             var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var endpoint = transport.endpoint(7L);
            assertEquals("127.0.0.1", endpoint.getHost());
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3))
                    .header("A2A-Version", "0.3").header("Authorization", "Bearer invalid")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(RouterA2aTransport.request("id", "test"))).build();
            assertEquals(403, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            var calls = new AtomicInteger();
            assertNull(transport.send(7L, "test", text -> {
                calls.incrementAndGet();
                throw new IllegalStateException("unavailable");
            }));
            assertEquals(1, calls.get());
            assertEquals("answer: test", transport.send(7L, "test", text -> "answer: " + text));
        }
    }
}
