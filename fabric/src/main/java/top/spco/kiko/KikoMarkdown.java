package top.spco.kiko;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.StringUtil;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 将模型输出的 Markdown 文本解析为 Minecraft 聊天栏 {@link Component} 组件树。
 *
 * <p>支持围栏代码块、标题、引用块、分割线、多级无序/有序列表、GFM 表格行级扁平化降级，
 * 以及行内代码、Markdown 链接、裸 URL 自动识别、搜索引用角标剥离与粗斜体/删除线样式嵌套。
 */
public final class KikoMarkdown {
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern BULLET = Pattern.compile("^(\\s*)[-*+]\\s+(.*)$");
    private static final Pattern ORDERED = Pattern.compile("^(\\s*)(\\d{1,4})\\.\\s+(.*)$");
    private static final Pattern HR = Pattern.compile("^\\s*(?:---+|_{3,}|\\*{3,})\\s*$");
    private static final Pattern TABLE_SEP = Pattern.compile("^\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*(?::?-{2,}:?\\s*\\|?)?$");

    private KikoMarkdown() {}

    /**
     * 按行解析 Markdown 文本并生成对应的富文本组件列表，自动折叠连续空行并裁剪末尾空行。
     */
    public static List<MutableComponent> formatMarkdownLines(String markdown) {
        var out = new ArrayList<MutableComponent>();
        if (markdown == null || markdown.isBlank()) return out;

        String[] rawLines = markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        boolean inCode = false;
        boolean prevBlank = true;
        for (int idx = 0; idx < rawLines.length; idx++) {
            String rawLine = rawLines[idx];
            String clean = StringUtil.filterText(StringUtil.stripColor(rawLine));
            String trimmed = clean.strip();
            if (trimmed.startsWith("```")) {
                inCode = !inCode;
                prevBlank = false;
                continue;
            }
            if (inCode) {
                out.add(KikoMessages.styled("  │ ", KikoMessages.DIM)
                    .append(KikoMessages.styled(clean, KikoMessages.CODE)));
                prevBlank = false;
                continue;
            }
            if (trimmed.isEmpty()) {
                if (!prevBlank) {
                    out.add(Component.empty());
                    prevBlank = true;
                }
                continue;
            }
            // 将 GFM 表格扁平化为逐条键值列表，避免非等宽聊天栏中竖线错位。
            if (trimmed.contains("|") && idx + 1 < rawLines.length) {
                String nextTrimmed = StringUtil.filterText(StringUtil.stripColor(rawLines[idx + 1])).strip();
                if (TABLE_SEP.matcher(nextTrimmed).matches()) {
                    var headers = splitTableCells(trimmed);
                    if (!headers.isEmpty()) {
                        prevBlank = false;
                        idx += 2;
                        while (idx < rawLines.length) {
                            String rowTrimmed = StringUtil.filterText(StringUtil.stripColor(rawLines[idx])).strip();
                            if (rowTrimmed.isEmpty() || rowTrimmed.startsWith("```") || !rowTrimmed.contains("|")) {
                                idx--;
                                break;
                            }
                            if (TABLE_SEP.matcher(rowTrimmed).matches()) {
                                idx++;
                                continue;
                            }
                            var cells = splitTableCells(rowTrimmed);
                            if (!cells.isEmpty()) {
                                out.add(formatTableRow(headers, cells));
                            }
                            idx++;
                        }
                        continue;
                    }
                }
            }
            prevBlank = false;
            if (HR.matcher(trimmed).matches()) {
                out.add(KikoMessages.styled("  ────────────", KikoMessages.DIM));
                continue;
            }
            Matcher heading = HEADING.matcher(trimmed);
            if (heading.matches()) {
                int level = heading.group(1).length();
                int headColor = level <= 2 ? KikoMessages.GOLD : KikoMessages.SKY;
                String marker = level <= 2 ? "▍ " : "▸ ";
                var line = KikoMessages.styled(marker, headColor);
                appendInline(line, heading.group(2), KikoMessages.style(headColor).withBold(true));
                out.add(line);
                continue;
            }
            if (trimmed.startsWith(">")) {
                String quote = trimmed.length() > 1 && trimmed.charAt(1) == ' '
                    ? trimmed.substring(2) : trimmed.substring(1);
                var line = KikoMessages.styled("  ▎ ", KikoMessages.GOLD);
                appendInline(line, quote, KikoMessages.style(KikoMessages.MUTED).withItalic(true));
                out.add(line);
                continue;
            }
            Matcher bullet = BULLET.matcher(clean);
            if (bullet.matches()) {
                String indent = "  ".repeat(Math.min(3, bullet.group(1).length() / 2));
                var line = KikoMessages.styled(indent + "  • ", KikoMessages.GOLD);
                appendInline(line, bullet.group(2), KikoMessages.style(KikoMessages.TEXT));
                out.add(line);
                continue;
            }
            Matcher ordered = ORDERED.matcher(clean);
            if (ordered.matches()) {
                String indent = "  ".repeat(Math.min(3, ordered.group(1).length() / 2));
                var line = KikoMessages.styled(indent + "  " + ordered.group(2) + ". ", KikoMessages.GOLD);
                appendInline(line, ordered.group(3), KikoMessages.style(KikoMessages.TEXT));
                out.add(line);
                continue;
            }
            var line = Component.empty();
            appendInline(line, clean, KikoMessages.style(KikoMessages.TEXT));
            out.add(line);
        }
        while (!out.isEmpty() && out.getLast().getString().isEmpty()) {
            out.removeLast();
        }
        return out;
    }

    /**
     * 将 Markdown 文本格式化为以换行符拼接的单棵组件树。
     */
    public static MutableComponent formatMarkdown(String markdown) {
        return KikoMessages.joinLines(formatMarkdownLines(markdown));
    }

    /**
     * 格式化原版公屏聊天回复；当首行为列表、标题或代码块等结构化块时，前置换行与玩家名分隔。
     */
    public static MutableComponent publicReply(String answer) {
        var lines = new ArrayList<Component>();
        var bodyLines = formatMarkdownLines(answer);
        if (bodyLines.isEmpty()) {
            String fallback = StringUtil.filterText(StringUtil.stripColor(answer == null ? "" : answer)).strip();
            if (!fallback.isEmpty()) lines.add(KikoMessages.styled(fallback, KikoMessages.TEXT));
        } else {
            lines.addAll(bodyLines);
        }
        if (lines.isEmpty()) return Component.empty();
        if (lines.size() == 1) return KikoMessages.joinLines(lines);
        String firstPlain = lines.getFirst().getString();
        boolean firstIsStructuredBlock = firstPlain.startsWith("  ")
            || firstPlain.startsWith("▍ ")
            || firstPlain.startsWith("▸ ");
        var joined = KikoMessages.joinLines(lines);
        return firstIsStructuredBlock ? Component.literal("\n").append(joined) : joined;
    }

    /**
     * 格式化面向 QQ / Discord 外部桥接通道的回复组件。
     */
    public static MutableComponent externalReply(String answer) {
        var lines = new ArrayList<Component>();
        var bodyLines = formatMarkdownLines(answer);
        if (bodyLines.isEmpty()) {
            String fallback = StringUtil.filterText(StringUtil.stripColor(answer == null ? "" : answer)).strip();
            if (!fallback.isEmpty()) lines.add(KikoMessages.styled(fallback, KikoMessages.TEXT));
        } else {
            lines.addAll(bodyLines);
        }
        return lines.isEmpty() ? Component.empty() : KikoMessages.joinLines(lines);
    }

    /**
     * 拆分 GFM 表格单行单元格，支持反斜杠转义竖线（{@code \|}）并跳过行内反引号内的竖线。
     */
    private static List<String> splitTableCells(String row) {
        String s = row.strip();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length() - 1);
        var cells = new ArrayList<String>();
        var current = new StringBuilder();
        boolean inBacktick = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '|') {
                current.append('|');
                i++;
                continue;
            }
            if (c == '`') {
                inBacktick = !inBacktick;
                current.append(c);
                continue;
            }
            if (c == '|' && !inBacktick) {
                cells.add(current.toString().strip());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        cells.add(current.toString().strip());
        return cells;
    }

    private static MutableComponent formatTableRow(List<String> headers, List<String> cells) {
        var line = KikoMessages.styled("  • ", KikoMessages.GOLD);
        if (cells.size() == 1) {
            appendInline(line, cells.getFirst(), KikoMessages.style(KikoMessages.TEXT));
            return line;
        }
        if (cells.size() == 2) {
            appendInline(line, cells.get(0), KikoMessages.style(KikoMessages.BRIGHT));
            if (!cells.get(1).isEmpty()) {
                line.append(KikoMessages.styled("：", KikoMessages.MUTED));
                appendInline(line, cells.get(1), KikoMessages.style(KikoMessages.TEXT));
            }
            return line;
        }
        appendInline(line, cells.get(0), KikoMessages.style(KikoMessages.BRIGHT));
        boolean firstDetail = true;
        for (int c = 1; c < cells.size(); c++) {
            String val = cells.get(c);
            if (val.isEmpty()) continue;
            line.append(KikoMessages.styled(firstDetail ? " — " : " · ", KikoMessages.DIM));
            firstDetail = false;
            String hdr = c < headers.size() ? headers.get(c) : "";
            if (!hdr.isEmpty()) {
                appendInline(line, hdr, KikoMessages.style(KikoMessages.MUTED));
                line.append(KikoMessages.styled("：", KikoMessages.MUTED));
            }
            appendInline(line, val, KikoMessages.style(KikoMessages.TEXT));
        }
        return line;
    }

    /**
     * 扫描行内 Markdown 语法并将渲染后的片段追加到目标组件。
     */
    private static void appendInline(MutableComponent out, String text, Style base) {
        int len = text.length();
        StringBuilder plain = new StringBuilder();
        int i = 0;
        while (i < len) {
            char ch = text.charAt(i);

            if (ch == '`') {
                int close = text.indexOf('`', i + 1);
                if (close > i + 1) {
                    flushPlain(out, plain, base);
                    Style codeStyle = base.withColor(TextColor.fromRgb(KikoMessages.CODE)).withBold(false).withItalic(false);
                    out.append(Component.literal(text.substring(i + 1, close)).setStyle(codeStyle));
                    i = close + 1;
                    continue;
                }
            }

            // 隐藏联网搜索结果附带的角标形式引用标记（如〔1〕）。
            if (ch == '〔') {
                int close = findCitationEnd(text, i);
                if (close > i) {
                    i = close;
                    continue;
                }
            }

            if (ch == '[') {
                int closeBracket = text.indexOf(']', i + 1);
                if (closeBracket > i + 1 && closeBracket + 1 < len && text.charAt(closeBracket + 1) == '(') {
                    int closeParen = findClosingParen(text, closeBracket + 2);
                    if (closeParen > closeBracket + 2) {
                        URI uri = parseHttpUri(text.substring(closeBracket + 2, closeParen).strip());
                        if (uri != null) {
                            flushPlain(out, plain, base);
                            String label = text.substring(i + 1, closeBracket);
                            out.append(KikoMessages.urlLink(label, uri, KikoMessages.SKY, label + "\n" + uri));
                            i = closeParen + 1;
                            continue;
                        }
                    }
                }
            }

            if (text.regionMatches(true, i, "https://", 0, 8) || text.regionMatches(true, i, "http://", 0, 7)) {
                int end = findBareUrlEnd(text, i);
                URI uri = parseHttpUri(text.substring(i, end));
                if (uri != null) {
                    flushPlain(out, plain, base);
                    String urlText = text.substring(i, end);
                    out.append(KikoMessages.urlLink(urlText, uri, KikoMessages.SKY, "点击打开链接\n" + urlText));
                    i = end;
                    continue;
                }
            }

            if (text.startsWith("***", i)) {
                int close = text.indexOf("***", i + 3);
                if (close > i + 3) {
                    flushPlain(out, plain, base);
                    appendInline(out, text.substring(i + 3, close),
                        emphasizeColor(base).withBold(true).withItalic(true));
                    i = close + 3;
                    continue;
                }
            }

            if (text.startsWith("**", i)) {
                int close = text.indexOf("**", i + 2);
                if (close > i + 2) {
                    flushPlain(out, plain, base);
                    appendInline(out, text.substring(i + 2, close),
                        emphasizeColor(base).withBold(true));
                    i = close + 2;
                    continue;
                }
            }

            if (text.startsWith("~~", i)) {
                int close = text.indexOf("~~", i + 2);
                if (close > i + 2) {
                    flushPlain(out, plain, base);
                    appendInline(out, text.substring(i + 2, close),
                        base.withStrikethrough(true).withColor(TextColor.fromRgb(KikoMessages.MUTED)));
                    i = close + 2;
                    continue;
                }
            }

            if (ch == '*' && i + 1 < len && !Character.isWhitespace(text.charAt(i + 1)) && text.charAt(i + 1) != '*') {
                int close = findItalicClose(text, i + 1);
                if (close > i + 1) {
                    flushPlain(out, plain, base);
                    appendInline(out, text.substring(i + 1, close), base.withItalic(true));
                    i = close + 1;
                    continue;
                }
            }

            plain.append(ch);
            i++;
        }
        flushPlain(out, plain, base);
    }

    private static Style emphasizeColor(Style base) {
        if (base.getColor() != null && base.getColor().getValue() == KikoMessages.TEXT) {
            return base.withColor(TextColor.fromRgb(KikoMessages.BRIGHT));
        }
        return base;
    }

    private static void flushPlain(MutableComponent out, StringBuilder plain, Style style) {
        if (plain.isEmpty()) return;
        out.append(Component.literal(plain.toString()).setStyle(style));
        plain.setLength(0);
    }

    private static int findCitationEnd(String text, int start) {
        int limit = Math.min(text.length(), start + 12);
        int j = start + 1;
        while (j < limit && Character.isDigit(text.charAt(j))) j++;
        if (j > start + 1 && j < limit && text.charAt(j) == '〕') return j + 1;
        return -1;
    }

    /**
     * 在 Markdown 链接 {@code [label](url)} 中寻找与外层配对的右括号，支持 Wiki 词条 URL 内含成对括号。
     */
    private static int findClosingParen(String text, int start) {
        int depth = 1;
        for (int j = start; j < text.length(); j++) {
            char c = text.charAt(j);
            if (Character.isWhitespace(c)) return -1;
            if (c == '(') depth++;
            else if (c == ')') {
                if (--depth == 0) return j;
            }
        }
        return -1;
    }

    /**
     * 识别裸 URL 的结束下标，兼容括号配对并剥离句末中英文标点。
     */
    private static int findBareUrlEnd(String text, int start) {
        int end = start;
        int openParens = 0;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (Character.isWhitespace(c) || c == '<' || c == '>' || c == '"' || c == '\'' || c == '`' || c == '〔') {
                break;
            }
            if (c == '(') openParens++;
            else if (c == ')') {
                if (openParens == 0) break;
                openParens--;
            }
            end++;
        }
        while (end > start) {
            char tail = text.charAt(end - 1);
            if (".,;:!?]}，。；：！？】》".indexOf(tail) >= 0) end--;
            else break;
        }
        return end;
    }

    private static int findItalicClose(String text, int start) {
        for (int j = start; j < text.length(); j++) {
            if (text.charAt(j) == '*') {
                if (j + 1 < text.length() && text.charAt(j + 1) == '*') {
                    j++;
                    continue;
                }
                if (!Character.isWhitespace(text.charAt(j - 1))) return j;
            }
        }
        return -1;
    }

    private static URI parseHttpUri(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 4096) return null;
        try {
            URI uri = URI.create(raw);
            String scheme = uri.getScheme();
            if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getRawUserInfo() != null) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
