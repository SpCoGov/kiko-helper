package top.spco.kiko.tool;

import top.spco.kiko.ai.OpenAi;
import top.spco.kiko.config.KikoAiConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * 多语言 Minecraft Wiki 检索、Wikitext 章节解析、重定向追踪与代理转发测试。
 */
public final class McwWikiChecks {
    private McwWikiChecks() {}

    public static void check(Path dir, Path memory) throws Exception {
        checkWikitextParserUnit();

        Path config = dir.resolve("wiki-check.toml");
        var seenUserAgent = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> handleMockWiki(exchange, seenUserAgent));
        server.start();

        int port = server.getAddress().getPort();
        var wiki = new McwWiki(lang -> URI.create("http://127.0.0.1:" + port + "/" + lang + "/"));

        try (var tools = new KikoTools(memory, null, null, false)) {
            Files.writeString(config, "");
            var defaults = KikoAiConfig.load(config);
            assert defaults.mcwWiki() && defaults.webSearch();
            Files.writeString(config, "mcw_wiki = false");
            assert !KikoAiConfig.load(config).mcwWiki();
            Files.writeString(config, "mcw_wiki = true\nweb_search = false");
            var ai = KikoAiConfig.load(config);
            assert ai.mcwWiki() && !ai.webSearch();
            assert tools.definitions(null).stream().noneMatch(d -> d.get("name").getAsString().startsWith("mcw_"));
            tools.enableWiki(wiki);
            for (String name : List.of("mcw_wiki_search", "mcw_wiki_read")) {
                assert tools.definitions(null).stream().anyMatch(d -> d.get("name").getAsString().equals(name));
            }

            // 1. 搜索摘要中的 HTML 标签剥离与实体反转义
            var hits = call(tools, "search", "query", "--help").getAsJsonArray("results");
            assert hits.size() == 1 && hits.get(0).getAsJsonObject().get("snippet").getAsString().equals("match & \"hopper\" 'ok'");
            assert seenUserAgent.get() != null && seenUserAgent.get().startsWith("KikoHelper/");

            var quotedHits = call(tools, "search", "query", "\"漏斗\" \"传输\"").getAsJsonArray("results");
            assert quotedHits.size() == 1 && quotedHits.get(0).getAsJsonObject().get("title").getAsString().equals("漏斗");

            // 2. 读取导言与层级章节目录（GZIP 压缩响应，忽略注释及 nowiki 内的伪标题）
            var intro = call(tools, "read", "title", "漏斗");
            assert intro.get("content").getAsString().equals("intro");
            JsonArray sections = intro.getAsJsonArray("sections");
            assert sections.size() == 2 : sections.toString();
            assert sections.get(0).getAsString().equals("用途");
            assert sections.get(1).getAsString().equals("用途#传输");
            assert !intro.get("sections_truncated").getAsBoolean();
            assert intro.get("url").getAsString().equals("https://zh.minecraft.wiki/w/%E6%BC%8F%E6%96%97");
            assert !intro.has("citation");

            // 3. 读取嵌套子章节、后缀回退匹配与 5000 字符截断
            var section = call(tools, "read", "title", "漏斗#用途#传输");
            assert section.get("truncated").getAsBoolean() && section.get("content").getAsString().length() == 5000;
            assert "用途#传输".equals(section.get("section").getAsString());
            assert !section.has("citation");

            var suffixMatch = call(tools, "read", "title", "漏斗#传输");
            assert suffixMatch.get("truncated").getAsBoolean() && "传输".equals(suffixMatch.get("section").getAsString());

            // 4. 词条重定向及带章节锚点的重定向解析
            var redirected = call(tools, "read", "title", "漏斗别名");
            assert "漏斗".equals(redirected.get("title").getAsString());
            assert "intro".equals(redirected.get("content").getAsString());

            var fragRedirect = call(tools, "read", "title", "漏斗传输重定向");
            assert "漏斗".equals(fragRedirect.get("title").getAsString());
            assert "用途#传输".equals(fragRedirect.get("section").getAsString());

            // 5. 多语言分站支持（英文 en 与文言 lzh）
            var enSearch = call(tools, "search", "en", "query", "Hopper");
            assert "en".equals(enSearch.get("lang").getAsString());
            assert enSearch.getAsJsonArray("results").get(0).getAsJsonObject().get("url").getAsString().equals("https://minecraft.wiki/w/Hopper");

            var enIntro = call(tools, "read", "en", "title", "Hopper");
            assert "en".equals(enIntro.get("lang").getAsString());
            assert "hopper intro".equals(enIntro.get("content").getAsString());
            assert enIntro.get("url").getAsString().equals("https://minecraft.wiki/w/Hopper");
            assert !enIntro.has("citation");

            var lzhIntro = call(tools, "read", "lzh", "title", "漏斗");
            assert "lzh".equals(lzhIntro.get("lang").getAsString());
            assert "漏斗文言导言".equals(lzhIntro.get("content").getAsString());
            assert lzhIntro.get("url").getAsString().equals("https://lzh.minecraft.wiki/w/%E6%BC%8F%E6%96%97");

            // 6. 异常容错：非法语言、缺失词条、缺失章节、损坏 JSON、HTTP 500、超大响应体及非法标题符
            assert call(tools, "read", "invalid", "title", "Hopper").has("error");
            assert OpenAi.JSON.toJsonTree(wiki.search("Hopper", "invalid")).getAsJsonObject().has("error");
            assert call(tools, "read", "title", "不存在的词条").get("error").getAsString().contains("未找到 Wiki 词条");
            assert call(tools, "read", "title", "漏斗#不存在").get("error").getAsString().contains("目录");
            assert call(tools, "search", "query", "bad-json").has("error");
            assert call(tools, "search", "query", "http-500").has("error");
            assert call(tools, "read", "title", "#").has("error");
            assert call(tools, "read", "title", "A|B").has("error");

            var tinyLimitWiki = new McwWiki(lang -> URI.create("http://127.0.0.1:" + port + "/" + lang + "/"), "", 1024);
            try {
                tinyLimitWiki.read("漏斗", "zh");
                throw new AssertionError("expected oversized response failure");
            } catch (McwWiki.Failure expected) {
                assert expected.getMessage().contains("过大");
            }

            // 7. HTTP 代理转发路由验证
            var seenProxyTarget = new AtomicReference<String>();
            var proxyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            proxyServer.createContext("/", exchange -> {
                try (exchange) {
                    seenProxyTarget.set(exchange.getRequestURI().toString());
                    byte[] body = "{\"query\":{\"search\":[{\"title\":\"Proxied\",\"snippet\":\"via proxy\"}]}}"
                        .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            proxyServer.start();
            try {
                int proxyPort = proxyServer.getAddress().getPort();
                var proxiedWiki = new McwWiki(lang -> URI.create("http://wiki.example/" + lang + "/"))
                    .withProxy("http://127.0.0.1:" + proxyPort);
                var proxiedRes = OpenAi.JSON.toJsonTree(proxiedWiki.search("stone", "en")).getAsJsonObject();
                assert "Proxied".equals(proxiedRes.getAsJsonArray("results").get(0).getAsJsonObject().get("title").getAsString());
                assert seenProxyTarget.get() != null && seenProxyTarget.get().contains("wiki.example/en/api.php");
            } finally {
                proxyServer.stop(0);
            }
        } finally {
            server.stop(0);
            Files.deleteIfExists(config);
        }
    }

    private static void checkWikitextParserUnit() {
        String sample = """
            Lead line 1
            <!--
            == Commented Heading ==
            -->
            <nowiki>
            == Nowiki Heading ==
            </nowiki>
            <syntaxhighlight lang="mcfunction">
            == Code Heading ==
            </syntaxhighlight>

            == {{anchor|obtaining}}'''[[获取]]'''<!-- inline note --> ==
            Obtaining text
            === 合成 ===
            Crafting recipe
              == Indented Preformatted Line ==
            """;
        var parsed = McwWiki.parseWikitext(sample);
        assert parsed.intro().startsWith("Lead line 1");
        assert parsed.sections().size() == 2 : parsed.sections().toString();
        assert parsed.sections().get(0).joinedPath().equals("获取");
        assert parsed.sections().get(1).joinedPath().equals("获取#合成");
        assert parsed.findSection(List.of("获取", "合成")).content().contains("Indented Preformatted Line");
    }

    private static void handleMockWiki(HttpExchange exchange, AtomicReference<String> seenUserAgent) throws IOException {
        try (exchange) {
            seenUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            URI uri = exchange.getRequestURI();
            String path = uri.getPath(); // 例如 /zh/api.php
            String[] segments = path.split("/");
            String lang = segments.length >= 2 ? segments[1] : "zh";
            Map<String, String> params = parseQuery(uri.getRawQuery());

            if ("search".equals(params.get("list"))) {
                String q = params.getOrDefault("srsearch", "");
                if ("bad-json".equals(q)) {
                    sendJson(exchange, 200, "{", false);
                    return;
                }
                if ("http-500".equals(q)) {
                    sendJson(exchange, 500, "{\"error\":\"internal\"}", false);
                    return;
                }
                if ("zh".equals(lang) && "--help".equals(q)) {
                    sendJson(exchange, 200,
                        "{\"query\":{\"search\":[{\"title\":\"漏斗\",\"snippet\":\"<span class=\\\"searchmatch\\\">match</span> &amp; &quot;hopper&quot; &#039;ok&#039;\"}]}}",
                        false);
                    return;
                }
                if ("zh".equals(lang) && "\"漏斗\" \"传输\"".equals(q)) {
                    sendJson(exchange, 200,
                        "{\"query\":{\"search\":[{\"title\":\"漏斗\",\"snippet\":\"quoted\"}]}}",
                        false);
                    return;
                }
                if ("en".equals(lang) && "Hopper".equals(q)) {
                    sendJson(exchange, 200,
                        "{\"query\":{\"search\":[{\"title\":\"Hopper\",\"snippet\":\"item transfer\"}]}}",
                        false);
                    return;
                }
                sendJson(exchange, 200, "{\"query\":{\"search\":[]}}", false);
                return;
            }

            if ("revisions".equals(params.get("prop"))) {
                String title = params.getOrDefault("titles", "");
                String hopperZhWikitext = "intro\n\n== {{anchor|use}}用途<!-- note --> ==\n<!--\n== 假章节 ==\n-->\n=== 传输 ===\n"
                    + "a".repeat(5010);

                if ("zh".equals(lang) && ("漏斗".equals(title) || "漏斗别名".equals(title) || "漏斗传输重定向".equals(title))) {
                    var page = new JsonObject();
                    page.addProperty("pageid", 9529);
                    page.addProperty("ns", 0);
                    page.addProperty("title", "漏斗");
                    var main = new JsonObject();
                    main.addProperty("content", hopperZhWikitext);
                    var slots = new JsonObject();
                    slots.add("main", main);
                    var rev = new JsonObject();
                    rev.add("slots", slots);
                    var revs = new JsonArray();
                    revs.add(rev);
                    page.add("revisions", revs);

                    var query = new JsonObject();
                    if (!"漏斗".equals(title)) {
                        var redir = new JsonObject();
                        redir.addProperty("from", title);
                        redir.addProperty("to", "漏斗");
                        if ("漏斗传输重定向".equals(title)) {
                            redir.addProperty("tofragment", "用途#传输");
                        }
                        var redirs = new JsonArray();
                        redirs.add(redir);
                        query.add("redirects", redirs);
                    }
                    var pages = new JsonArray();
                    pages.add(page);
                    query.add("pages", pages);
                    var root = new JsonObject();
                    root.add("query", query);
                    sendJson(exchange, 200, OpenAi.JSON.toJson(root), true);
                    return;
                }
                if ("en".equals(lang) && "Hopper".equals(title)) {
                    sendRevisionPage(exchange, "Hopper", "hopper intro\n\n== Usage ==\nUsage body");
                    return;
                }
                if ("lzh".equals(lang) && "漏斗".equals(title)) {
                    sendRevisionPage(exchange, "漏斗", "漏斗文言导言\n\n== 用 ==\n文言正文");
                    return;
                }
                sendJson(exchange, 200,
                    "{\"query\":{\"pages\":[{\"ns\":0,\"title\":\"missing\",\"missing\":true}]}}",
                    false);
                return;
            }

            sendJson(exchange, 400, "{\"error\":{\"info\":\"unknown action\"}}", false);
        }
    }

    private static void sendRevisionPage(HttpExchange exchange, String title, String wikitext) throws IOException {
        var main = new JsonObject();
        main.addProperty("content", wikitext);
        var slots = new JsonObject();
        slots.add("main", main);
        var rev = new JsonObject();
        rev.add("slots", slots);
        var revs = new JsonArray();
        revs.add(rev);
        var page = new JsonObject();
        page.addProperty("pageid", 1);
        page.addProperty("ns", 0);
        page.addProperty("title", title);
        page.add("revisions", revs);
        var pages = new JsonArray();
        pages.add(page);
        var query = new JsonObject();
        query.add("pages", pages);
        var root = new JsonObject();
        root.add("query", query);
        sendJson(exchange, 200, OpenAi.JSON.toJson(root), false);
    }

    private static void sendJson(HttpExchange exchange, int status, String json, boolean gzip) throws IOException {
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        byte[] payload = raw;
        if (gzip) {
            var baos = new ByteArrayOutputStream();
            try (var gz = new GZIPOutputStream(baos)) {
                gz.write(raw);
            }
            payload = baos.toByteArray();
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
        }
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, payload.length);
        exchange.getResponseBody().write(payload);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        var out = new LinkedHashMap<String, String>();
        if (rawQuery == null || rawQuery.isEmpty()) return out;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                out.put(
                    URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
                );
            } else {
                out.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            }
        }
        return out;
    }

    private static JsonObject call(KikoTools tools, String action, String key, String value) throws InterruptedException {
        return call(tools, action, "zh", key, value);
    }

    private static JsonObject call(KikoTools tools, String action, String lang, String key, String value) throws InterruptedException {
        Object reply = tools.call("mcw_wiki_" + action, OpenAi.JSON.toJson(Map.of(key, value, "lang", lang)));
        return OpenAi.JSON.toJsonTree(reply).getAsJsonObject();
    }
}
