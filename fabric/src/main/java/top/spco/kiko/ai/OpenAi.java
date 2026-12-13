package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;
import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * OpenAI Responses API 协议客户端及多供应商共享 HTTP/SSE 传输层。
 *
 * <p>统一承载 OpenAI、Anthropic 与 Gemini 请求的连接池管理、HTTP 代理切换、首包超时保护、
 * 断流自动退避重试、SSE 事件流聚合以及诊断日志敏感凭据脱敏。
 */
public final class OpenAi {
    private static final Logger LOG = LogUtils.getLogger();
    private static final Pattern SECRET_TOKEN = Pattern.compile(
        "(?i)(bearer\\s+[A-Za-z0-9._\\-]+|sk-[A-Za-z0-9._\\-]{8,}|AIza[A-Za-z0-9._\\-]{20,})");
    public static final URI DEFAULT_BASE_URL = URI.create("https://api.openai.com/v1/");
    public static final Gson JSON = new GsonBuilder().serializeNulls().create();
    public static final HttpClient.Version HTTP_VERSION = HttpClient.Version.HTTP_1_1;
    public static final int MAX_RETRIES = 5;
    private static final Duration FIRST_HEADERS_TIMEOUT = Duration.ofSeconds(70);
    private static final long[] RETRY_BACKOFF_MS = {300, 600, 1000, 1500, 2000};
    // OpenAI、Anthropic 与 Gemini 共享底层传输客户端；强制使用 HTTP/1.1 以规避 JDK HTTP/2 连接池的 RST_STREAM 重置问题。
    private static final HttpClient HTTP = buildClient("");
    private static final ConcurrentHashMap<String, HttpClient> PROXY_CLIENTS = new ConcurrentHashMap<>();

    private OpenAi() {}

    private static HttpClient buildClient(String normalizedProxy) {
        return HttpClient.newBuilder()
            .version(HTTP_VERSION)
            .connectTimeout(Duration.ofSeconds(10))
            .proxy(KikoProxy.selectorFor(normalizedProxy))
            .build();
    }

    /**
     * 按配置的 HTTP 代理地址获取或复用 {@link HttpClient}；缓存满时异步关闭被驱逐的代理客户端。
     */
    public static HttpClient clientFor(KikoAiConfig config) {
        String spec = config == null || config.proxy() == null ? "" : config.proxy().strip();
        if (spec.isEmpty()) return HTTP;
        if (PROXY_CLIENTS.size() >= 8 && !PROXY_CLIENTS.containsKey(spec)) {
            for (String key : List.copyOf(PROXY_CLIENTS.keySet())) {
                HttpClient evicted = PROXY_CLIENTS.remove(key);
                if (evicted != null) {
                    Thread.ofVirtual().start(evicted::close);
                }
            }
        }
        return PROXY_CLIENTS.computeIfAbsent(spec, OpenAi::buildClient);
    }

    public static Transport transport(KikoAiConfig config) {
        return request -> send(request, config, ignored -> {}, RETRY_BACKOFF_MS);
    }

    public record Response(int status, String body) {}

    public static final class ExhaustedRetryException extends IOException {
        public ExhaustedRetryException(IOException cause) {
            super(describeExhausted(cause), cause);
        }

        private static String describeExhausted(IOException cause) {
            if (cause instanceof StreamInterruptedException) {
                return "模型回复流在完成前中断，重试 " + MAX_RETRIES + " 次后仍失败。请稍后重试或检查网络与网关。";
            }
            for (Throwable t = cause; t != null; t = t.getCause()) {
                if (t instanceof HttpConnectTimeoutException) {
                    return "连接模型服务超时，重试 " + MAX_RETRIES + " 次后仍失败。请稍后重试或检查网络与网关。";
                }
            }
            return "与模型服务的连接在传输中中断，重试 " + MAX_RETRIES + " 次后仍失败。请稍后重试或检查网络与网关。";
        }
    }

    private static final class StreamInterruptedException extends IOException {
        StreamInterruptedException() {
            super("模型回复流在完成前中断了。");
        }
    }

    public static final class HttpStatusException extends IOException {
        public final int status;

        public HttpStatusException(String operation, int status) {
            super(operation + "失败（HTTP " + status + "）。");
            this.status = status;
        }
    }

    /**
     * 从已完成状态的统一响应 JSON 中提取所有非旁白（非 {@code commentary}）文本输出块。
     */
    public static String completedText(JsonObject reply) {
        var text = new StringBuilder();
        if (reply.get("status") instanceof JsonPrimitive st && "completed".equals(st.getAsString())
            && reply.get("output") instanceof JsonArray outArr) {
            for (var output : outArr) {
                if (!(output instanceof JsonObject msg)) continue;
                if (!(msg.get("type") instanceof JsonPrimitive tp) || !"message".equals(tp.getAsString())) continue;
                if (msg.get("phase") instanceof JsonPrimitive phase && "commentary".equals(phase.getAsString())) continue;
                if (!(msg.get("content") instanceof JsonArray contentArr)) continue;
                for (var block : contentArr) {
                    if (!(block instanceof JsonObject part)) continue;
                    if (part.get("type") instanceof JsonPrimitive pType && "output_text".equals(pType.getAsString())
                        && part.get("text") instanceof JsonPrimitive txt && txt.isString()) {
                        text.append(txt.getAsString());
                    }
                }
            }
        }
        return text.toString();
    }

    private static String code(JsonObject object, String field) {
        if (object == null || !(object.get(field) instanceof JsonPrimitive value) || !value.isString()) return "";
        String code = value.getAsString();
        return code.matches("[a-z][a-z0-9_]{0,63}") ? code : "";
    }

    static boolean outputLimitReached(JsonObject reply) {
        return "incomplete".equals(code(reply, "status")) && reply.get("incomplete_details") instanceof JsonObject details
            && "max_output_tokens".equals(code(details, "reason"));
    }

    static String replyProblem(JsonObject reply) {
        String status = code(reply, "status");
        if ("completed".equals(status)) {
            return reply.get("output") instanceof JsonArray ? null : "模型返回的回复缺少有效的 output 数组。";
        }
        if (outputLimitReached(reply)) return "模型达到了输出 Token 上限（max_output_tokens），本轮回复被截断。";
        String reason = reply.get("incomplete_details") instanceof JsonObject details ? code(details, "reason") : "";
        if ("content_filter".equals(reason)) return "模型服务因内容过滤中止了回复（content_filter）。";
        if (reason.isEmpty() && reply.get("error") instanceof JsonObject error) reason = code(error, "code");
        return "模型服务未完成回复（" + (status.isEmpty() ? "缺少有效状态" : "状态 " + status)
            + (reason.isEmpty() ? "，未提供原因" : "，原因 " + reason) + "）。";
    }

    @FunctionalInterface
    public interface Transport {
        Response send(HttpRequest request) throws IOException, InterruptedException;
    }

    public static Response send(HttpRequest request) throws IOException, InterruptedException {
        return send(request, null, ignored -> {}, RETRY_BACKOFF_MS);
    }

    public static Response send(HttpRequest request, Consumer<Boolean> searchActivity) throws IOException, InterruptedException {
        return send(request, null, searchActivity, RETRY_BACKOFF_MS);
    }

    public static Response send(HttpRequest request, KikoAiConfig config, Consumer<Boolean> searchActivity)
        throws IOException, InterruptedException {
        return send(request, config, searchActivity, RETRY_BACKOFF_MS);
    }

    public static Response send(HttpRequest request, Consumer<Boolean> searchActivity, long[] backoffMs)
        throws IOException, InterruptedException {
        return send(request, null, searchActivity, backoffMs);
    }

    /**
     * 发送 HTTP 请求并自动解析 SSE 流式响应；遇到连接重置、流提前中断或首包响应头超时时按退避策略重试。
     */
    public static Response send(HttpRequest request, KikoAiConfig config, Consumer<Boolean> searchActivity, long[] backoffMs)
        throws IOException, InterruptedException {
        HttpClient client = clientFor(config);
        String path = request.uri().getPath();
        boolean generation = request.method().equals("POST") && request.timeout().isPresent() && path != null
            && (path.endsWith("/responses") || path.endsWith("/messages")
                || path.endsWith(":generateContent") || path.endsWith(":streamGenerateContent"));
        long budget = generation ? request.timeout().orElseThrow().toNanos() : 0;
        long started = System.nanoTime();
        long deadline = started + budget;
        long firstHeadersDeadline = started + Math.min(FIRST_HEADERS_TIMEOUT.toNanos(), budget / 2);
        int maxAttempts = MAX_RETRIES + 1;
        for (int attempt = 1; ; attempt++) {
            long attemptStarted = System.nanoTime();
            int[] statusCode = {0};
            boolean[] eventStream = {false};
            var stream = new SearchEvents(searchActivity,
                request.headers().firstValue("anthropic-version").isPresent(),
                request.headers().firstValue("x-goog-api-key").isPresent());
            try {
                HttpResponse.BodyHandler<String> handler = info -> {
                    statusCode[0] = info.statusCode();
                    if (info.statusCode() / 100 == 2 && info.headers().firstValue("Content-Type").orElse("")
                            .split(";", 2)[0].strip().equalsIgnoreCase("text/event-stream")) {
                        eventStream[0] = true;
                        return HttpResponse.BodySubscribers.fromLineSubscriber(stream, SearchEvents::finish, StandardCharsets.UTF_8, null);
                    }
                    return HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
                };
                HttpResponse<String> response = generation
                    ? sendGeneration(client, request, handler, deadline, attempt == 1 ? firstHeadersDeadline : deadline)
                    : client.send(request, handler);
                if (response.body() == null) {
                    stream.resetSearch();
                    throw new StreamInterruptedException();
                }
                return new Response(response.statusCode(), response.body());
            } catch (IOException failure) {
                if (eventStream[0] && statusCode[0] / 100 == 2 && isRetryableReset(failure)) {
                    String completed = stream.finish();
                    if (completed != null) return new Response(statusCode[0], completed);
                } else {
                    stream.resetSearch();
                }
                boolean headerRetry = failure instanceof FirstHeadersTimeout;
                if ((!headerRetry && !isRetryableReset(failure)) || Thread.currentThread().isInterrupted()) {
                    throw failure;
                }
                if (attempt >= maxAttempts) {
                    throw new ExhaustedRetryException(failure);
                }
                long delay = backoffMs[Math.min(attempt - 1, backoffMs.length - 1)];
                long remainingMs = generation ? TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()) : -1;
                if (generation && remainingMs <= delay) throw new HttpTimeoutException("模型请求的总等待时间已用完。");
                LOG.warn("麦泽请求重试 endpoint={} attempt={}/{} elapsedMs={} waitMs={} remainingMs={} reason={}",
                    request.uri().getPath(), attempt, maxAttempts,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attemptStarted), delay, remainingMs,
                    headerRetry ? "等待响应头超时" : failure.getClass().getSimpleName());
                if (delay > 0) Thread.sleep(delay);
            }
        }
    }

    private static final class FirstHeadersTimeout extends HttpTimeoutException {
        FirstHeadersTimeout() {
            super("首次请求等待响应头超时");
        }
    }

    private static HttpResponse<String> sendGeneration(HttpClient client, HttpRequest request,
            HttpResponse.BodyHandler<String> handler, long deadline, long headersDeadline)
            throws IOException, InterruptedException {
        if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("模型请求的总等待时间已用完。");
        var headers = new CompletableFuture<Void>();
        var response = client.sendAsync(request, info -> {
            headers.complete(null);
            return handler.apply(info);
        });
        try {
            // 在 150 秒总预算下限制首次等待响应头最多 70 秒，为首包卡死场景保留充足的重试时间预算。
            if (headersDeadline != deadline) {
                try {
                    CompletableFuture.anyOf(headers, response).get(headersDeadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException noHeaders) {
                    throw new FirstHeadersTimeout();
                }
            }
            return response.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            throw new HttpTimeoutException("模型请求的总等待时间已用完。");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) throw io;
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failed.getCause() instanceof Error error) throw error;
            throw new IOException("模型请求失败", failed.getCause());
        } finally {
            if (!response.isDone()) response.cancel(true);
        }
    }

    /**
     * 判断传输异常是否属于可安全重放的网络瞬断或流重置（排除目标端口拒绝连接等确定性错误）。
     */
    public static boolean isRetryableReset(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof NoRouteToHostException) return false;
            if (cause instanceof StreamInterruptedException) return true;
            if (cause instanceof HttpConnectTimeoutException) return true;
            if (cause instanceof EOFException || cause instanceof SocketException) return true;
            if (cause instanceof SSLHandshakeException
                && "Remote host terminated the handshake".equals(cause.getMessage())) return true;
            String message = cause.getMessage();
            if (message != null && (message.contains("RST_STREAM") || message.contains("GOAWAY")
                || message.contains("Connection reset") || message.contains("EOF reached while reading")
                || message.contains("chunked transfer encoding"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按行订阅 SSE 事件流，跟踪联网搜索活跃状态并在结束时组装完整响应 JSON。
     */
    private static final class SearchEvents implements Flow.Subscriber<String> {
        private final Consumer<Boolean> activity;
        private final HashSet<String> searches = new HashSet<>();
        private final StringBuilder data = new StringBuilder();
        private String result;
        private final AnthropicEvents claude;
        private final GeminiEvents gemini;

        public SearchEvents(Consumer<Boolean> activity, boolean anthropic, boolean geminiStream) {
            this.activity = activity;
            this.claude = anthropic ? new AnthropicEvents(activity) : null;
            this.gemini = !anthropic && geminiStream ? new GeminiEvents(activity) : null;
        }

        @Override
        public void onSubscribe(Flow.Subscription sub) {
            sub.request(Long.MAX_VALUE);
        }

        @Override
        public void onError(Throwable error) {
            // 底层传输错误由 HttpClient 直接传播至 send() 调用方。
        }

        @Override
        public synchronized void onComplete() {
            try {
                event();
            } catch (RuntimeException ignored) {
            }
            resetSearch();
        }

        @Override
        public synchronized void onNext(String line) {
            if (line.isEmpty()) {
                try {
                    event();
                } catch (RuntimeException ignored) {
                }
            } else if (line.startsWith("data:")) {
                data.append(line.substring(5)).append('\n');
            }
        }

        synchronized String finish() {
            try {
                event();
            } catch (RuntimeException ignored) {
            }
            resetSearch();
            return result;
        }

        synchronized void resetSearch() {
            if (claude != null) claude.resetSearch();
            if (gemini != null) gemini.resetSearch();
            if (!searches.isEmpty()) {
                searches.clear();
                activity.accept(false);
            }
        }

        private void event() {
            if (data.isEmpty()) return;
            String payload = data.toString().strip();
            data.setLength(0);
            if (payload.isEmpty() || payload.equals("[DONE]")) return;
            var e = JsonParser.parseString(payload).getAsJsonObject();
            if (claude != null) {
                result = claude.accept(e);
                return;
            }
            if (gemini != null) {
                result = gemini.accept(e);
                return;
            }
            String type = e.get("type") instanceof JsonPrimitive t && t.isString() ? t.getAsString() : "";
            switch (type) {
                case "response.web_search_call.in_progress", "response.web_search_call.searching",
                     "response.web_search_call.completed" -> {
                    String id = e.get("item_id") instanceof JsonPrimitive itemPrim && itemPrim.isString()
                        ? itemPrim.getAsString() : "";
                    boolean idle = searches.isEmpty();
                    if (type.endsWith(".completed")) searches.remove(id);
                    else searches.add(id);
                    if (idle != searches.isEmpty()) activity.accept(!searches.isEmpty());
                }
                case "response.completed", "response.incomplete", "response.failed" -> {
                    if (e.get("response") instanceof JsonObject respObj) result = respObj.toString();
                }
                case "error" -> {
                    var failure = new JsonObject();
                    failure.addProperty("code", code(e, "code"));
                    var reply = new JsonObject();
                    reply.addProperty("status", "failed");
                    reply.add("error", failure);
                    result = reply.toString();
                }
            }
        }
    }

    public static HttpRequest.Builder request(URI uri, String key, Duration timeout) {
        if (key.chars().anyMatch(character -> character < 33 || character > 126)) {
            throw new IllegalArgumentException("OpenAI 密钥格式无效。");
        }
        return HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Authorization", "Bearer " + key);
    }

    public static JsonObject read(Transport transport, HttpRequest request, String operation) throws IOException, InterruptedException {
        Response response = transport.send(request);
        if (response.status() < 200 || response.status() >= 300) {
            String uriPath = request.uri().getPath();
            boolean tokenProbe = uriPath != null
                && (uriPath.endsWith("/input_tokens") || uriPath.endsWith("/count_tokens") || uriPath.endsWith(":countTokens"))
                && response.status() != 401;
            String detail = sanitizeDiagnostic(response.body());
            if (tokenProbe) {
                LOG.debug("{}返回 HTTP {} ({} {}): {}", operation, response.status(), request.method(), request.uri(), detail);
            } else {
                LOG.warn("{}返回 HTTP {} ({} {}): {}", operation, response.status(), request.method(), request.uri(), detail);
            }
            throw new HttpStatusException(operation, response.status());
        }
        try {
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException(operation + "返回了无效的 JSON 响应。", invalid);
        }
    }

    public static String sanitizeDiagnostic(String raw) {
        if (raw == null || raw.isBlank()) return "(空响应体)";
        String redacted = SECRET_TOKEN.matcher(raw).replaceAll("[REDACTED]");
        String singleLine = redacted.replace('\r', ' ').replace('\n', ' ').strip();
        return singleLine.length() <= 600 ? singleLine : singleLine.substring(0, 600) + "…";
    }
}
