package top.spco.kiko.ai;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.answer;
import static top.spco.kiko.KikoChecks.body;
import static top.spco.kiko.KikoChecks.expectIOException;
import static top.spco.kiko.KikoChecks.json;
import static top.spco.kiko.KikoChecks.response;

import top.spco.kiko.tool.KikoTools;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上下文分段摘要、计数路由缺失回退、SSE 流传输、超时预算与断连重试恢复测试。
 */
public final class KikoStreamAndSummaryChecks {
    private KikoStreamAndSummaryChecks() {}

    public static void check(Path memory) throws Exception {
        checkSummaryChunks();
        checkMissingCountRoute(memory);
        checkCountDisconnect();
        checkSearchStream();
        checkGenerationRetryBudget();
    }

    private static void checkSummaryChunks() throws Exception {
        var processed = new StringBuilder();
        int[] summaries = {0};
        var compression = new ContextCompression("test", AI, req -> {
            var body = json(body(req));
            String data = body.get("input").getAsString();
            String chunk = data.substring(data.indexOf("本段记录：\n") + "本段记录：\n".length());
            if (req.uri().getPath().endsWith("/input_tokens")) {
                int full = AI.compactThresholdTokens();
                return response("{\"input_tokens\":" + (chunk.length() > 65 ? full : 64) + "}");
            }
            assert data.contains("先前笔记：\n笔记" + summaries[0] + "\n");
            assert !body.has("tools") && !Character.isLowSurrogate(chunk.charAt(0));
            processed.append(chunk);
            return answer("笔记" + ++summaries[0]);
        });
        var records = new JsonArray();
        records.add(OpenAi.JSON.toJsonTree(Map.of("role", "user", "content", "箱📦在主世界".repeat(40))));
        assert compression.summarize("笔记0", records).equals("笔记" + summaries[0]) && summaries[0] > 1;
        assert processed.toString().equals(OpenAi.JSON.toJson(records.get(0)) + "\n");
    }

    private static void checkMissingCountRoute(Path memory) throws Exception {
        String model = "count-route-fixture";
        var input = json("{\"model\":\"count-route-fixture\",\"input\":\"请记住箱子坐标\"}");
        var first = new ContextCompression(model, AI, req -> {
            assert req.uri().getPath().endsWith("/responses/input_tokens");
            return model.equals(json(body(req)).get("model").getAsString())
                ? new OpenAi.Response(404, "404 page not found") : response("{\"input_tokens\":42}");
        });
        assert first.tokens(input).estimated();

        var history = new JsonArray();
        history.add(json("{\"role\":\"user\",\"content\":\"请记住旧箱子位置\"}"));
        try (var tools = new KikoTools(memory, AI, null, false)) {
            String reply = KikoAgent.run("箱子在哪？", model, AI, tools, req -> {
                assert req.uri().getPath().endsWith("/v1/responses") : req.uri();
                var items = json(body(req)).get("input");
                if (items.isJsonPrimitive()) {
                    assert items.getAsString().contains("请记住旧箱子位置");
                    return answer("测试交接笔记");
                }
                assert items.toString().contains("测试交接笔记") && !items.toString().contains("请记住旧箱子位置");
                return answer("完成");
            }, history, null, false);
            assert reply.equals("完成");
        }

        first.useModel("count-route-supported");
        input.addProperty("model", "count-route-supported");
        assert first.tokens(input).equals(new ContextCompression.TokenCount(42, false));
    }

    private static void checkSearchStream() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var seen = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                var out = exchange.getResponseBody();
                out.write((": keepalive\n\ndata: {\"type\":\"response.web_search_call.in_progress\",\"item_id\":\"w1\"}\n\n"
                    + "data: {\"type\":\"response.web_search_call.searching\",\"item_id\":\"w1\"}\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    if (!seen.await(3, TimeUnit.SECONDS)) return;
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                if (exchange.getRequestURI().getPath().equals("/cut")) return;
                out.write(("data: {\"type\":\"response.web_search_call.completed\",\"item_id\":\"w1\"}\n\n"
                    + "data: {\"type\":\"response.completed\",\ndata: \"response\":{\"status\":\"completed\",\"output\":[]}}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var states = new ConcurrentLinkedQueue<Boolean>();
            var response = OpenAi.send(HttpRequest.newBuilder(base.resolve("/ok")).build(), active -> {
                states.add(active);
                seen.countDown();
            });
            assert List.copyOf(states).equals(List.of(true, false)) && json(response.body()).has("output");
            var cutStates = new ConcurrentLinkedQueue<Boolean>();
            expectIOException("重试 5 次后仍失败", () -> OpenAi.send(HttpRequest.newBuilder(base.resolve("/cut")).build(),
                cutStates::add, new long[]{1, 1, 1, 1, 1}));
            assert cutStates.size() == 12 && List.copyOf(cutStates).getLast().equals(false);
        } finally {
            server.stop(0);
        }
    }

    private static void checkGenerationRetryBudget() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(workers);
            var released = new CountDownLatch(1);
            var attempts = new AtomicInteger();
            var stalled = new AtomicInteger();
            var slowBody = new AtomicInteger();
            server.createContext("/", ex -> {
                try (ex) {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (body.equals("stall")) {
                        if (stalled.incrementAndGet() == 1) {
                            released.await();
                            return;
                        }
                        // 单次重试可容纳 1.5s，但会超出两次尝试共享的总等待时间上限
                        Thread.sleep(1500);
                    }
                    if (body.equals("retry") && attempts.incrementAndGet() == 1) {
                        released.await();
                        return;
                    }
                    ex.sendResponseHeaders(200, 2);
                    ex.getResponseBody().write('o');
                    ex.getResponseBody().flush();
                    if (body.equals("slow-body")) {
                        slowBody.incrementAndGet();
                        Thread.sleep(1400);
                    }
                    ex.getResponseBody().write('k');
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            try {
                var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
                var request = HttpRequest.newBuilder(base.resolve("/v1/messages")).timeout(Duration.ofSeconds(2));
                var response = OpenAi.send(request.POST(HttpRequest.BodyPublishers.ofString("retry")).build(), ignored -> {}, new long[]{1});
                assert response.body().equals("ok") && attempts.get() == 2;
                var slow = request.uri(base.resolve("/v1/responses")).POST(HttpRequest.BodyPublishers.ofString("slow-body")).build();
                assert OpenAi.send(slow).body().equals("ok") && slowBody.get() == 1;
                var silent = request.POST(HttpRequest.BodyPublishers.ofString("stall")).build();
                expectIOException("总等待时间", () -> OpenAi.send(silent, ignored -> {}, new long[]{1}));
                assert stalled.get() == 2;
            } finally {
                released.countDown();
                server.stop(0);
            }
        }
    }

    private static void checkCountDisconnect() throws Exception {
        int[] counts = {0}, notes = {0};
        String[] firstBody = {null};
        var once = new ContextCompression("test", AI, req -> {
            if (req.uri().getPath().endsWith("/input_tokens")) {
                if (++counts[0] == 1) {
                    firstBody[0] = body(req);
                    throw new IOException("read failed", new EOFException());
                }
                assert firstBody[0].equals(body(req));
                return response("{\"input_tokens\":80}");
            }
            notes[0]++;
            return answer("笔记");
        });
        var records = new JsonArray();
        records.add(json("{\"role\":\"user\",\"content\":\"盘点东仓\"}"));
        assert once.summarize("", records).equals("笔记") && counts[0] == 2 && notes[0] == 1;

        counts[0] = 0;
        var broken = new ContextCompression("test", AI, req -> {
            counts[0]++;
            throw new EOFException("EOF reached while reading");
        });
        expectIOException("重试 5 次后仍失败", () -> broken.tokens(new JsonObject()));
        assert counts[0] == 6;
        expectIOException("EOF reached", () -> broken.post("responses", new JsonObject(), "模型回复"));
        assert counts[0] == 7;

        counts[0] = 0;
        var timeout = new ContextCompression("test", AI, req -> {
            if (++counts[0] == 2) return response("{\"input_tokens\":12}");
            throw new HttpConnectTimeoutException("HTTP connect timed out");
        });
        assert timeout.tokens(new JsonObject()).equals(new ContextCompression.TokenCount(12, false)) && counts[0] == 2;
        expectIOException("建立连接超时", () -> timeout.tokens(new JsonObject()));
        assert counts[0] == 8;
        expectIOException("HTTP connect timed out", () -> timeout.post("responses", new JsonObject(), "模型回复"));
        assert counts[0] == 9;

        counts[0] = 0;
        var readTimeout = new ContextCompression("test", AI, req -> {
            if (++counts[0] == 6) return response("{\"input_tokens\":33}");
            throw new HttpTimeoutException("request timed out");
        });
        assert readTimeout.tokens(new JsonObject()).equals(new ContextCompression.TokenCount(33, false)) && counts[0] == 6;
        expectIOException("请求超时", () -> readTimeout.tokens(new JsonObject()));
        assert counts[0] == 12;

        counts[0] = 0;
        notes[0] = 0;
        var tls = new ContextCompression("test", AI, req -> {
            if (req.uri().getPath().endsWith("/input_tokens")) {
                if (++counts[0] == 2) return response("{\"input_tokens\":80}");
                throw new IOException("connect failed", new SSLHandshakeException("Remote host terminated the handshake"));
            }
            notes[0]++;
            return answer("笔记");
        });
        assert tls.summarize("", records).equals("笔记") && counts[0] == 2 && notes[0] == 1;
        expectIOException("对端在 TLS 握手期间关闭了连接", () -> tls.tokens(new JsonObject()));
        assert counts[0] == 8;

        counts[0] = 0;
        var untrusted = new ContextCompression("test", AI, req -> {
            counts[0]++;
            throw new SSLHandshakeException("PKIX path building failed");
        });
        expectIOException("PKIX", () -> untrusted.tokens(new JsonObject()));
        assert counts[0] == 1;

        // 共享传输层固定使用 HTTP/1.1，最多自动重试 5 次，且不与上层计数重试叠加放大
        assert OpenAi.HTTP_VERSION == HttpClient.Version.HTTP_1_1 && OpenAi.MAX_RETRIES == 5;
        assert OpenAi.isRetryableReset(new IOException("Received RST_STREAM: Protocol error"));
        assert OpenAi.isRetryableReset(new HttpConnectTimeoutException("connect timed out"));
        assert !OpenAi.isRetryableReset(new ConnectException("Connection refused"));

        counts[0] = 0;
        var alreadyExhausted = new ContextCompression("test", AI, req -> {
            counts[0]++;
            throw new OpenAi.ExhaustedRetryException(new SSLHandshakeException("Remote host terminated the handshake"));
        });
        expectIOException("重试 5 次后仍失败", () -> alreadyExhausted.tokens(new JsonObject()));
        assert counts[0] == 1;

        counts[0] = 0;
        var rstStream = new ContextCompression("test", AI, req -> {
            if (++counts[0] == 6) return response("{\"input_tokens\":42}");
            throw new IOException("Received RST_STREAM: Protocol error");
        });
        assert rstStream.tokens(new JsonObject()).equals(new ContextCompression.TokenCount(42, false)) && counts[0] == 6;
        expectIOException("连接流被对端重置", () -> rstStream.tokens(new JsonObject()));
        assert counts[0] == 12;

        // 响应头发出前被对端直接断开连接：重试 5 次后在第 6 次成功返回
        try (var rawServer = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            int port = rawServer.getLocalPort();
            var attempts = new AtomicInteger();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 6; i++) {
                        try (var socket = rawServer.accept()) {
                            int n = attempts.incrementAndGet();
                            var in = socket.getInputStream();
                            byte[] buf = new byte[512];
                            in.read(buf);
                            if (n < 6) continue;
                            String resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok";
                            socket.getOutputStream().write(resp.getBytes(StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                    }
                } catch (IOException ignored) {}
            });
            var ok = OpenAi.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/test")).build(),
                ignored -> {}, new long[]{1, 1, 1, 1, 1});
            acceptor.join(3000);
            assert attempts.get() == 6 && ok.status() == 200 && ok.body().equals("ok");
        }

        // Chunked 编码流中途异常 EOF：重试 5 次后在第 6 次完整接收
        assert OpenAi.isRetryableReset(new IOException("chunked transfer encoding, state: READING_LENGTH"));
        try (var rawServer = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            int port = rawServer.getLocalPort();
            var attempts = new AtomicInteger();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 6; i++) {
                        try (var socket = rawServer.accept()) {
                            int n = attempts.incrementAndGet();
                            socket.getInputStream().read(new byte[512]);
                            var out = socket.getOutputStream();
                            String headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                            out.write(headers.getBytes(StandardCharsets.US_ASCII));
                            String part1 = "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"model\":\"claude\",\"content\":[],\"usage\":{}}}\n\n"
                                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"s1\",\"name\":\"web_search\",\"input\":{}}}\n\n";
                            byte[] p1 = part1.getBytes(StandardCharsets.UTF_8);
                            out.write((Integer.toHexString(p1.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            out.write(p1);
                            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                            if (n < 6) continue;
                            String part2 = "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}\n\n"
                                + "data: {\"type\":\"message_stop\"}\n\n";
                            byte[] p2 = part2.getBytes(StandardCharsets.UTF_8);
                            out.write((Integer.toHexString(p2.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            out.write(p2);
                            out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    }
                } catch (IOException ignored) {}
            });
            var states = new ConcurrentLinkedQueue<Boolean>();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/messages"))
                .header("anthropic-version", "2023-06-01").build();
            var ok = OpenAi.send(req, states::add, new long[]{1, 1, 1, 1, 1});
            acceptor.join(3000);
            assert attempts.get() == 6 && ok.status() == 200 && json(ok.body()).get("stop_reason").getAsString().equals("end_turn");
            var stateList = List.copyOf(states);
            assert !stateList.isEmpty() && stateList.size() % 2 == 0 && stateList.getLast().equals(false);
        }

        // Chunked 流连续 6 次半途断开后包装为中文友好错误提示
        try (var rawServer = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            int port = rawServer.getLocalPort();
            var attempts = new AtomicInteger();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 6; i++) {
                        try (var socket = rawServer.accept()) {
                            attempts.incrementAndGet();
                            socket.getInputStream().read(new byte[512]);
                            var out = socket.getOutputStream();
                            String partialChunk = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n5\r\n{\"id\"\r\n";
                            out.write(partialChunk.getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    }
                } catch (IOException ignored) {}
            });
            expectIOException("重试 5 次后仍失败", () -> OpenAi.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/broken")).build(),
                ignored -> {}, new long[]{1, 1, 1, 1, 1}));
            acceptor.join(3000);
            assert attempts.get() == 6;
        }

        // 已发出完整结束事件但网关漏写末尾 0\r\n\r\n 的 SSE 流首次即视为成功，不触发多余重试
        try (var rawServer = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            int port = rawServer.getLocalPort();
            var attempts = new AtomicInteger();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try (var socket = rawServer.accept()) {
                    attempts.incrementAndGet();
                    socket.getInputStream().read(new byte[512]);
                    var out = socket.getOutputStream();
                    String headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                    out.write(headers.getBytes(StandardCharsets.US_ASCII));
                    String sse = "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m2\",\"model\":\"claude\",\"content\":[],\"usage\":{}}}\n\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{}}\n\n"
                        + "data: {\"type\":\"message_stop\"}\n\n";
                    byte[] body = sse.getBytes(StandardCharsets.UTF_8);
                    out.write((Integer.toHexString(body.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (IOException ignored) {}
            });
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/messages"))
                .header("anthropic-version", "2023-06-01").build();
            var ok = OpenAi.send(req, ignored -> {}, new long[]{1, 1, 1, 1, 1});
            acceptor.join(3000);
            assert attempts.get() == 1 && ok.status() == 200 && json(ok.body()).get("id").getAsString().equals("m2");
        }
    }
}
