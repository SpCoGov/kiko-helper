package top.spco.kiko.session;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 在收到真实模型请求后，由测试明确放行每一次回复，不依赖两个线程的自然时序。 */
final class LoopbackModel implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;
    private final BlockingQueue<Request> main = new LinkedBlockingQueue<>();
    private final BlockingQueue<Request> intents = new LinkedBlockingQueue<>();
    private final Path config;
    private final String saved;
    private int sequence;

    record Request(JsonObject input, CompletableFuture<Object> result) {
        void reply(String text) {
            result.complete(Map.of("type", "message", "role", "assistant", "content",
                List.of(Map.of("type", "output_text", "text", text))));
        }

        void call(String id, String name, String arguments) {
            result.complete(Map.of("type", "function_call", "name", name, "call_id", id, "arguments", arguments));
        }
    }

    LoopbackModel(Path config) throws IOException {
        Path root = Path.of(System.getProperty("kiko.test.dir")).toRealPath();
        if (!root.equals(Path.of("").toRealPath()) || !config.toRealPath().startsWith(root)) {
            throw new IllegalStateException("Only run in the isolated GameTest folder");
        }
        this.config = config;
        saved = Files.readString(config);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(workers);
        Files.writeString(config, """
            provider = "openai"
            api_key = "local-fixture"
            default_model = "test-model"
            proxy = "direct"
            base_url = "http://127.0.0.1:%d/v1/"
            web_search = false
            max_tool_calls = 12
            """.formatted(server.getAddress().getPort()));
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var payload = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            var input = payload.getAsJsonObject().get("input");
            Object body;
            if (exchange.getRequestURI().getPath().endsWith("input_tokens")) {
                body = Map.of("input_tokens", 200);
            } else {
                boolean intent = input != null && input.isJsonPrimitive() && input.getAsString().contains("玩家的新消息");
                var request = new Request(intent ? JsonParser.parseString(input.getAsString()).getAsJsonObject() : null,
                    new CompletableFuture<>());
                (intent ? intents : main).add(request);
                try {
                    body = Map.of("status", "completed", "output", List.of(request.result().get(20, TimeUnit.SECONDS)));
                } catch (Exception ex) {
                    throw new IOException("Missing scripted response", ex);
                }
            }
            byte[] data = JSON.toJson(body).getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }
    }

    private Request next(BlockingQueue<Request> queue, String label) throws InterruptedException {
        var request = queue.poll(10, TimeUnit.SECONDS);
        if (request == null) throw new AssertionError("No model request for " + label);
        return request;
    }

    Request chat(String label) throws InterruptedException {
        return next(main, label);
    }

    Request intent(String target, String message) throws InterruptedException {
        var request = next(intents, message);
        var data = request.input();
        if (!data.get("当前任务").getAsString().equals(target) || !data.get("玩家的新消息").getAsString().equals(message)) {
            throw new AssertionError("Wrong intent target, expected " + target + " / " + message + ", got " + data);
        }
        return request;
    }

    void classify(Request request, String action) {
        request.call("intent_" + ++sequence, "manage_kiko",
            JSON.toJson(Map.of("action", action, "argument", "", "number", 0)));
    }

    void tool(String name, String fields) throws InterruptedException {
        chat(name).call("step_" + ++sequence, name, JsonParser.parseString("{" + fields + "}").toString());
    }

    @Override public void close() throws IOException {
        server.stop(0);
        workers.shutdownNow();
        Files.writeString(config, saved);
    }
}
