package top.spco.kiko.tool;

import top.spco.kiko.ai.KikoProxy;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

/**
 * 多语言 Minecraft Wiki 只读检索与 Wikitext 章节解析客户端（{@code mcw_wiki_search} / {@code mcw_wiki_read}）。
 *
 * <p>支持 20 种语言子站、Gzip 响应体积双层限流、重定向锚点自动跳转、忽略注释与代码块的标题层级切片及路径后缀回退匹配。
 */
public final class McwWiki {
    public static final String DEFAULT_LANG = "zh";
    public static final List<String> SUPPORTED_LANGS = List.of(
        "zh", "en", "lzh", "ja", "ko", "de", "fr", "es", "pt", "ru",
        "cs", "el", "hu", "id", "it", "nl", "pl", "th", "tr", "uk"
    );
    private static final List<String> RAW_TAGS = List.of("nowiki", "pre", "syntaxhighlight", "source", "math");
    private static final int DEFAULT_MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final String USER_AGENT = "KikoHelper/0.1 (Minecraft Wiki Readonly Tool)";

    private static final HttpClient DEFAULT_CLIENT = buildClient("");
    private static final ConcurrentHashMap<String, HttpClient> PROXY_CLIENTS = new ConcurrentHashMap<>();

    private final Function<String, URI> baseUriResolver;
    private final String proxy;
    private final int maxResponseBytes;

    public McwWiki() {
        this(McwWiki::wikiBaseUri, "", DEFAULT_MAX_RESPONSE_BYTES);
    }

    public McwWiki(Function<String, URI> baseUriResolver) {
        this(baseUriResolver, "", DEFAULT_MAX_RESPONSE_BYTES);
    }

    public McwWiki(Function<String, URI> baseUriResolver, String proxy, int maxResponseBytes) {
        this.baseUriResolver = Objects.requireNonNull(baseUriResolver, "baseUriResolver");
        this.proxy = proxy == null ? "" : proxy.strip();
        this.maxResponseBytes = Math.max(1024, maxResponseBytes);
    }

    public McwWiki withProxy(String configuredProxy) {
        String normalized = configuredProxy == null ? "" : configuredProxy.strip();
        if (normalized.equals(this.proxy)) return this;
        return new McwWiki(this.baseUriResolver, normalized, this.maxResponseBytes);
    }

    public static final class Failure extends IOException {
        public Failure(String reason) { super(reason); }
    }

    private static HttpClient buildClient(String normalizedProxy) {
        return HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .proxy(KikoProxy.selectorFor(normalizedProxy))
            .build();
    }

    private static HttpClient clientFor(String normalizedProxy) {
        if (normalizedProxy == null || normalizedProxy.isEmpty()) return DEFAULT_CLIENT;
        if (PROXY_CLIENTS.size() >= 8 && !PROXY_CLIENTS.containsKey(normalizedProxy)) {
            for (String key : List.copyOf(PROXY_CLIENTS.keySet())) {
                HttpClient evicted = PROXY_CLIENTS.remove(key);
                if (evicted != null) {
                    Thread.ofVirtual().start(evicted::close);
                }
            }
        }
        return PROXY_CLIENTS.computeIfAbsent(normalizedProxy, McwWiki::buildClient);
    }

    public static String normalizeLang(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_LANG;
        String code = switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "zh-cn", "zh-tw", "zh-hk", "zh-hans", "zh-hant" -> "zh";
            case "zh-classical" -> "lzh";
            default -> raw.strip().toLowerCase(Locale.ROOT);
        };
        return SUPPORTED_LANGS.contains(code) ? code : null;
    }

    public static String langLabel(String raw) {
        String lang = normalizeLang(raw);
        if (lang == null || DEFAULT_LANG.equals(lang)) return "中文";
        return switch (lang) {
            case "en" -> "英文";
            case "lzh" -> "文言";
            case "ja" -> "日文";
            case "ko" -> "韩文";
            case "de" -> "德文";
            case "fr" -> "法文";
            case "es" -> "西班牙文";
            case "pt" -> "葡萄牙文";
            case "ru" -> "俄文";
            default -> lang;
        };
    }

    public static URI wikiBaseUri(String lang) {
        return "en".equals(lang)
            ? URI.create("https://minecraft.wiki/")
            : URI.create("https://" + lang + ".minecraft.wiki/");
    }

    public Object search(String input) throws IOException, InterruptedException {
        return search(input, DEFAULT_LANG);
    }

    public Object search(String input, String lang) throws IOException, InterruptedException {
        String normalized = normalizeLang(lang);
        if (normalized == null) {
            return Map.of("error", "不支持的 Wiki 语言代码，可选值：" + String.join(", ", SUPPORTED_LANGS));
        }
        String query = input == null ? "" : input.strip();
        if (!valid(query)) return Map.of("error", "请输入公开的 Wiki 搜索关键词。");

        JsonObject root = callApi(normalized, Map.of(
            "action", "query",
            "format", "json",
            "formatversion", "2",
            "utf8", "1",
            "list", "search",
            "srnamespace", "0",
            "srlimit", "5",
            "srprop", "snippet",
            "srsearch", query
        ));

        JsonObject queryObj = root.get("query") instanceof JsonObject q ? q : null;
        JsonArray rows = queryObj != null && queryObj.get("search") instanceof JsonArray arr ? arr : new JsonArray();
        var results = new JsonArray();
        for (JsonElement entry : rows) {
            if (!(entry instanceof JsonObject row)) continue;
            if (!(row.get("title") instanceof JsonElement t) || !t.isJsonPrimitive()) continue;
            String title = t.getAsString();
            String rawSnippet = row.get("snippet") instanceof JsonElement s && s.isJsonPrimitive()
                ? s.getAsString()
                : "";
            var hit = link(normalized, title);
            hit.addProperty("snippet", clip(cleanSnippet(rawSnippet), 320));
            results.add(hit);
            if (results.size() == 5) break;
        }
        return Map.of("lang", normalized, "results", results);
    }

    public Object read(String input) throws IOException, InterruptedException {
        return read(input, DEFAULT_LANG);
    }

    public Object read(String input, String lang) throws IOException, InterruptedException {
        String normalized = normalizeLang(lang);
        if (normalized == null) {
            return Map.of("error", "不支持的 Wiki 语言代码，可选值：" + String.join(", ", SUPPORTED_LANGS));
        }
        String selector = input == null ? "" : input.strip();
        String[] path = selector.split("#", -1);
        if (!valid(selector) || Arrays.stream(path).anyMatch(String::isBlank) || selector.contains("|")) {
            return Map.of("error", "请输入单个词条名或完整的 词条#章节 路径。");
        }

        JsonObject root = callApi(normalized, Map.of(
            "action", "query",
            "format", "json",
            "formatversion", "2",
            "utf8", "1",
            "redirects", "1",
            "prop", "revisions",
            "rvprop", "content",
            "rvslots", "main",
            "titles", path[0]
        ));

        JsonObject queryObj = root.get("query") instanceof JsonObject q ? q : null;
        JsonArray pages = queryObj != null && queryObj.get("pages") instanceof JsonArray arr ? arr : null;
        if (pages == null || pages.isEmpty() || !(pages.get(0) instanceof JsonObject page)) {
            throw new Failure("未找到 Wiki 词条，请先搜索词条名。");
        }
        if (isTrue(page, "missing") || isTrue(page, "invalid")) {
            throw new Failure("未找到 Wiki 词条，请先搜索词条名。");
        }

        String resolvedTitle = page.get("title") instanceof JsonElement t && t.isJsonPrimitive()
            ? t.getAsString()
            : path[0];
        String wikitext = extractRevisionContent(page);
        if (wikitext == null) {
            throw new Failure("未找到 Wiki 词条，请先搜索词条名。");
        }

        ParsedArticle article = parseWikitext(wikitext);
        var result = link(normalized, resolvedTitle);

        List<String> requestedSection = path.length > 1
            ? List.of(Arrays.copyOfRange(path, 1, path.length))
            : List.of();
        String explicitSectionLabel = path.length > 1 ? selector.substring(selector.indexOf('#') + 1) : null;

        // 当仅请求词条标题但重定向带有 #章节 锚点时，自动定位并直接返回对应目标章节。
        if (requestedSection.isEmpty()) {
            String redirectFragment = extractRedirectFragment(queryObj);
            if (redirectFragment != null && !redirectFragment.isBlank()) {
                SectionSlice target = article.findSection(List.of(redirectFragment.split("#")));
                if (target != null) {
                    String excerpt = clip(target.content(), 5000);
                    result.addProperty("content", excerpt);
                    result.addProperty("truncated", excerpt.length() < target.content().length());
                    result.addProperty("section", target.joinedPath());
                    return result;
                }
            }

            String intro = article.intro();
            String excerpt = clip(intro, 5000);
            result.addProperty("content", excerpt);
            result.addProperty("truncated", excerpt.length() < intro.length());

            var sections = new JsonArray();
            int count = Math.min(40, article.sections().size());
            for (int i = 0; i < count; i++) {
                sections.add(clip(article.sections().get(i).joinedPath(), 256));
            }
            result.add("sections", sections);
            result.addProperty("sections_truncated", article.sections().size() > 40);
            return result;
        }

        SectionSlice matched = article.findSection(requestedSection);
        if (matched == null) {
            throw new Failure("未找到该章节，请先查词条目录。");
        }
        String content = matched.content();
        String excerpt = clip(content, 5000);
        result.addProperty("content", excerpt);
        result.addProperty("truncated", excerpt.length() < content.length());
        result.addProperty("section", explicitSectionLabel);
        return result;
    }

    private JsonObject callApi(String lang, Map<String, String> params) throws IOException, InterruptedException {
        URI base = baseUriResolver.apply(lang);
        var query = new StringBuilder();
        for (var entry : params.entrySet()) {
            if (!query.isEmpty()) query.append('&');
            query.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        URI endpoint = base.resolve("api.php?" + query);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
            .timeout(REQUEST_TIMEOUT)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("Accept-Encoding", "gzip")
            .GET()
            .build();

        HttpResponse<InputStream> response;
        try {
            response = clientFor(proxy).send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException timedOut) {
            throw new Failure("Wiki 查询超时，请稍后重试。");
        } catch (IOException networkError) {
            throw new Failure("Wiki 查询失败，请检查 Wiki 网络连接或服务端配置。");
        }

        byte[] bodyBytes;
        try (InputStream raw = response.body()) {
            boolean gzip = response.headers().allValues("Content-Encoding").stream()
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("gzip"));
            bodyBytes = readBounded(raw, gzip, maxResponseBytes);
        } catch (Failure sizeFailure) {
            throw sizeFailure;
        } catch (IOException streamFailure) {
            throw new Failure("Wiki 输出过大或读取失败，请缩小查询范围。");
        }

        if (response.statusCode() != 200) {
            throw new Failure("Wiki 查询失败（HTTP " + response.statusCode() + "），请检查网络连接或服务端配置。");
        }

        String text = new String(bodyBytes, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (RuntimeException invalidJson) {
            throw new Failure("Wiki 返回的数据格式无效。");
        }
        if (!(parsed instanceof JsonObject obj)) {
            throw new Failure("Wiki 返回的数据格式无效。");
        }
        if (obj.has("error") && !obj.get("error").isJsonNull()) {
            throw new Failure("Wiki 查询失败，请检查网络连接或服务端配置。");
        }
        return obj;
    }

    private static byte[] readBounded(InputStream raw, boolean gzip, int maxBytes) throws IOException {
        // 先限制压缩传输字节上限，再限制解压后的明文载荷上限，防止超大词条或压缩炸弹耗尽内存。
        byte[] wire = raw.readNBytes(maxBytes + 1);
        if (wire.length > maxBytes) {
            throw new Failure("Wiki 输出过大或读取失败，请缩小查询范围。");
        }
        if (!gzip || wire.length == 0) {
            return wire;
        }
        try (InputStream unzipped = new GZIPInputStream(new ByteArrayInputStream(wire))) {
            byte[] decoded = unzipped.readNBytes(maxBytes + 1);
            if (decoded.length > maxBytes) {
                throw new Failure("Wiki 输出过大或读取失败，请缩小查询范围。");
            }
            return decoded;
        }
    }

    private static boolean isTrue(JsonObject obj, String key) {
        return obj.get(key) instanceof JsonElement el && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean() && el.getAsBoolean();
    }

    private static String extractRevisionContent(JsonObject page) {
        if (!(page.get("revisions") instanceof JsonArray revs) || revs.isEmpty()) return null;
        if (!(revs.get(0) instanceof JsonObject rev)) return null;
        if (rev.get("slots") instanceof JsonObject slots
            && slots.get("main") instanceof JsonObject main
            && main.get("content") instanceof JsonElement c && c.isJsonPrimitive()) {
            return c.getAsString();
        }
        if (rev.get("content") instanceof JsonElement legacy && legacy.isJsonPrimitive()) {
            return legacy.getAsString();
        }
        return null;
    }

    private static String extractRedirectFragment(JsonObject queryObj) {
        if (queryObj == null || !(queryObj.get("redirects") instanceof JsonArray redirects) || redirects.isEmpty()) {
            return null;
        }
        JsonElement last = redirects.get(redirects.size() - 1);
        if (last instanceof JsonObject redir
            && redir.get("tofragment") instanceof JsonElement frag
            && frag.isJsonPrimitive()) {
            return frag.getAsString();
        }
        return null;
    }

    record SectionSlice(int depth, String title, String rawTitle, List<String> path, String joinedPath, String content) {}

    record ParsedArticle(String intro, List<SectionSlice> sections) {
        SectionSlice findSection(List<String> requestedPath) {
            if (requestedPath.isEmpty() || sections.isEmpty()) return null;
            List<String> cleanedReq = requestedPath.stream().map(String::strip).toList();
            String joinedReq = String.join("#", cleanedReq);

            // 1. 精确层级路径匹配
            for (SectionSlice s : sections) {
                if (s.joinedPath().equals(joinedReq)) return s;
            }
            // 2. 忽略大小写的层级路径匹配
            for (SectionSlice s : sections) {
                if (s.joinedPath().equalsIgnoreCase(joinedReq)) return s;
            }
            // 3. 路径后缀匹配（例如调用方省略父标题时，用「容器」匹配「用途#容器」）
            for (SectionSlice s : sections) {
                if (endsWithSegments(s.path(), cleanedReq, false)) return s;
            }
            for (SectionSlice s : sections) {
                if (endsWithSegments(s.path(), cleanedReq, true)) return s;
            }
            return null;
        }

        private static boolean endsWithSegments(List<String> full, List<String> suffix, boolean ignoreCase) {
            if (suffix.size() > full.size()) return false;
            int offset = full.size() - suffix.size();
            for (int i = 0; i < suffix.size(); i++) {
                String a = full.get(offset + i);
                String b = suffix.get(i);
                if (ignoreCase ? !a.equalsIgnoreCase(b) : !a.equals(b)) return false;
            }
            return true;
        }
    }

    private record RawHeading(int depth, String title, String rawTitle, int startOffset) {}

    static ParsedArticle parseWikitext(String wikitext) {
        if (wikitext == null || wikitext.isEmpty()) {
            return new ParsedArticle("", List.of());
        }
        int len = wikitext.length();
        // 0 = 普通 Wikitext，1 = HTML 注释 <!-- ... --> 内部，2 = <nowiki>/<pre>/<syntaxhighlight>/<source>/<math> 标签内部
        byte[] state = markIgnoredSpans(wikitext);

        var headings = new ArrayList<RawHeading>();
        int lineStart = 0;
        while (lineStart < len) {
            int lineEnd = lineStart;
            while (lineEnd < len && wikitext.charAt(lineEnd) != '\n') {
                lineEnd++;
            }
            int contentEnd = (lineEnd > lineStart && wikitext.charAt(lineEnd - 1) == '\r') ? lineEnd - 1 : lineEnd;
            RawHeading heading = tryParseHeadingLine(wikitext, state, lineStart, contentEnd);
            if (heading != null) {
                headings.add(heading);
            }
            lineStart = lineEnd + 1;
        }

        if (headings.isEmpty()) {
            return new ParsedArticle(stripTrailingNewlines(wikitext), List.of());
        }

        String intro = stripTrailingNewlines(wikitext.substring(0, headings.getFirst().startOffset));
        var sections = new ArrayList<SectionSlice>(headings.size());
        var stack = new ArrayDeque<RawHeading>();

        for (int i = 0; i < headings.size(); i++) {
            RawHeading cur = headings.get(i);
            int endOffset = len;
            for (int j = i + 1; j < headings.size(); j++) {
                if (headings.get(j).depth <= cur.depth) {
                    endOffset = headings.get(j).startOffset;
                    break;
                }
            }
            while (!stack.isEmpty() && stack.peekLast().depth >= cur.depth) {
                stack.removeLast();
            }
            var path = new ArrayList<String>(stack.size() + 1);
            for (RawHeading anc : stack) path.add(anc.title);
            path.add(cur.title);
            stack.addLast(cur);

            String sliceContent = stripTrailingNewlines(wikitext.substring(cur.startOffset, endOffset));
            sections.add(new SectionSlice(
                cur.depth, cur.title, cur.rawTitle, List.copyOf(path), String.join("#", path), sliceContent));
        }

        return new ParsedArticle(intro, List.copyOf(sections));
    }

    private static byte[] markIgnoredSpans(String text) {
        int n = text.length();
        byte[] state = new byte[n];
        boolean inComment = false;
        String activeRawTag = null;
        int i = 0;
        while (i < n) {
            if (inComment) {
                if (text.startsWith("-->", i)) {
                    state[i] = state[i + 1] = state[i + 2] = 1;
                    i += 3;
                    inComment = false;
                } else {
                    state[i++] = 1;
                }
                continue;
            }
            if (activeRawTag != null) {
                int closeEnd = matchClosingTag(text, i, activeRawTag);
                if (closeEnd > i) {
                    Arrays.fill(state, i, closeEnd, (byte) 2);
                    i = closeEnd;
                    activeRawTag = null;
                } else {
                    state[i++] = 2;
                }
                continue;
            }
            if (text.startsWith("<!--", i)) {
                int end = Math.min(n, i + 4);
                Arrays.fill(state, i, end, (byte) 1);
                i = end;
                inComment = true;
                continue;
            }
            if (text.charAt(i) == '<') {
                String matchedTag = null;
                int openEnd = -1;
                boolean selfClosing = false;
                for (String tag : RAW_TAGS) {
                    int afterName = i + 1 + tag.length();
                    if (afterName < n && text.regionMatches(true, i + 1, tag, 0, tag.length())) {
                        char next = text.charAt(afterName);
                        if (next == '>' || next == '/' || Character.isWhitespace(next)) {
                            int gt = text.indexOf('>', afterName);
                            if (gt >= 0) {
                                matchedTag = tag;
                                openEnd = gt + 1;
                                int prev = gt - 1;
                                while (prev > i && Character.isWhitespace(text.charAt(prev))) prev--;
                                selfClosing = text.charAt(prev) == '/';
                                break;
                            }
                        }
                    }
                }
                if (matchedTag != null) {
                    Arrays.fill(state, i, openEnd, (byte) 2);
                    i = openEnd;
                    if (!selfClosing) activeRawTag = matchedTag;
                    continue;
                }
            }
            i++;
        }
        return state;
    }

    private static int matchClosingTag(String text, int pos, String tagName) {
        int n = text.length();
        int afterName = pos + 2 + tagName.length();
        if (afterName >= n || text.charAt(pos) != '<' || text.charAt(pos + 1) != '/') return -1;
        if (!text.regionMatches(true, pos + 2, tagName, 0, tagName.length())) return -1;
        int k = afterName;
        while (k < n && Character.isWhitespace(text.charAt(k))) k++;
        return (k < n && text.charAt(k) == '>') ? k + 1 : -1;
    }

    private static RawHeading tryParseHeadingLine(String text, byte[] state, int start, int end) {
        if (start >= end || state[start] != 0 || text.charAt(start) != '=') return null;

        int leftEq = 0;
        while (start + leftEq < end && state[start + leftEq] == 0 && text.charAt(start + leftEq) == '=') {
            leftEq++;
        }
        if (leftEq == 0) return null;

        // 剥离行尾空白与行内 HTML 注释，以识别真实的右侧等号定界符
        int rightBound = end;
        while (rightBound > start + leftEq) {
            if (state[rightBound - 1] == 1) {
                rightBound--;
            } else if (state[rightBound - 1] == 0 && (text.charAt(rightBound - 1) == ' ' || text.charAt(rightBound - 1) == '\t')) {
                rightBound--;
            } else {
                break;
            }
        }

        int rightEq = 0;
        while (rightBound - 1 - rightEq >= start + leftEq
            && state[rightBound - 1 - rightEq] == 0
            && text.charAt(rightBound - 1 - rightEq) == '=') {
            rightEq++;
        }
        if (rightEq == 0) return null;

        int level = Math.min(Math.min(leftEq, rightEq), 6);
        int innerStart = start + level;
        int innerEnd = rightBound - level;
        if (innerStart >= innerEnd) return null;

        var rawBuf = new StringBuilder(innerEnd - innerStart);
        for (int i = innerStart; i < innerEnd; i++) {
            if (state[i] != 1) rawBuf.append(text.charAt(i));
        }
        String rawTitle = rawBuf.toString().strip();
        if (rawTitle.isEmpty()) return null;

        String cleanTitle = cleanHeadingTitle(rawTitle);
        if (cleanTitle.isEmpty()) cleanTitle = rawTitle;
        return new RawHeading(level, cleanTitle, rawTitle, start);
    }

    static String cleanHeadingTitle(String raw) {
        String s = raw;
        // 移除 {{anchor|...}} 锚点模板
        s = s.replaceAll("(?i)\\{\\{\\s*anchor\\s*\\|[^}]*\\}\\}", "");
        // 展开内部链接 [[Target|Label]] -> Label 以及 [[Target]] -> Target
        s = s.replaceAll("\\[\\[([^|\\]]+)\\|([^\\]]+)\\]\\]", "$2");
        s = s.replaceAll("\\[\\[([^\\]]+)\\]\\]", "$1");
        // 移除行内 HTML 标签及 Wiki 粗斜体单引号标记
        s = s.replaceAll("</?[A-Za-z][^>]*>", "");
        s = s.replace("'''", "").replace("''", "");
        s = decodeHtmlEntities(s);
        return s.replaceAll("\\s+", " ").strip();
    }

    static String cleanSnippet(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String noTags = raw.replaceAll("<[^>]*>", "");
        return decodeHtmlEntities(noTags);
    }

    static String decodeHtmlEntities(String text) {
        if (text == null || text.indexOf('&') < 0) return text;
        int n = text.length();
        var sb = new StringBuilder(n);
        int i = 0;
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '&') {
                int semi = text.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 12) {
                    String entity = text.substring(i + 1, semi);
                    String decoded = decodeSingleEntity(entity);
                    if (decoded != null) {
                        sb.append(decoded);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            sb.append(ch);
            i++;
        }
        return sb.toString();
    }

    private static String decodeSingleEntity(String entity) {
        return switch (entity) {
            case "quot" -> "\"";
            case "amp" -> "&";
            case "lt" -> "<";
            case "gt" -> ">";
            case "apos", "#39", "#039" -> "'";
            case "nbsp" -> " ";
            default -> {
                if (entity.length() > 1 && entity.charAt(0) == '#') {
                    try {
                        int codePoint = (entity.charAt(1) == 'x' || entity.charAt(1) == 'X')
                            ? Integer.parseInt(entity.substring(2), 16)
                            : Integer.parseInt(entity.substring(1), 10);
                        if (Character.isValidCodePoint(codePoint)) {
                            yield new String(Character.toChars(codePoint));
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                yield null;
            }
        };
    }

    private static String stripTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    private static boolean valid(String value) {
        return !value.isBlank() && value.chars().noneMatch(Character::isISOControl);
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    private static JsonObject link(String lang, String title) {
        var result = new JsonObject();
        result.addProperty("title", title);
        result.addProperty("lang", lang);
        String base = "en".equals(lang) ? "https://minecraft.wiki/w/" : "https://" + lang + ".minecraft.wiki/w/";
        result.addProperty("url", base + URLEncoder.encode(title.replace(' ', '_'), StandardCharsets.UTF_8));
        return result;
    }
}
