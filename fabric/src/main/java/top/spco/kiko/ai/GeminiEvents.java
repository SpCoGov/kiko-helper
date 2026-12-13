package top.spco.kiko.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.function.Consumer;

/**
 * Gemini {@code :streamGenerateContent?alt=sse} 流式事件聚合器。
 *
 * <p>兼容 Google 官方接口与各类反代网关的增量分片，合并相邻同类型文本与推理片段并生成统一响应快照。
 */
public final class GeminiEvents {
    private final Consumer<Boolean> activity;
    private boolean searching;
    private String modelVersion;
    private JsonObject usageMetadata;
    private JsonObject promptFeedback;
    private String finishReason;
    private JsonObject groundingMetadata;
    private final JsonArray parts = new JsonArray();
    private String errorEvent;

    public GeminiEvents(Consumer<Boolean> activity) {
        this.activity = activity;
    }

    public void resetSearch() {
        if (searching) {
            searching = false;
            activity.accept(false);
        }
    }

    public String accept(JsonObject event) {
        if (event.has("error") && event.get("error").isJsonObject()) {
            errorEvent = event.toString();
            return errorEvent;
        }
        if (event.get("modelVersion") instanceof JsonPrimitive mv && mv.isString() && !mv.getAsString().isBlank()) {
            modelVersion = mv.getAsString();
        } else if (modelVersion == null && event.get("model") instanceof JsonPrimitive m && m.isString() && !m.getAsString().isBlank()) {
            modelVersion = m.getAsString();
        }
        if (event.get("usageMetadata") instanceof JsonObject usage) {
            if (usageMetadata == null) usageMetadata = new JsonObject();
            for (var entry : usage.entrySet()) {
                usageMetadata.add(entry.getKey(), entry.getValue());
            }
        }
        if (event.get("promptFeedback") instanceof JsonObject pf) {
            promptFeedback = pf;
        }
        if (event.get("candidates") instanceof JsonArray candidates && !candidates.isEmpty()
            && candidates.get(0) instanceof JsonObject candidate) {
            if (candidate.get("finishReason") instanceof JsonPrimitive fr && fr.isString() && !fr.getAsString().isBlank()) {
                finishReason = fr.getAsString();
            }
            if (candidate.get("groundingMetadata") instanceof JsonObject gm) {
                groundingMetadata = gm;
                if (!searching && gm.has("webSearchQueries")) {
                    searching = true;
                    activity.accept(true);
                }
            }
            if (candidate.get("content") instanceof JsonObject content
                && content.get("parts") instanceof JsonArray incomingParts) {
                for (JsonElement elem : incomingParts) {
                    if (elem instanceof JsonObject part) {
                        appendPart(part);
                    }
                }
            }
        }
        return snapshot();
    }

    private void appendPart(JsonObject incoming) {
        if (!incoming.has("functionCall") && incoming.has("text") && !parts.isEmpty()) {
            JsonObject last = parts.get(parts.size() - 1).getAsJsonObject();
            if (!last.has("functionCall") && last.has("text") && isThought(last) == isThought(incoming)) {
                String prevSig = signatureOf(last);
                String nextSig = signatureOf(incoming);
                if (prevSig.isEmpty() || nextSig.isEmpty() || prevSig.equals(nextSig)) {
                    String mergedText = stringOrEmpty(last, "text") + stringOrEmpty(incoming, "text");
                    last.addProperty("text", mergedText);
                    if (!nextSig.isEmpty() && prevSig.isEmpty()) {
                        copySignature(incoming, last);
                    }
                    return;
                }
            }
        }
        parts.add(incoming.deepCopy());
    }

    private static boolean isThought(JsonObject part) {
        return part.get("thought") instanceof JsonPrimitive t && t.isBoolean() && t.getAsBoolean();
    }

    private static String signatureOf(JsonObject part) {
        if (part.get("thoughtSignature") instanceof JsonPrimitive ts && ts.isString()) return ts.getAsString();
        if (part.get("thought_signature") instanceof JsonPrimitive ts && ts.isString()) return ts.getAsString();
        return "";
    }

    private static void copySignature(JsonObject src, JsonObject dst) {
        if (src.has("thoughtSignature")) dst.add("thoughtSignature", src.get("thoughtSignature"));
        else if (src.has("thought_signature")) dst.add("thought_signature", src.get("thought_signature"));
    }

    private static String stringOrEmpty(JsonObject obj, String key) {
        return obj.get(key) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "";
    }

    public String snapshot() {
        if (errorEvent != null) return errorEvent;
        var out = new JsonObject();
        if (modelVersion != null) out.addProperty("modelVersion", modelVersion);
        if (promptFeedback != null) out.add("promptFeedback", promptFeedback);
        if (usageMetadata != null) out.add("usageMetadata", usageMetadata);
        if (!parts.isEmpty() || finishReason != null || groundingMetadata != null) {
            var candidate = new JsonObject();
            var content = new JsonObject();
            content.addProperty("role", "model");
            content.add("parts", parts);
            candidate.add("content", content);
            candidate.addProperty("finishReason", finishReason != null ? finishReason : "STOP");
            if (groundingMetadata != null) candidate.add("groundingMetadata", groundingMetadata);
            var candidates = new JsonArray();
            candidates.add(candidate);
            out.add("candidates", candidates);
        }
        return out.toString();
    }
}
