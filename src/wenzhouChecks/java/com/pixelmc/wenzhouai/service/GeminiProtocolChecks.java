/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.GeminiBudgetChecks.*;
import static com.pixelmc.wenzhouai.service.WenzhouChecks.*;
import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class GeminiProtocolChecks {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final String COUNTS =
            """
            {"promptTokenCount":5000,"cachedContentTokenCount":4200,"candidatesTokenCount":35,"thoughtsTokenCount":5}
            """
                    .strip();
    private static final long PAID = 4200 * 75 + 800 * 1500 + 40 * 7500;
    private static final String SIGNED =
            """
            [{"text":"","thoughtSignature":"first=="},{"thought":true,"text":"隐去","thoughtSignature":"second=="},
             {"functionCall":{"name":"query_game","args":{"kind":"tag","id":"m:a"},"id":"upA"},"thoughtSignature":"third=="},
             {"text":"","thoughtSignature":"fourth=="},
             {"functionCall":{"name":"query_game","args":{"kind":"tag","id":"m:b"},"id":"upB"}},
             {"functionCall":{"name":"find_item","args":{"query":"苹果"}}}]
            """;
    private static final String SIMPLE =
            """
            {"messages":[{"role":"system","content":"规则"},{"role":"user","content":"问题"}]}
            """;

    static void run(Path root) throws Exception {
        nativeLoop(root.resolve("native.json"));
        signedReview(root.resolve("review.json"));
        errors(root.resolve("errors.json"));
        omittedCandidates(root.resolve("omitted-candidates.json"));
        httpReservations(root.resolve("http-reservations.json"));
        shrinking(root.resolve("smaller.json"));
        simultaneous(root.resolve("simultaneous.json"));
    }

    private static WzGemini model(WzGeminiBudget ledger, WzGemini.Transport transport) {
        var settings = new WzGeminiSettings(KEY);
        return new WzGemini(PLAYER, settings, settings.config(), ledger, () -> null, transport);
    }

    private static JsonObject body(HttpRequest request) throws Exception {
        check(
                request.uri()
                                .toString()
                                .equals(
                                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-helium:streamGenerateContent?alt=sse")
                        && request.method().equals("POST"),
                "Pinned endpoint and model");
        check(
                request.headers().firstValue("x-goog-api-key").orElseThrow().equals(KEY)
                        && request.headers().firstValue("Authorization").isEmpty(),
                "Only x-goog-api-key");
        var received = new CompletableFuture<String>();
        request.bodyPublisher()
                .orElseThrow()
                .subscribe(
                        new Flow.Subscriber<ByteBuffer>() {
                            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            public void onNext(ByteBuffer buffer) {
                                while (buffer.hasRemaining()) bytes.write(buffer.get());
                            }

                            public void onComplete() {
                                received.complete(bytes.toString(StandardCharsets.UTF_8));
                            }

                            public void onError(Throwable error) {
                                received.completeExceptionally(error);
                            }
                        });
        String text = received.get(3, TimeUnit.SECONDS);
        check(!text.contains(KEY), "Secret absent from payload");
        return json(text);
    }

    private static void feed(WzGeminiStream stream, String text) {
        for (byte b : text.getBytes(StandardCharsets.UTF_8))
            stream.onNext(List.of(ByteBuffer.wrap(new byte[] {b})));
    }

    static void chunk(WzGeminiStream stream, String parts, String reason, String counts) {
        var candidate = new JsonObject();
        var content = new JsonObject();
        content.add("parts", JsonParser.parseString(parts));
        candidate.add("content", content);
        if (!reason.isBlank()) candidate.addProperty("finishReason", reason);
        var envelope = new JsonObject();
        var candidates = new JsonArray();
        candidates.add(candidate);
        envelope.add("candidates", candidates);
        if (counts != null) envelope.add("usageMetadata", json(counts));
        feed(stream, ": keepalive\r\ndata: " + envelope + "\r\n\r\n");
    }

    private static void done(WzGeminiStream stream) {
        chunk(stream, "[{\"text\":\"最终答复\"}]", "STOP", COUNTS);
        stream.onComplete();
    }

    private static String mode(JsonObject request) {
        return string(object(object(request, "toolConfig"), "functionCallingConfig"), "mode");
    }

    private static void nativeLoop(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        var settings = new WzGeminiSettings(KEY);
        var requests = new ArrayList<JsonObject>();
        var executions = new ArrayList<String>();
        var preview = new StringBuilder();
        var service =
                new WzGemini(
                        PLAYER,
                        settings,
                        settings.config(),
                        ledger,
                        () ->
                                new WzLiveText(
                                        s -> s,
                                        (type, part) -> {
                                            if ("answer.reset".equals(type)) preview.setLength(0);
                                            else preview.append(part);
                                        }),
                        (http, stream) -> {
                            var request = body(http);
                            requests.add(request);
                            check(
                                    number(ledger.summary(1), "pendingNanoUsd") > 0,
                                    "Persist before actual send");
                            var generation = object(request, "generationConfig");
                            var thinking = object(generation, "thinkingConfig");
                            check(
                                    "medium".equals(string(thinking, "thinkingLevel"))
                                            && !flag(thinking, "includeThoughts")
                                            && number(generation, "maxOutputTokens") == 8192,
                                    "Independent medium, hidden thoughts, full output");
                            check(
                                    "AUTO".equals(mode(request))
                                            && request.keySet()
                                                    .iterator()
                                                    .next()
                                                    .equals("systemInstruction")
                                            && object(request, "systemInstruction")
                                                    .toString()
                                                    .contains("[[wz-title]]"),
                                    "System and title prefix");
                            var declarations =
                                    request.getAsJsonArray("tools")
                                            .get(0)
                                            .getAsJsonObject()
                                            .getAsJsonArray("functionDeclarations");
                            var names = new HashSet<String>();
                            for (var entry : declarations) {
                                var tool = entry.getAsJsonObject();
                                names.add(string(tool, "name"));
                                check(
                                        tool.has("parametersJsonSchema")
                                                && !tool.has("parameters")
                                                && object(
                                                                object(
                                                                        tool,
                                                                        "parametersJsonSchema"),
                                                                "properties")
                                                        .has("stage_report"),
                                        "Actual schema and stage report");
                            }
                            check(
                                    names.containsAll(
                                            List.of(
                                                    "player_loadout",
                                                    "query_game",
                                                    "find_item",
                                                    "list_block_fields",
                                                    "read_block_field")),
                                    "Actual dynamic tools");
                            if (requests.size() == 1) {
                                check(
                                        names.contains("confirm_new_topic")
                                                && !names.contains("confirm_item"),
                                        "Initial tools");
                                var signed = JsonParser.parseString(SIGNED).getAsJsonArray();
                                for (var part : signed) chunk(stream, "[" + part + "]", "", null);
                                chunk(stream, "[]", "STOP", COUNTS);
                            } else {
                                check(
                                        requests.size() == 2
                                                && !names.contains("confirm_new_topic")
                                                && names.contains("confirm_item"),
                                        "Updated tools");
                                var turns = request.getAsJsonArray("contents");
                                var model = turns.get(turns.size() - 2).getAsJsonObject();
                                var user = turns.get(turns.size() - 1).getAsJsonObject();
                                check(
                                        "model".equals(string(model, "role"))
                                                && JsonParser.parseString(SIGNED)
                                                        .equals(model.get("parts")),
                                        "Every part and empty signature survives the chat loop unchanged");
                                var batch = user.getAsJsonArray("parts");
                                check(
                                        "user".equals(string(user, "role")) && batch.size() == 3,
                                        "Single response batch");
                                for (int i = 0; i < 3; i++) {
                                    var response =
                                            object(
                                                    batch.get(i).getAsJsonObject(),
                                                    "functionResponse");
                                    check(
                                            string(response, "name")
                                                            .equals(
                                                                    i == 2
                                                                            ? "find_item"
                                                                            : "query_game")
                                                    && (i == 2
                                                            ? !response.has("id")
                                                            : string(response, "id")
                                                                    .equals(i == 0 ? "upA" : "upB"))
                                                    && string(object(response, "response"), "query")
                                                            .equals(
                                                                    List.of("m:a", "m:b", "苹果")
                                                                            .get(i)),
                                            "Local order reversed back to original name, result and id "
                                                    + i);
                                }
                                chunk(
                                        stream,
                                        "[{\"thought\":true,\"text\":\"隐藏思考\"},{\"text\":\"真实\"}]",
                                        "",
                                        null);
                                chunk(
                                        stream,
                                        "[{\"text\":\"答案\\n[[wz-title]] 查询结果\"}]",
                                        "STOP",
                                        COUNTS);
                            }
                            stream.onComplete();
                            return 200;
                        });
        var title = new WenzhouChat.TitledModel(service, true);
        var usage = new WenzhouChat.Usage();
        var blocks = new JsonArray();
        blocks.add(json("{\"ref\":\"abc\",\"dimension\":\"minecraft:overworld\"}"));
        var answer =
                WenzhouChat.ask(
                        new JsonArray(),
                        "查一下",
                        title,
                        (mode, kind, id, page, purpose) -> {
                            executions.add(id);
                            var receipt = json("{\"status\":\"live\",\"total\":2}");
                            receipt.addProperty("query", id);
                            return receipt;
                        },
                        usage,
                        true,
                        false,
                        new WzDiagnostics("", ""),
                        new WzBlockTools(blocks),
                        s -> "",
                        s -> {});
        check(
                executions.equals(List.of("苹果", "m:a", "m:b")),
                "Actual WzItemChoice reorders find_item ahead of two calls");
        check(
                answer.answer().equals("真实答案")
                        && "查询结果".equals(title.title())
                        && preview.toString().equals("真实答案\n"),
                "Streamed only public text");
        check(
                usage.calls == 2
                        && usage.geminiReports == 2
                        && usage.geminiNanoUsd == 2 * PAID
                        && usage.hits == 8400
                        && usage.misses == 1600
                        && usage.reasoning == 10
                        && usage.output == 80,
                "Two real receipts");
        check(
                number(ledger.summary(1), "spentNanoUsd") == 2 * PAID
                        && number(ledger.summary(1), "pendingNanoUsd") == 0,
                "Settled retained usage");
        var history = answer.history();
        check(
                history.size() == 2
                        && history.toString().contains("真实答案")
                        && !history.toString().contains("隐藏思考"),
                "Returned chat history only contains the question and public answer");
        var next = json(SIMPLE);
        next.add("messages", history);
        var translated = WzGemini.payload(next, "minimal", new HashSet<>(), false);
        check(
                !translated.toString().contains("thoughtSignature")
                        && !translated.toString().contains("functionResponse"),
                "Plain next question history");
    }

    private static void signedReview(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        var parts =
                JsonParser.parseString(
                                """
                [{"text":"保留原始正文","thoughtSignature":"draft1=="},{"text":"","thoughtSignature":"draft2=="}]
                """)
                        .getAsJsonArray();
        var attempts = new AtomicInteger();
        var service =
                model(
                        ledger,
                        (http, stream) -> {
                            var request = body(http);
                            if (attempts.incrementAndGet() == 1) {
                                for (var part : parts) chunk(stream, "[" + part + "]", "", null);
                                chunk(stream, "[]", "STOP", COUNTS);
                                stream.onComplete();
                            } else {
                                var turns = request.getAsJsonArray("contents");
                                check(
                                        attempts.get() == 2
                                                && "NONE".equals(mode(request))
                                                && turns.size() == 3,
                                        "Review disables tools without an empty functionResponse batch");
                                var draft = turns.get(1).getAsJsonObject();
                                check(
                                        "model".equals(string(draft, "role"))
                                                && parts.equals(draft.get("parts"))
                                                && !request.toString().contains("functionResponse"),
                                        "Review preserves signed text and empty parts");
                                done(stream);
                            }
                            return 200;
                        });
        var result =
                WenzhouChat.ask(
                        new JsonArray(),
                        "复核",
                        service,
                        (mode, kind, id, page, purpose) -> new JsonObject(),
                        new WenzhouChat.Usage(),
                        false,
                        false,
                        new WzDiagnostics("", ""),
                        new WzBlockTools(new JsonArray()),
                        answer -> answer.contains("原始") ? "引用未通过" : "",
                        s -> {});
        check(
                result.answer().equals("最终答复")
                        && attempts.get() == 2
                        && result.history().size() == 2
                        && !result.history().toString().contains("thoughtSignature")
                        && !result.history().toString().contains("原始"),
                "Neither draft nor signed parts escape a reviewed turn");
    }

    private static void errors(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        for (String reason : List.of("MAX_TOKENS", "SAFETY", "MALFORMED_FUNCTION_CALL", "")) {
            var model =
                    model(
                            ledger,
                            (http, stream) -> {
                                chunk(stream, "[]", reason, COUNTS);
                                if (reason.isEmpty()) throw new IOException(KEY);
                                stream.onComplete();
                                return 200;
                            });
            var notice = expect(WenzhouChat.Notice.class, () -> model.complete(json(SIMPLE)));
            check(
                    number(notice.usageResponse, "nanoUsd") == PAID
                            && !notice.getMessage().contains(KEY)
                            && (notice instanceof WzGemini.Malformed)
                                    == reason.startsWith("MALFORMED"),
                    "Failed response is billed and redacted: " + reason);
        }
        var billedError =
                model(
                        ledger,
                        (http, stream) -> {
                            feed(
                                    stream,
                                    "{\"error\":{\"message\":\""
                                            + KEY
                                            + "\"},\n\"usageMetadata\":"
                                            + COUNTS
                                            + "}");
                            stream.onComplete();
                            return 429;
                        });
        var failure = expect(WenzhouChat.Notice.class, () -> billedError.complete(json(SIMPLE)));
        check(
                failure.getMessage().contains("429")
                        && !failure.getMessage().contains(KEY)
                        && number(ledger.summary(1), "spentNanoUsd") == 5 * PAID,
                "HTTP failure with counts is billed");
        var zero =
                model(
                        ledger,
                        (http, stream) -> {
                            feed(
                                    stream,
                                    "{\"usageMetadata\":{\"promptTokenCount\":0,\"candidatesTokenCount\":0}}");
                            stream.onComplete();
                            return 400;
                        });
        expect(WenzhouChat.Notice.class, () -> zero.complete(json(SIMPLE)));
        var tries = new AtomicInteger();
        var retry =
                model(
                        ledger,
                        (http, stream) -> {
                            tries.incrementAndGet();
                            throw new ConnectException(KEY);
                        });
        expect(WzGemini.Unsent.class, () -> retry.complete(json(SIMPLE)));
        check(
                tries.get() == 2 && number(ledger.summary(1), "pendingNanoUsd") == 0,
                "One pre-connect retry, release known zero only");
        var unknown =
                model(
                        ledger,
                        (http, stream) -> {
                            throw new IOException(KEY);
                        });
        expect(WenzhouChat.Notice.class, () -> unknown.complete(json(SIMPLE)));
        long preserved =
                number(new WzGeminiBudget(file, Clock.systemUTC()).summary(1), "pendingNanoUsd");
        check(preserved > 0, "Unknown disconnect remains reserved after restart");
        for (var timeout :
                List.of(
                        new java.net.http.HttpConnectTimeoutException("connect"),
                        new java.net.http.HttpTimeoutException("response"),
                        new java.util.concurrent.TimeoutException())) {
            var stalled =
                    model(
                            ledger,
                            (http, stream) -> {
                                throw timeout;
                            });
            expect(WenzhouChat.Notice.class, () -> stalled.complete(json(SIMPLE)));
        }
        check(
                number(new WzGeminiBudget(file, Clock.systemUTC()).summary(1), "pendingNanoUsd")
                        == preserved * 4,
                "Disconnect and timeout failures retain their own reservations");
        var stream = new WzGeminiStream(null, Set.of(), false);
        chunk(
                stream,
                "[{\"text\":\"ok\"}]",
                "STOP",
                "{\"promptTokenCount\":3,\"candidatesTokenCount\":2}");
        stream.onComplete();
        check(
                number(stream.receipt(UUID.randomUUID()), "nanoUsd") == 19500,
                "Absent cached and thinking default to zero");
    }

    private static void omittedCandidates(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        long total = 0;
        for (String reason : List.of("SAFETY", "MALFORMED_FUNCTION_CALL")) {
            boolean blocked = reason.equals("SAFETY");
            var service =
                    model(
                            ledger,
                            (http, stream) -> {
                                if (blocked) {
                                    feed(
                                            stream,
                                            "data: {\"promptFeedback\":{\"blockReason\":\"SAFETY\"},"
                                                    + "\"usageMetadata\":{\"promptTokenCount\":100,\"cachedContentTokenCount\":40}}\n\n");
                                } else {
                                    chunk(
                                            stream,
                                            "[]",
                                            reason,
                                            "{\"promptTokenCount\":100,\"thoughtsTokenCount\":7}");
                                }
                                stream.onComplete();
                                return 200;
                            });
            var failure = expect(WenzhouChat.Notice.class, () -> service.complete(json(SIMPLE)));
            var usage = object(failure.usageResponse, "usage");
            long amount = blocked ? 40 * 75 + 60 * 1500 : 100 * 1500 + 7 * 7500;
            total += amount;
            check(
                    (failure instanceof WzGemini.Malformed) == !blocked
                            && number(failure.usageResponse, "nanoUsd") == amount
                            && usage.has("output")
                            && number(usage, "output") == (blocked ? 0 : 7),
                    "Omitted zero candidates still bill input and thoughts: " + reason);
            var saved = read(file);
            check(
                    number(saved, "spent") == total
                            && number(object(saved, "dailySpent"), PLAYER.toString()) == total
                            && object(saved, "pending").size() == 0,
                    "Omitted candidates release the settled hold: " + reason);
        }
        for (String invalid :
                List.of(
                        "{\"promptTokenCount\":100,\"candidatesTokenCount\":-1}",
                        "{\"promptTokenCount\":100,\"candidatesTokenCount\":null}",
                        "{\"thoughtsTokenCount\":7}")) {
            var stream = new WzGeminiStream(null, Set.of(), false);
            chunk(stream, "[]", "SAFETY", invalid);
            stream.onComplete();
            check(
                    !stream.receipt(UUID.randomUUID()).has("nanoUsd"),
                    "Malformed or incomplete counts are not zero");
        }
    }

    private static void httpReservations(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        long paid = 0;
        for (int status : List.of(400, 401, 403, 404)) {
            for (boolean hasUsage : List.of(false, true)) {
                var service =
                        model(
                                ledger,
                                (http, stream) -> {
                                    feed(
                                            stream,
                                            "{\"error\":{\"code\":"
                                                    + status
                                                    + "}"
                                                    + (hasUsage
                                                            ? ",\"usageMetadata\":" + COUNTS
                                                            : "")
                                                    + "}");
                                    stream.onComplete();
                                    return status;
                                });
                var failure =
                        expect(WenzhouChat.Notice.class, () -> service.complete(json(SIMPLE)));
                if (hasUsage) paid += PAID;
                var restored = new WzGeminiBudget(file, Clock.systemUTC()).summary(1);
                check(
                        failure.getMessage().contains(Integer.toString(status))
                                && failure.usageResponse.has("nanoUsd") == hasUsage
                                && number(restored, "spentNanoUsd") == paid
                                && number(restored, "pendingNanoUsd") == 0,
                        "HTTP "
                                + status
                                + " settles usage first and otherwise releases the hold, usage="
                                + hasUsage);
            }
        }
        long pending = 0;
        for (int status : List.of(408, 422, 429, 500, 503, 504)) {
            var service =
                    model(
                            ledger,
                            (http, stream) -> {
                                stream.onComplete();
                                return status;
                            });
            var failure = expect(WenzhouChat.Notice.class, () -> service.complete(json(SIMPLE)));
            var restored = new WzGeminiBudget(file, Clock.systemUTC()).summary(1);
            check(
                    !failure.usageResponse.has("nanoUsd")
                            && number(restored, "spentNanoUsd") == paid
                            && number(restored, "pendingNanoUsd") > pending,
                    "HTTP " + status + " without a receipt keeps its own reservation");
            pending = number(restored, "pendingNanoUsd");
        }
    }

    private static void shrinking(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        var settings = new WzGeminiSettings(KEY);
        var small =
                new WzGemini(
                        PLAYER,
                        settings,
                        limits(1, 100_000_000L, 15_000_000L),
                        ledger,
                        () -> null,
                        (http, stream) -> {
                            var gen = object(body(http), "generationConfig");
                            check(
                                    number(gen, "maxOutputTokens") >= 1024
                                            && number(gen, "maxOutputTokens") < 8192,
                                    "Actual outgoing maxOutputTokens shrinks");
                            done(stream);
                            return 200;
                        });
        small.complete(json(SIMPLE));
        var large = json(SIMPLE);
        large.add(
                "tools",
                JsonParser.parseString(
                        """
                [{"type":"function","function":{"name":"query_game","parameters":{"type":"object"}}}]
                """));
        var assistant =
                json(
                        """
                {"role":"assistant","_wzGeminiParts":[{"functionCall":{"name":"query_game","id":"id"}}],
                 "tool_calls":[{"id":"id","function":{"name":"query_game"}}]}
                """);
        var result = json("{\"role\":\"tool\",\"tool_call_id\":\"id\"}");
        result.addProperty("content", "{\"text\":\"" + "大".repeat(7000) + "\"}");
        var messages = large.getAsJsonArray("messages");
        messages.add(assistant);
        messages.add(result);
        var emergency =
                new WzGemini(
                        PLAYER,
                        settings,
                        limits(1, 100_000_000L, 20_000_000L),
                        ledger,
                        () -> null,
                        (http, stream) -> {
                            var payload = body(http);
                            check(
                                    "NONE".equals(mode(payload))
                                            && payload.has("tools")
                                            && payload.toString().contains("functionResponse")
                                            && payload.toString().contains("truncated")
                                            && payload.toString().contains("直接作答"),
                                    "Early wrap keeps declared tools and pairing");
                            done(stream);
                            return 200;
                        });
        emergency.complete(large);
        messages.remove(result);
        expect(WzGemini.Unsent.class, () -> emergency.complete(large));
        var zero =
                new WzGemini(
                        PLAYER,
                        settings,
                        limits(1, 0, 0),
                        ledger,
                        () -> null,
                        (http, stream) -> {
                            throw new AssertionError("No transport on refusal");
                        });
        check(
                expect(WzGemini.Unsent.class, () -> zero.complete(json(SIMPLE)))
                        .getMessage()
                        .contains("DeepSeek"),
                "Explicit switch required");
        var refused = new WenzhouChat.Usage();
        expect(
                WzGemini.Unsent.class,
                () ->
                        WenzhouChat.ask(
                                new JsonArray(),
                                "余额用完",
                                zero,
                                (mode, kind, id, page) -> new JsonObject(),
                                refused));
        check(
                refused.calls == 0 && refused.nanoYuan == 0 && refused.receipts.isEmpty(),
                "No DeepSeek charge or phantom call on first refusal");
    }

    private static void simultaneous(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        var entered = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<JsonObject>>();
            for (int i = 0; i < 3; i++) {
                var active =
                        model(
                                ledger,
                                (http, stream) -> {
                                    entered.countDown();
                                    if (!release.await(10, TimeUnit.SECONDS))
                                        throw new AssertionError("Stuck mock stream");
                                    done(stream);
                                    return 200;
                                });
                futures.add(pool.submit(() -> active.complete(json(SIMPLE))));
            }
            check(entered.await(10, TimeUnit.SECONDS), "Three in flight");
            var blocked =
                    model(
                            ledger,
                            (http, stream) -> {
                                throw new AssertionError("Fourth request sent");
                            });
            check(
                    expect(WzGemini.Unsent.class, () -> blocked.complete(json(SIMPLE)))
                            .getMessage()
                            .contains("正忙"),
                    "Fourth exchange rejected");
            release.countDown();
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
            check(
                    number(ledger.summary(1), "spentNanoUsd") == 3 * PAID,
                    "Concurrent slots settled");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
