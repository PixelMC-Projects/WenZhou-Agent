package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Native GenerateContent transport. It never participates in Terra's fallback route. */
final class WzGemini implements WenzhouChat.Model {
    static final String CONTINUATION = "_wzGeminiParts";
    static final URI ENDPOINT =
            URI.create(
                    "https://generativelanguage.googleapis.com/v1beta/models/"
                            + WzGeminiSettings.MODEL
                            + ":streamGenerateContent?alt=sse");
    private static final Semaphore SLOTS = new Semaphore(3);

    static final class Unsent extends WenzhouChat.Notice {
        Unsent(String message) {
            super(message);
        }
    }

    static final class Malformed extends WenzhouChat.Notice {
        Malformed(JsonObject usage) {
            super("Gemini 工具参数格式无效。", usage);
        }
    }

    @FunctionalInterface
    interface Transport {
        int send(HttpRequest request, WzGeminiStream stream) throws Exception;
    }

    private static final class Client {
        static final HttpClient HTTP =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(12))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    private final UUID player;
    private final WzGeminiSettings settings;
    private final WzGeminiSettings.Config config;
    private final WzGeminiBudget budget;
    private final Supplier<WzCompletionStream.Preview> previews;
    private final Transport transport;

    WzGemini(
            UUID player,
            WzGeminiSettings settings,
            WzGeminiSettings.Config config,
            WzGeminiBudget budget,
            Supplier<WzCompletionStream.Preview> previews) {
        this(player, settings, config, budget, previews, WzGemini::send);
    }

    WzGemini(
            UUID player,
            WzGeminiSettings settings,
            WzGeminiSettings.Config config,
            WzGeminiBudget budget,
            Supplier<WzCompletionStream.Preview> previews,
            Transport transport) {
        this.player = player;
        this.settings = settings;
        this.config = config;
        this.budget = budget;
        this.previews = previews;
        this.transport = transport;
    }

    private static int send(HttpRequest request, WzGeminiStream stream) throws Exception {
        var pending =
                Client.HTTP.sendAsync(
                        request, info -> HttpResponse.BodySubscribers.fromSubscriber(stream));
        try {
            return pending.get(100, TimeUnit.SECONDS).statusCode();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ConnectException refused) throw refused;
            throw e;
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static JsonObject content(String role, JsonArray parts) {
        var item = new JsonObject();
        item.addProperty("role", role);
        item.add("parts", parts);
        return item;
    }

    private static JsonArray text(String value) {
        var part = new JsonObject();
        part.addProperty("text", value);
        var parts = new JsonArray();
        parts.add(part);
        return parts;
    }

    static JsonObject payload(
            JsonObject request, String level, Set<String> allowed, boolean compact) throws Unsent {
        var result = new JsonObject();
        var contents = new JsonArray();
        var messages = request.getAsJsonArray("messages");
        boolean title = flag(object(request, "title"), "enabled");
        for (int i = 0; i < messages.size(); i++) {
            var message = messages.get(i).getAsJsonObject();
            String role = string(message, "role");
            String value = string(message, "content");
            if ("system".equals(role)) {
                var system = new JsonObject();
                system.add(
                        "parts",
                        text(value + (title ? "\n\n" + WzResponses.TITLE_INSTRUCTION : "")));
                result.add("systemInstruction", system);
            } else if (message.has(CONTINUATION)) {
                JsonArray parts = message.getAsJsonArray(CONTINUATION);
                contents.add(content("model", parts.deepCopy()));
                var results = new LinkedHashMap<String, JsonObject>();
                while (i + 1 < messages.size()) {
                    var tool = messages.get(i + 1).getAsJsonObject();
                    if (!"tool".equals(string(tool, "role"))) break;
                    i++;
                    String id = string(tool, "tool_call_id");
                    String raw = string(tool, "content");
                    var response = JsonParser.parseString(raw).getAsJsonObject();
                    if (compact && raw.length() > 1024) {
                        response = new JsonObject();
                        response.addProperty("truncated", true);
                        response.addProperty("status", "omitted");
                        response.addProperty("message", "此条结果超出剩余额度，无法据此作结论。");
                    }
                    if (id.isEmpty() || results.put(id, response) != null) throw broken();
                }
                var responses =
                        orderedResults(parts, message.getAsJsonArray("tool_calls"), results);
                if (!responses.isEmpty()) contents.add(content("user", responses));
            } else if ("assistant".equals(role) || "user".equals(role)) {
                if (message.has("tool_calls")) throw broken();
                contents.add(content("assistant".equals(role) ? "model" : "user", text(value)));
            } else throw broken();
        }
        if (compact) contents.add(content("user", text("剩余额度有限，查阅已结束。请仅根据保留的证据直接作答，明确说明未核实的部分。")));
        result.add("contents", contents);
        if (request.get("tools") instanceof JsonArray tools && !tools.isEmpty()) {
            var declarations = new JsonArray();
            for (var entry : tools) {
                JsonObject fn = entry.getAsJsonObject().getAsJsonObject("function");
                var declaration = new JsonObject();
                String name = string(fn, "name");
                allowed.add(name);
                declaration.addProperty("name", name);
                declaration.addProperty("description", string(fn, "description"));
                declaration.add("parametersJsonSchema", fn.get("parameters").deepCopy());
                declarations.add(declaration);
            }
            var group = new JsonObject();
            group.add("functionDeclarations", declarations);
            var groups = new JsonArray();
            groups.add(group);
            result.add("tools", groups);
            boolean closed = compact || "none".equals(string(request, "tool_choice"));
            var mode = new JsonObject();
            mode.addProperty("mode", closed ? "NONE" : "AUTO");
            var toolConfig = new JsonObject();
            toolConfig.add("functionCallingConfig", mode);
            result.add("toolConfig", toolConfig);
            if (closed) allowed.clear();
        }
        var thinking = new JsonObject();
        thinking.addProperty("includeThoughts", false);
        thinking.addProperty("thinkingLevel", level);
        var generation = new JsonObject();
        generation.add("thinkingConfig", thinking);
        generation.addProperty("maxOutputTokens", WzGeminiBudget.MAX_OUTPUT);
        result.add("generationConfig", generation);
        return result;
    }

    private static Unsent broken() {
        return new Unsent("Gemini 工具记录不完整，请重新提问。");
    }

    private static JsonArray orderedResults(
            JsonArray parts, JsonArray calls, Map<String, JsonObject> results) throws Unsent {
        var responses = new JsonArray();
        for (var part : parts) {
            if (!(part.getAsJsonObject().get("functionCall") instanceof JsonObject nativeCall))
                continue;
            if (calls == null || responses.size() >= calls.size()) throw broken();
            var call = calls.get(responses.size()).getAsJsonObject();
            String name = string(nativeCall, "name"),
                    localId = string(call, "id"),
                    upstream = string(nativeCall, "id");
            var data = results.remove(localId);
            if (data == null
                    || !name.equals(string(object(call, "function"), "name"))
                    || (!upstream.isEmpty() && !upstream.equals(localId))) throw broken();
            var response = new JsonObject();
            response.addProperty("name", name);
            if (!upstream.isEmpty()) response.addProperty("id", upstream);
            response.add("response", data);
            var wrapper = new JsonObject();
            wrapper.add("functionResponse", response);
            responses.add(wrapper);
        }
        if (!results.isEmpty()
                || (calls != null && (responses.isEmpty() || responses.size() != calls.size())))
            throw broken();
        return responses;
    }

    @Override
    public JsonObject complete(JsonObject request) throws Exception {
        if (!SLOTS.tryAcquire()) throw new Unsent("Gemini 正忙，请稍后重试。");
        try {
            boolean compact = false;
            boolean retry = false;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                var allowed = new HashSet<String>();
                var body = payload(request, config.level(), allowed, compact);
                var stream =
                        new WzGeminiStream(
                                previews.get(), allowed, flag(object(request, "title"), "enabled"));
                long bound =
                        body.toString().getBytes(StandardCharsets.UTF_8).length
                                + 1024L
                                + 16L * body.getAsJsonArray("contents").size();
                WzGeminiBudget.Reservation hold;
                String key;
                synchronized (settings) {
                    key = settings.authorizedKey(config);
                    if (key.isEmpty()) throw new Unsent("Gemini 服务已关闭或设置已变更，请重新选择模型。");
                    try {
                        hold = budget.reserve(player, config, bound);
                    } catch (WzGeminiBudget.Refused insufficient) {
                        if (!compact && insufficient.context && hasTools(request)) {
                            compact = true;
                            continue;
                        }
                        throw new Unsent(insufficient.getMessage());
                    } catch (RuntimeException unavailable) {
                        throw new Unsent("Gemini 预算账本不可用，已停止请求。");
                    }
                }
                boolean sent = false;
                int status = -1;
                try {
                    body.getAsJsonObject("generationConfig")
                            .addProperty("maxOutputTokens", hold.outputTokens());
                    var http =
                            HttpRequest.newBuilder(ENDPOINT)
                                    .timeout(Duration.ofSeconds(100))
                                    .header("Content-Type", "application/json")
                                    .header("Accept", "text/event-stream")
                                    .header("x-goog-api-key", key)
                                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                                    .build();
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (settings.authorizedKey(config).isEmpty())
                        throw new Unsent("Gemini 设置已变更，请重新选择模型。");
                    sent = true;
                    status = transport.send(http, stream);
                } catch (ConnectException notConnected) {
                    sent = false;
                    if (!retry) {
                        retry = true;
                        continue;
                    }
                    throw new Unsent("Gemini 连接失败，请稍后重试。");
                } catch (InterruptedException | Unsent stopped) {
                    throw stopped;
                } catch (Exception failed) {
                    // Do not expose a provider error body, HTTP headers, or the underlying
                    // exception.
                    stream.onError(failed);
                    throw new WenzhouChat.Notice(
                            "Gemini 连接中断或超时，请稍后重试。", stream.receipt(hold.id()));
                } finally {
                    try {
                        if (status != 200) stream.abort();
                    } finally {
                        JsonObject receipt = stream.receipt(hold.id());
                        if (receipt.has("nanoUsd")) settle(hold, number(receipt, "nanoUsd"));
                        else if (!sent
                                || status == 400
                                || status == 401
                                || status == 403
                                || status == 404) settle(hold, 0);
                    }
                }
                JsonObject receipt = stream.receipt(hold.id());
                if (status != 200) {
                    String hint =
                            switch (status) {
                                case 401, 403 -> "请服主检查 Gemini 密钥与服务权限。";
                                case 429 -> "服务限流，请稍后重试。";
                                case 400 -> "请求参数无效，请联系服主。";
                                default -> "服务暂不可用，请稍后重试。";
                            };
                    throw new WenzhouChat.Notice("Gemini HTTP " + status + "，" + hint, receipt);
                }
                return stream.result(receipt);
            }
        } finally {
            SLOTS.release();
        }
    }

    private void settle(WzGeminiBudget.Reservation hold, long amount) {
        try {
            budget.settle(hold.id(), amount);
        } catch (RuntimeException failed) {
            // The original durable hold remains in force. Do not discard an otherwise valid answer.
            com.mojang.logging.LogUtils.getLogger()
                    .error("WenZhou Gemini settlement pending: {}", hold.id());
        }
    }

    private static boolean hasTools(JsonObject request) {
        for (var message : request.getAsJsonArray("messages"))
            if (message.getAsJsonObject().has("tool_calls")) return true;
        return false;
    }
}
