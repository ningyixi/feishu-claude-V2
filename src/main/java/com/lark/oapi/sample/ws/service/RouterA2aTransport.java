package com.lark.oapi.sample.ws.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * ContextForge-compatible A2A 0.3, synchronous message/send → Message only.
 * The private listener grants exactly one turn on an approved instance. Credentials,
 * working directories, downloaded images and sender identity stay in the JVM.
 */
final class RouterA2aTransport implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RouterA2aTransport.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "/a2a/instances/";
    private record Turn(String path, String id, Function<String, String> receive) {}
    private final Map<String, Turn> pending = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private HttpServer server;

    synchronized URI endpoint(long targetId) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            server.createContext(PREFIX, this::handle);
            server.setExecutor(Thread::startVirtualThread);
            server.start();
        }
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PREFIX + targetId);
    }

    @Override
    public synchronized void close() {
        if (server != null) server.stop(0);
        pending.clear();
        client.shutdownNow();
    }

    String send(long targetId, String question, Function<String, String> receive) {
        String auth = "Bearer " + UUID.randomUUID();
        String id = UUID.randomUUID().toString();
        try {
            URI uri = endpoint(targetId);
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(15))
                    .header("Authorization", auth).header("Content-Type", "application/json")
                    .header("A2A-Version", "0.3").POST(HttpRequest.BodyPublishers.ofByteArray(request(id, question))).build();
            pending.put(auth, new Turn(uri.getPath(), id, receive));
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IOException("A2A HTTP " + response.statusCode());
            return answer(id, response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            log.warn("A2A message/send failed for target {} ({})", targetId, failure.getClass().getSimpleName());
        } finally {
            pending.remove(auth);
        }
        // A timeout may follow successful execution. Never resend or fall back to the Router.
        return null;
    }

    static byte[] request(String id, String question) throws IOException {
        return JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, "method", "message/send",
                "params", Map.of("message", message("user", question))));
    }

    private static Map<String, Object> message(String role, String text) {
        return Map.of("kind", "message", "role", role, "messageId", UUID.randomUUID().toString(),
                "parts", List.of(Map.of("kind", "text", "text", text)));
    }

    static String answer(String id, byte[] body) throws IOException {
        JsonNode rpc = JSON.readTree(body);
        if (!matches(rpc, id) || rpc.has("error")) throw new IOException("Invalid A2A response");
        return text(rpc.path("result"), "agent");
    }

    private static boolean matches(JsonNode rpc, String id) {
        return rpc != null && "2.0".equals(rpc.path("jsonrpc").textValue()) && id.equals(rpc.path("id").textValue());
    }

    private static String text(JsonNode message, String role) throws IOException {
        JsonNode parts = message.path("parts");
        if (!"message".equals(message.path("kind").textValue()) || !role.equals(message.path("role").textValue())
                || !message.path("messageId").isTextual() || message.path("messageId").asText().isBlank()
                || !parts.isArray() || parts.size() != 1 || !"text".equals(parts.path(0).path("kind").textValue()))
            throw new IOException("Unsupported A2A message");
        String value = parts.get(0).path("text").textValue();
        if (value == null || value.isBlank()) throw new IOException("Empty A2A text");
        return value;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            Turn turn = auth == null ? null : pending.remove(auth);
            if (turn == null || !turn.path.equals(exchange.getRequestURI().getRawPath())) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())
                    || !"0.3".equals(exchange.getRequestHeaders().getFirst("A2A-Version"))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            String question;
            try {
                JsonNode rpc = JSON.readTree(exchange.getRequestBody());
                if (!matches(rpc, turn.id) || !"message/send".equals(rpc.path("method").textValue()))
                    throw new IOException("Invalid request");
                question = text(rpc.path("params").path("message"), "user");
            } catch (IOException invalid) {
                respond(exchange, turn.id, "error", Map.of("code", -32602, "message", "Invalid A2A message"));
                return;
            }
            String reply;
            try {
                reply = turn.receive.apply(question);
            } catch (RuntimeException failure) {
                log.warn("A2A target failed on {} ({})", turn.path, failure.getClass().getSimpleName());
                reply = null;
            }
            if (reply == null || reply.isBlank() || reply.startsWith("❌ Claude 对话失败:")) {
                respond(exchange, turn.id, "error", Map.of("code", -32603, "message", "Agent unavailable"));
            } else {
                respond(exchange, turn.id, "result", message("agent", reply));
            }
        }
    }

    private static void respond(HttpExchange exchange, String id, String key, Object value) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, key, value));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
