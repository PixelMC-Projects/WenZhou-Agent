/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WenzhouChecks.*;
import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pixelmc.wenzhouai.manager.WzDirectory;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.util.thread.ReentrantBlockableEventLoop;

final class ChatChecks {
    private static final UUID PLAYER = UUID.randomUUID();

    static void run(Path root) throws Exception {
        caps();
        preferences(root);
        usage(root);
        privacy(root);
        trialLoadout();
    }

    private static JsonObject reply(String answer) {
        var reply = json("{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{}}]}");
        reply.getAsJsonArray("choices")
                .get(0)
                .getAsJsonObject()
                .getAsJsonObject("message")
                .addProperty("content", answer);
        return reply;
    }

    private static JsonObject call(String name, String args, int index) {
        var call =
                json(
                        """
                {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"type":"function","function":{}}]}}]}
                """);
        var entry =
                call.getAsJsonArray("choices")
                        .get(0)
                        .getAsJsonObject()
                        .getAsJsonObject("message")
                        .getAsJsonArray("tool_calls")
                        .get(0)
                        .getAsJsonObject();
        entry.addProperty("id", "call" + index);
        entry.getAsJsonObject("function").addProperty("name", name);
        entry.getAsJsonObject("function").addProperty("arguments", args);
        return call;
    }

    private static WenzhouChat.Result ask(
            WenzhouChat.Model model,
            Function<String, String> checkReferences,
            WenzhouChat.Usage usage)
            throws Exception {
        return WenzhouChat.ask(
                new JsonArray(),
                "本服问题",
                model,
                (mode, kind, id, page, purpose) -> json("{\"status\":\"live\"}"),
                usage,
                false,
                false,
                new WzDiagnostics("", ""),
                new WzBlockTools(new JsonArray()),
                checkReferences,
                text -> {});
    }

    private static void caps() throws Exception {
        var rounds = new AtomicInteger();
        var usage = new WenzhouChat.Usage();
        var result =
                ask(
                        request -> {
                            int n = rounds.incrementAndGet();
                            if (n <= 14) {
                                check(
                                        request.has("tools") && !request.has("tool_choice"),
                                        "Exploration round " + n);
                                return call(
                                        "query_game",
                                        "{\"kind\":\"tag\",\"id\":\"test:tag" + n + "\"}",
                                        n);
                            }
                            check(
                                    n <= 16
                                            && request.has("tools")
                                            && string(request, "tool_choice").equals("none"),
                                    "Hard cap including review");
                            if (n == 15) return reply("付过费的最终正文");
                            check(request.toString().contains("付过费的最终正文"), "Review sees its draft");
                            throw new WzGemini.Unsent("余额不足");
                        },
                        text -> "引用未确证",
                        usage);
        check(
                usage.calls == 15 && rounds.get() == 16 && result.answer().startsWith("付过费的最终正文"),
                "Budget refusal during review keeps paid answer");
        rounds.set(0);
        var correction =
                ask(
                        request -> {
                            int n = rounds.incrementAndGet();
                            check(n <= 2, "One review only");
                            if (n == 2)
                                check(
                                        "none".equals(string(request, "tool_choice")),
                                        "Review cannot explore");
                            return reply(n == 1 ? "初稿" : "复核正文");
                        },
                        s -> "仍有疑问",
                        new WenzhouChat.Usage());
        check(
                rounds.get() == 2 && correction.answer().startsWith("复核正文"),
                "Keep readable reviewed text at cap");
        rounds.set(0);
        var fallback =
                ask(
                        request ->
                                rounds.incrementAndGet() == 1
                                        ? reply("保留原答")
                                        : call("player_loadout", "{}", 2),
                        s -> "未核实",
                        new WenzhouChat.Usage());
        check(
                rounds.get() == 2 && fallback.answer().startsWith("保留原答"),
                "Illegal review tool does not discard prose");
        rounds.set(0);
        var interruptedReview =
                ask(
                        request -> {
                            if (rounds.incrementAndGet() == 1) return reply("已完成正文");
                            throw new java.io.IOException("review unavailable");
                        },
                        s -> "未核实",
                        new WenzhouChat.Usage());
        check(
                rounds.get() == 2 && interruptedReview.answer().startsWith("已完成正文"),
                "Transport failure during review keeps the draft");
        rounds.set(0);
        var failed =
                expect(
                        WzGemini.Malformed.class,
                        () ->
                                ask(
                                        request -> {
                                            check(
                                                    rounds.incrementAndGet() <= 2,
                                                    "No unbounded repair");
                                            throw new WzGemini.Malformed(new JsonObject());
                                        },
                                        s -> "",
                                        new WenzhouChat.Usage()));
        check(
                rounds.get() == 2 && failed.getMessage().contains("格式"),
                "One repair for malformed native function");
        rounds.set(0);
        ask(
                request -> {
                    check(rounds.incrementAndGet() <= 2, "One markup repair");
                    return reply("<|DSML|>");
                },
                s -> "",
                new WenzhouChat.Usage());
        check(rounds.get() == 2, "Text imitation has a bounded repair");
    }

    private static void preferences(Path root) throws Exception {
        var saved = json("{\"projectTerraSelected\":true}");
        check(
                WzProjectModels.TERRA.equals(WzProjectModels.selected(saved)),
                "Read legacy Terra preference");
        var directory =
                new WzDirectory(
                        input -> {
                            check(
                                    "model_preferences".equals(string(input, "field"))
                                            && PLAYER.toString().equals(string(input, "player")),
                                    "Existing preference namespace");
                            if ("storage.set".equals(string(input, "op"))) {
                                check(
                                        number(input, "expectedRevision") == 17,
                                        "CAS revision passed");
                                saved.entrySet().clear();
                                object(input, "value")
                                        .entrySet()
                                        .forEach(
                                                entry ->
                                                        saved.add(
                                                                entry.getKey(), entry.getValue()));
                            }
                            var row = json("{\"revision\":17}");
                            row.add("value", saved.deepCopy());
                            return CompletableFuture.completedFuture(row);
                        });
        var models = new WzProjectModels(directory);
        var terra =
                json("{\"available\":true,\"granted\":true,\"effort\":\"high\",\"terraQuota\":{}}");
        var pick = json("{\"model\":\"gemini-api\"}");
        check(
                "terra-api"
                        .equals(string(models.view(PLAYER, null, "low", terra, "medium"), "model")),
                "Legacy preference active");
        check(
                models.change(PLAYER, pick, null, "low", terra, null).has("error"),
                "Legacy connection cannot set Gemini");
        var current =
                object(models.change(PLAYER, pick, null, "low", terra, "medium"), "modelPicker");
        check(
                !saved.has("projectTerraSelected")
                        && "gemini-api".equals(string(saved, "selectedManagedModel"))
                        && "gemini-api".equals(string(current, "model")),
                "New preference persists");
        var legacy = models.view(PLAYER, null, "high", terra, null);
        check(
                !legacy.toString().contains("gemini-api")
                        && "deepseek".equals(string(legacy, "model")),
                "Capable preference hidden on legacy");
        check(
                "gemini-api".equals(string(models.view(PLAYER, null, "low", terra, ""), "model")),
                "Disabled selection remains explicit");
        expect(
                WenzhouChat.Notice.class,
                () -> WzProjectModels.resolve(PLAYER, "gemini-api", null, "low", true, null));
        expect(
                WenzhouChat.Notice.class,
                () -> WzProjectModels.resolve(PLAYER, "gemini-api", null, "low", true, ""));
        expect(
                WenzhouChat.Notice.class,
                () -> WzProjectModels.resolve(PLAYER, "other", null, "low", true, "medium"));
        var gemini = WzProjectModels.resolve(PLAYER, "gemini-api", null, "high", false, "medium");
        check(
                gemini.gemini()
                        && !gemini.plan()
                        && !gemini.project()
                        && !gemini.deepseek()
                        && "medium".equals(gemini.effort()),
                "Gemini never selects DeepSeek");
        check(
                WzProjectModels.resolveTerra(terra, "low").project()
                        && WzProjectModels.resolve(PLAYER, "", null, "low", false, null).deepseek()
                        && new WzOwnerModels.Turn(
                                        WzOwnerModels.Kind.CHATGPT_PLAN, "plan", "high", 2)
                                .plan(),
                "Explicit provider kinds");
        var trial = new WzProjectModels(null);
        trial.change(PLAYER, pick, null, "low", new JsonObject(), "medium");
        check(
                "gemini-api"
                        .equals(
                                string(
                                        trial.view(PLAYER, null, "low", new JsonObject(), "medium"),
                                        "model")),
                "No Manager required for trial");
        trial.disconnected(PLAYER);
        check(
                "deepseek"
                        .equals(
                                string(
                                        trial.view(PLAYER, null, "low", new JsonObject(), "medium"),
                                        "model")),
                "Trial preference expires");
        try (var account = new WzChatGptAccount(root.resolve("offline"), PLAYER)) {
            var owner = new WzOwnerModels(PLAYER, account, directory);
            check(
                    !models.change(
                                            PLAYER,
                                            json("{\"model\":\"deepseek\",\"effort\":\"low\"}"),
                                            owner,
                                            "low",
                                            terra,
                                            "medium")
                                    .has("error")
                            && !saved.has("selectedManagedModel")
                            && !saved.has("projectTerraSelected"),
                    "Owner returns to personal preference");
        }
    }

    private static void usage(Path root) throws Exception {
        var recorder = new WenzhouChat.Usage();
        var stream = new WzCompletionStream(null);
        stream.onNext(
                """
                data: {"id":"receipt","usage":{"prompt_cache_hit_tokens":10,"prompt_cache_miss_tokens":20,
                "completion_tokens":30,"completion_tokens_details":{"reasoning_tokens":5}},
                "choices":[{"delta":{"content":"答复"},"finish_reason":"stop"}]}
                """
                        .replace("\n", ""));
        stream.onNext("data: [DONE]");
        var ds = stream.response();
        check("deepseek".equals(string(ds, "billing")), "Explicit DeepSeek stream source");
        ds.add("_wzQuote", json("{\"period\":\"test\",\"hit\":1,\"miss\":2,\"output\":3}"));
        for (String provider : List.of("deepseek", "chatgpt_plan", "openai_api", "gemini_api")) {
            var reply =
                    switch (provider) {
                        case "deepseek" -> ds;
                        case "gemini_api" ->
                                json(
                                        "{\"usage\":{\"hit\":1,\"miss\":2,\"output\":3,\"reasoning\":2},\"nanoUsd\":45}");
                        default ->
                                json(
                                        """
                    {"usage":{"input_tokens":20,"input_tokens_details":{"cached_tokens":10},"output_tokens":8,
                    "output_tokens_details":{"reasoning_tokens":3}},"nanoUsd":123}
                    """);
                    };
            reply.addProperty("id", "receipt");
            reply.addProperty("billing", provider);
            recorder.beginCall();
            recorder.record(reply, 0);
        }
        check(
                recorder.planReports == 1
                        && recorder.pricedReports == 1
                        && recorder.projectReports == 1
                        && recorder.geminiReports == 1
                        && recorder.nanoYuan == 140
                        && recorder.nanoUsd == 123
                        && recorder.geminiNanoUsd == 45,
                "Four distinct prices and currencies");
        var merged = WzThreadUsage.merge(new JsonArray(), recorder.receipts);
        check(
                !flag(merged, "missing") && merged.getAsJsonArray("receipts").size() == 4,
                "Provider scoped IDs");
        ds.remove("billing");
        for (String unknown : List.of("", "future")) {
            if (!unknown.isEmpty()) ds.addProperty("billing", unknown);
            recorder.beginCall();
            recorder.record(ds, 0);
        }
        check(
                recorder.nanoYuan == 140
                        && recorder.display().contains("未识别")
                        && recorder.receipts.size() == 6
                        && recorder.receipts
                                .get(4)
                                .getAsJsonObject()
                                .keySet()
                                .equals(java.util.Set.of("id", "billing"))
                        && "unknown"
                                .equals(
                                        string(
                                                recorder.receipts.get(5).getAsJsonObject(),
                                                "billing")),
                "Unknown or absent source remains unpriced across history and live clients");
        var charge = new WzChargeLedger(root.resolve("charges.json"));
        for (var receipt : recorder.receipts) charge.record(PLAYER, receipt.getAsJsonObject());
        var unknown =
                json("{\"id\":\"bad\",\"nanoYuan\":200,\"billing\":\"other\",\"reasoning\":0}");
        charge.record(PLAYER, unknown);
        var quota =
                new WzQuotaLedger(
                        root.resolve("quota"),
                        new WzDirectory(
                                request -> {
                                    throw new AssertionError(
                                            "No Manager quota handoff for an unrecognized source");
                                }));
        check(
                quota.record(PLAYER, 0, unknown) == null,
                "Untrusted RMB fields are ignored even at quota handoff");
        recorder.receipts.add(unknown);
        check(
                number(charge.account(PLAYER), "nanoYuan") == 140
                        && number(charge.account(PLAYER), "reports") == 1,
                "RMB ledger only accepts explicit DeepSeek receipts");
        check(
                flag(WzThreadUsage.merge(new JsonArray(), recorder.receipts), "missing"),
                "Unknown receipt remains unpriced");
    }

    private static void trialLoadout() throws Exception {
        // Use the same task queue as MinecraftServer without starting a world.
        var main = Thread.currentThread();
        var server =
                new ReentrantBlockableEventLoop<Runnable>("loadout-test") {
                    @Override
                    protected Runnable wrapRunnable(Runnable task) {
                        return task;
                    }

                    @Override
                    protected boolean shouldRun(Runnable task) {
                        return true;
                    }

                    @Override
                    protected Thread getRunningThread() {
                        return main;
                    }
                };
        record Player(boolean disconnected, boolean owner) {}
        var owner = new Player(false, true);
        var current = new AtomicReference<>(owner);
        var reads = new AtomicInteger();
        Supplier<CompletableFuture<JsonObject>> submit =
                () ->
                        WenzhouReadTools.trialLoadout(
                                server,
                                () -> {
                                    check(
                                            server.isSameThread(),
                                            "Resolve the player only on the server thread");
                                    return current.get();
                                },
                                player -> {
                                    check(
                                            server.isSameThread(),
                                            "Check the current connection and owner on the server thread");
                                    return !player.disconnected() && player.owner();
                                },
                                player -> {
                                    check(
                                            server.isSameThread() && current.get() == player,
                                            "Snapshot on the same active connection");
                                    reads.incrementAndGet();
                                    return json("{\"personal\":{\"status\":\"live\"}}");
                                });
        for (var atExecution :
                new Player[] {owner, new Player(true, true), new Player(false, false), null}) {
            current.set(owner);
            var pending = CompletableFuture.supplyAsync(submit).get(5, TimeUnit.SECONDS);
            check(
                    !pending.isDone() && server.getPendingTasksCount() == 1,
                    "Worker cannot read before the main thread runs");
            current.set(atExecution);
            check(server.pollTask(), "Server runs the queued loadout read");
            var result = pending.get(5, TimeUnit.SECONDS);
            if (atExecution == owner) {
                check(
                        "live".equals(string(object(result, "personal"), "status")),
                        "Connected owner can read loadout");
            } else {
                check(
                        "unavailable".equals(string(result, "status")) && !result.has("personal"),
                        "Logout, changed ownership or a missing player rejects the queued read");
            }
        }
        // WzService already submits the outer lookup. A reentrant submission can run later.
        current.set(owner);
        var nested =
                CompletableFuture.supplyAsync(
                                () -> server.submit(submit).thenCompose(result -> result))
                        .get(5, TimeUnit.SECONDS);
        check(
                server.pollTask() && !nested.isDone(),
                "Outer lookup returns without blocking the server");
        current.set(new Player(true, true));
        check(
                server.pollTask()
                        && "unavailable".equals(string(nested.get(5, TimeUnit.SECONDS), "status")),
                "Disconnect between nested submissions is observed by the inner task");
        check(reads.get() == 1, "No snapshot on denied connections");
    }

    private static void privacy(Path root) throws Exception {
        var notes = new WzTurnNotes();
        var personal = json("{\"personal\":{\"status\":\"live\"}}");
        notes.observe("player_loadout", "*", personal);
        check(notes.personalGameplayRead(), "Personal snapshot marks the turn private");
        var shares = new WzPlayerShares(root.resolve("shares"), null);
        var thread =
                json(
                        """
                {"title":"私人料理","titleSince":99,"messages":[
                {"question":"私人装备","personalGameplayRead":true,"reply":{"text":"隐私"}},
                {"question":"私人食物","personalFoodRead":true,"reply":{}},
                {"question":"钓鱼指南","modelSelection":"gemini-api","reply":{"text":"公开"}}]}
                """);
        var turns = thread.getAsJsonArray("messages");
        check(
                WzHistory.visibleTitle(thread, turns.get(0).getAsJsonObject(), 0)
                        .equals(WzHistory.PRIVATE_TITLE),
                "Private sidebar title");
        var preview = shares.preview(PLAYER, "tester", thread);
        check(
                !preview.toString().contains("私人")
                        && string(preview, "title").equals("钓鱼指南")
                        && preview.getAsJsonArray("messages").size() == 1
                        && string(preview, "models").equals("Gemini Helium"),
                "Shared title regenerated after filtering");
        turns.remove(2);
        check(
                shares.preview(PLAYER, "tester", thread).has("error"),
                "All personal thread cannot be shared");
        var reads = new AtomicInteger();
        var requests = new AtomicInteger();
        WenzhouChat.ask(
                new JsonArray(),
                "配装",
                request -> {
                    int n = requests.incrementAndGet();
                    if (n == 1) return call("player_loadout", "{\"target\":\"someone\"}", 1);
                    if (n == 2) return call("player_loadout", "{\"uuid\":\"" + PLAYER + "\"}", 2);
                    if (n == 3) return call("player_loadout", "{}", 3);
                    return reply("完成");
                },
                (mode, kind, id, page) -> {
                    check(
                            "player_loadout".equals(kind) && "*".equals(id) && page == 1,
                            "Only authenticated self lookup");
                    reads.incrementAndGet();
                    return personal;
                },
                new WenzhouChat.Usage());
        check(reads.get() == 1, "Identity overrides rejected before lookup");
    }
}
