package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Flow;

/** One GenerateContent SSE exchange. Keep signed Parts separate from the public stream. */
final class WzGeminiStream implements Flow.Subscriber<List<ByteBuffer>> {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final WzCompletionStream.Preview preview;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder event = new StringBuilder();
    private final StringBuilder errorBody = new StringBuilder();
    private final StringBuilder answer = new StringBuilder();
    private final JsonArray parts = new JsonArray();
    private final JsonArray calls = new JsonArray();
    private final Set<String> ids = new HashSet<>();
    private final Set<String> allowed;
    private final boolean title;
    private JsonObject usage;
    private String finish = "";
    private Flow.Subscription subscription;
    private int bytes;
    private boolean failed, closed;

    WzGeminiStream(WzCompletionStream.Preview preview, Set<String> allowed, boolean title) {
        this.preview = preview;
        this.allowed = allowed;
        this.title = title;
    }

    @Override
    public synchronized void onSubscribe(Flow.Subscription s) {
        if (closed) {
            s.cancel();
            return;
        }
        subscription = s;
        s.request(Long.MAX_VALUE);
    }

    @Override
    public synchronized void onNext(List<ByteBuffer> buffers) {
        if (closed) return;
        for (ByteBuffer buffer : buffers) {
            if (buffer.remaining() > MAX_BYTES - bytes) {
                failed = closed = true;
                if (subscription != null) subscription.cancel();
                return;
            }
            bytes += buffer.remaining();
            while (buffer.hasRemaining()) {
                byte b = buffer.get();
                if (b == '\n') endLine();
                else line.write(b);
            }
        }
    }

    private void endLine() {
        String value = line.toString(StandardCharsets.UTF_8).stripTrailing();
        line.reset();
        if (!errorBody.isEmpty() || value.stripLeading().startsWith("{")) {
            errorBody.append(value).append('\n');
        } else if (value.isEmpty()) dispatch();
        else if (value.startsWith("data:")) {
            if (!event.isEmpty()) event.append('\n');
            event.append(value.substring(5).stripLeading());
        }
    }

    private void dispatch() {
        if (event.isEmpty()) return;
        String data = event.toString();
        event.setLength(0);
        if ("[DONE]".equals(data)) return;
        try {
            JsonObject chunk = JsonParser.parseString(data).getAsJsonObject();
            captureUsage(chunk);
            if (chunk.has("error")) failed = true;
            if (object(chunk, "promptFeedback").has("blockReason")) finish = "SAFETY";
            if (!(chunk.get("candidates") instanceof JsonArray candidates) || candidates.isEmpty())
                return;
            JsonObject candidate = candidates.get(0).getAsJsonObject();
            if (number(candidate, "index") != 0) {
                failed = true;
                return;
            }
            String reason = string(candidate, "finishReason");
            if (!reason.isEmpty() && finish.isEmpty()) finish = reason;
            if (object(candidate, "content").get("parts") instanceof JsonArray items)
                for (var element : items) part(element.getAsJsonObject());
        } catch (RuntimeException malformed) {
            failed = true;
        }
    }

    private void part(JsonObject part) {
        parts.add(part);
        if (part.has("functionCall")) {
            var fc = part.getAsJsonObject("functionCall");
            String name = string(fc, "name");
            String id = string(fc, "id");
            if (id.isEmpty()) id = "wz-" + UUID.randomUUID();
            if (!allowed.contains(name)
                    || !ids.add(id)
                    || calls.size() >= 64
                    || (fc.has("args") && !fc.get("args").isJsonObject())) {
                failed = true;
                return;
            }
            var function = new JsonObject();
            function.addProperty("name", name);
            function.addProperty("arguments", object(fc, "args").toString());
            var call = new JsonObject();
            call.addProperty("id", id);
            call.addProperty("type", "function");
            call.add("function", function);
            calls.add(call);
            if (preview != null && calls.size() == 1) preview.reset();
        } else if (!flag(part, "thought")) {
            String text = string(part, "text");
            answer.append(text);
            if (preview != null && calls.isEmpty() && !text.isEmpty()) preview.append(text);
        }
    }

    private void captureUsage(JsonObject chunk) {
        if (chunk.get("usageMetadata") instanceof JsonObject counts) usage = counts;
        else if (object(chunk, "error").get("usageMetadata") instanceof JsonObject counts)
            usage = counts;
    }

    private void finishInput() {
        if (closed) return;
        if (line.size() > 0) endLine();
        dispatch();
        // Non-2xx responses can be ordinary JSON. Keep counts only, never expose the body.
        if (!errorBody.isEmpty()) {
            failed = true;
            try {
                captureUsage(JsonParser.parseString(errorBody.toString()).getAsJsonObject());
            } catch (RuntimeException ignored) {
                // With no valid receipt the reservation stays in force.
            }
            errorBody.setLength(0);
        }
        closed = true;
    }

    @Override
    public synchronized void onComplete() {
        finishInput();
    }

    @Override
    public synchronized void onError(Throwable error) {
        failed = true;
        finishInput();
    }

    synchronized void abort() {
        if (!closed) {
            failed = true;
            finishInput();
            if (subscription != null) subscription.cancel();
        }
        if (preview != null) preview.reset();
    }

    synchronized JsonObject receipt(UUID operation) {
        var data = new JsonObject();
        data.addProperty("id", operation.toString());
        data.addProperty("billing", WzThreadUsage.GEMINI_API);
        if (usage == null) return data;
        try {
            long prompt = count("promptTokenCount", false);
            long hit = count("cachedContentTokenCount", true);
            long thoughts = count("thoughtsTokenCount", true);
            // Proto3 can omit the zero candidate count on blocked or malformed responses.
            long candidates = count("candidatesTokenCount", true);
            long output = Math.addExact(candidates, thoughts);
            long miss = Math.max(0, prompt - hit);
            long amount =
                    Math.addExact(
                            Math.multiplyExact(hit, WzGeminiBudget.CACHED),
                            Math.addExact(
                                    Math.multiplyExact(miss, WzGeminiBudget.INPUT),
                                    Math.multiplyExact(output, WzGeminiBudget.OUTPUT)));
            var fields = new JsonObject();
            fields.addProperty("hit", hit);
            fields.addProperty("miss", miss);
            fields.addProperty("output", output);
            fields.addProperty("reasoning", thoughts);
            data.add("usage", fields);
            data.addProperty("nanoUsd", amount);
        } catch (ArithmeticException | NumberFormatException invalid) {
            // An incomplete or invalid report must not release a reservation.
        }
        return data;
    }

    private long count(String key, boolean optional) {
        if (optional && !usage.has(key)) return 0;
        if (usage.has(key)
                && usage.get(key).isJsonPrimitive()
                && usage.getAsJsonPrimitive(key).isNumber()) {
            long n = usage.get(key).getAsBigDecimal().longValueExact();
            if (n >= 0) return n;
        }
        throw new ArithmeticException();
    }

    synchronized JsonObject result(JsonObject envelope) throws WenzhouChat.Notice {
        if (!closed || failed || !"STOP".equals(finish)) {
            if (preview != null) preview.reset();
            if ("MALFORMED_FUNCTION_CALL".equals(finish)) throw new WzGemini.Malformed(envelope);
            throw new WenzhouChat.Notice(
                    switch (finish) {
                        case "MAX_TOKENS" -> "Gemini 已达本轮输出上限，请缩小问题范围。";
                        case "SAFETY", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "RECITATION" ->
                                "Gemini 未能通过内容检查，请调整问题。";
                        default -> "Gemini 答复传输中断或格式无效，请重试。";
                    },
                    envelope);
        }
        if (preview != null && calls.isEmpty()) preview.flush();
        var message = new JsonObject();
        WzResponses.writeAnswer(message, answer.toString(), title && calls.isEmpty());
        // A signed text answer can still be followed by a same-turn reference review.
        message.add(WzGemini.CONTINUATION, parts);
        if (!calls.isEmpty()) message.add("tool_calls", calls);
        var choice = new JsonObject();
        choice.addProperty("finish_reason", calls.isEmpty() ? "stop" : "tool_calls");
        choice.add("message", message);
        var choices = new JsonArray();
        choices.add(choice);
        envelope.add("choices", choices);
        return envelope;
    }
}
