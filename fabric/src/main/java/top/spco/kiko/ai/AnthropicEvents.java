package top.spco.kiko.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.HashSet;
import java.util.function.Consumer;

/**
 * Anthropic Messages SSE 事件流增量聚合器。
 *
 * <p>逐块拼接文本、签名推理块、引用与流式工具参数 JSON（截断时标记 {@code invalid_input_json}），
 * 并在收到 {@code message_stop} 时输出完整的消息 JSON。
 */
public final class AnthropicEvents {
    private final Consumer<Boolean> activity;
    private final HashSet<String> searches = new HashSet<>();
    private JsonObject message;
    private JsonObject block;
    private final StringBuilder fragment = new StringBuilder();
    private String field;
    private String result;

    public AnthropicEvents(Consumer<Boolean> activity) { this.activity = activity; }

    public void resetSearch() {
        if (!searches.isEmpty()) {
            searches.clear();
            activity.accept(false);
        }
    }

    public String accept(JsonObject event) {
        switch (event.get("type").getAsString()) {
            case "message_start" -> message = event.getAsJsonObject("message");
            case "content_block_start" -> {
                block = event.getAsJsonObject("content_block");
                message.getAsJsonArray("content").add(block);
                String type = block.get("type").getAsString();
                if (type.equals("server_tool_use") && block.get("name").getAsString().equals("web_search")) {
                    if (searches.add(block.get("id").getAsString()) && searches.size() == 1) activity.accept(true);
                } else if (type.equals("web_search_tool_result") && searches.remove(block.get("tool_use_id").getAsString()) && searches.isEmpty()) {
                    activity.accept(false);
                }
            }
            case "content_block_delta" -> {
                var delta = event.getAsJsonObject("delta");
                switch (delta.get("type").getAsString()) {
                    case "text_delta" -> append("text", delta.get("text").getAsString());
                    case "thinking_delta" -> append("thinking", delta.get("thinking").getAsString());
                    case "signature_delta" -> append("signature", delta.get("signature").getAsString());
                    case "input_json_delta" -> append("input", delta.get("partial_json").getAsString());
                    case "citations_delta" -> {
                        if (!(block.get("citations") instanceof JsonArray)) block.add("citations", new JsonArray());
                        block.getAsJsonArray("citations").add(delta.get("citation"));
                    }
                }
            }
            case "content_block_stop" -> flush();
            case "message_delta" -> {
                if (event.get("delta") instanceof JsonObject delta && delta.has("stop_reason")) {
                    message.add("stop_reason", delta.get("stop_reason"));
                }
                if (event.get("usage") instanceof JsonObject deltaUsage) {
                    var usage = message.get("usage") instanceof JsonObject existing ? existing : new JsonObject();
                    for (var entry : deltaUsage.entrySet()) usage.add(entry.getKey(), entry.getValue());
                    message.add("usage", usage);
                }
            }
            case "message_stop" -> {
                flush();
                result = message.toString();
            }
            case "error" -> result = event.toString();
        }
        return result;
    }

    private void append(String name, String data) {
        if (!name.equals(field)) {
            flush();
            field = name;
            if (!name.equals("input") && block.has(name)) fragment.append(block.get(name).getAsString());
        }
        fragment.append(data);
    }

    private void flush() {
        if (field == null) return;
        if (field.equals("input")) {
            if (!fragment.isEmpty()) {
                try {
                    var parsed = JsonParser.parseString(fragment.toString());
                    if (parsed.isJsonObject()) block.add("input", parsed.getAsJsonObject());
                    else {
                        block.add("input", new JsonObject());
                        block.addProperty("invalid_input_json", true);
                    }
                } catch (RuntimeException truncated) {
                    block.add("input", new JsonObject());
                    block.addProperty("invalid_input_json", true);
                }
            }
        } else block.addProperty(field, fragment.toString());
        field = null;
        fragment.setLength(0);
    }
}
