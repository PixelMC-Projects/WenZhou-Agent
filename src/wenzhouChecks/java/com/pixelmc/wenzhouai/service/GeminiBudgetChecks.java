/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WenzhouChecks.*;
import static com.pixelmc.wenzhouai.service.WzData.*;
import static com.pixelmc.wenzhouai.service.WzGeminiBudget.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pixelmc.wenzhouai.manager.WzAdminBackend;
import com.pixelmc.wenzhouai.manager.WzDirectory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

final class GeminiBudgetChecks {
    static final String KEY = "synthetic-key-for-local-test";
    private static final UUID PLAYER = UUID.randomUUID();
    private static final long MINIMUM = MIN_OUTPUT * OUTPUT + 2000 * INPUT;

    static WzGeminiSettings.Config limits(int day, long month, long daily) {
        return new WzGeminiSettings.Config(true, "medium", day, month, daily, "trial");
    }

    private static WzGeminiBudget at(Path file, String instant) {
        return new WzGeminiBudget(file, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    static void run(Path root) throws Exception {
        settings(root.resolve("settings"));
        calendar(root.resolve("calendar.json"));
        admission(root.resolve("admission.json"));
        race(root.resolve("race.json"));
    }

    private static void settings(Path home) throws Exception {
        var settings = new WzGeminiSettings(home);
        var budget = new WzGeminiBudget(home.resolve("ledger.json"), Clock.systemUTC());
        var defaults = settings.config();
        check(
                !settings.available()
                        && defaults.level().equals("medium")
                        && defaults.cycleDay() == 1
                        && defaults.monthly() == 35_000_000_000L
                        && defaults.daily() == 500_000_000L,
                "Gemini defaults");
        var input = defaults.json();
        input.addProperty("enabled", true);
        expect(
                IllegalArgumentException.class,
                () -> settings.configure(input, budget::changeCycle));
        input.addProperty("key", KEY);
        for (String rejected : List.of("baseUrl", "model", "modelId")) {
            input.addProperty(rejected, "unsupported");
            expect(
                    IllegalArgumentException.class,
                    () -> settings.configure(input, budget::changeCycle));
            input.remove(rejected);
        }
        for (int day : List.of(0, 32)) {
            input.addProperty("billingCycleDay", day);
            expect(
                    IllegalArgumentException.class,
                    () -> settings.configure(input, budget::changeCycle));
        }
        input.addProperty("billingCycleDay", 31);
        input.addProperty("thinkingLevel", "max");
        expect(
                IllegalArgumentException.class,
                () -> settings.configure(input, budget::changeCycle));
        input.addProperty("thinkingLevel", "medium");
        var audit = home.resolve("audit.jsonl");
        var admin =
                new WzAdminBackend(
                        audit,
                        new WzDirectory(
                                request -> {
                                    throw new AssertionError(
                                            "Gemini configuration must not depend on DeepSeek quota reads");
                                }),
                        new WzAdminBackend.Data() {
                            public JsonObject settings(String operation, JsonObject form) {
                                check(
                                        operation.equals("gemini.configure")
                                                && Files.isRegularFile(audit),
                                        "Audit precedes changes");
                                var response = new JsonObject();
                                response.add(
                                        "gemini", settings.configure(form, budget::changeCycle));
                                return response;
                            }

                            public int sessionCount(UUID player) {
                                throw new AssertionError();
                            }

                            public JsonArray sessions(UUID player) {
                                throw new AssertionError();
                            }

                            public JsonObject thread(UUID player, String id) {
                                throw new AssertionError();
                            }

                            public JsonObject usage(UUID player, String id) {
                                throw new AssertionError();
                            }

                            public void accessChanged(UUID player) {
                                throw new AssertionError();
                            }
                        });
        var result = object(admin.request("gemini.configure", input, PLAYER), "gemini");
        check(
                Files.readString(audit).contains("gemini.configure")
                        && !Files.readString(audit).contains(KEY),
                "No key or configuration values in the operation audit");
        check(
                flag(result, "configured")
                        && !result.toString().contains(KEY)
                        && !result.has("key"),
                "No key in status");
        check(
                !Files.readString(home.resolve("gemini/credential.json")).contains(KEY)
                        && !WzGeminiSettings.savedStatus(home).toString().contains(KEY),
                "Encrypted at rest, safe offline status");
        expect(IllegalStateException.class, () -> settings.configure(input, budget::changeCycle));
        var restored = new WzGeminiSettings(home);
        check(
                restored.available()
                        && restored.authorizedKey(restored.config()).equals(KEY)
                        && restored.config().cycleDay() == 31,
                "Key and settings survive restart");
        for (String level : List.of("minimal", "low", "medium", "high", "xhigh")) {
            var update = restored.config().json();
            update.addProperty("thinkingLevel", level);
            restored.configure(update, budget::changeCycle);
            check(
                    restored.config().level().equals(level) && restored.available(),
                    "Level does not use DeepSeek mapping");
        }
        var before = restored.config();
        var remove = before.json();
        remove.addProperty("enabled", false);
        remove.addProperty("key", "");
        restored.configure(remove, budget::changeCycle);
        check(
                !restored.available()
                        && restored.authorizedKey(before).isEmpty()
                        && !new WzGeminiSettings(home).available(),
                "Disable and remove");
        check(
                !new WzGeminiSettings("").available() && new WzGeminiSettings(KEY).available(),
                "Independent trial");
    }

    private static void calendar(Path file) throws Exception {
        for (int day = 1; day <= 31; day++) {
            var expected = LocalDate.of(2025, 2, Math.min(day, 28));
            check(
                    start(LocalDate.of(2025, 2, 28), day).equals(expected),
                    "February boundary " + day);
        }
        for (int day = 29; day <= 31; day++) {
            check(
                    start(LocalDate.of(2024, 2, 29), day).equals(LocalDate.of(2024, 2, 29)),
                    "Leap month " + day);
            check(
                    start(LocalDate.of(2024, 3, 1), day).equals(LocalDate.of(2024, 2, 29)),
                    "Previous month " + day);
        }
        check(
                start(LocalDate.of(2026, 1, 1), 31).equals(LocalDate.of(2025, 12, 31)),
                "Year rollover");
        var ledger = at(file, "2025-02-25T15:59:59Z");
        var config = limits(1, 1_000_000_000L, 300_000_000L);
        var first = ledger.reserve(PLAYER, config, 2000);
        ledger.settle(first.id(), 3456);
        var later = ledger.reserve(PLAYER, config, 2000);
        long hold = number(ledger.summary(1), "pendingNanoUsd");
        ledger.changeCycle(31);
        var changed = ledger.summary(31);
        check(
                number(changed, "spentNanoUsd") == 3456
                        && number(changed, "pendingNanoUsd") == hold
                        && string(changed, "cycleEnd").equals("2025-02-28"),
                "Changing day preserves spent and held");
        var nextDay = at(file, "2025-02-25T16:00:00Z");
        nextDay.summary(31);
        check(
                "2025-02-26".equals(string(read(file), "day"))
                        && object(read(file), "dailySpent").size() == 0,
                "Status alone persists a day boundary");
        var current = nextDay.reserve(PLAYER, limits(31, 1_000_000_000L, MINIMUM), 2000);
        check(
                current.outputTokens() == MIN_OUTPUT,
                "Midnight in Shanghai releases daily room only");
        nextDay.settle(later.id(), 5000);
        nextDay.settle(current.id(), 2500);
        check(
                number(nextDay.summary(31), "spentNanoUsd") == 10956
                        && number(object(read(file), "dailySpent"), PLAYER.toString()) == 2500,
                "Late reply charged to original day");
        var last = nextDay.reserve(PLAYER, limits(31, 1_000_000_000L, 300_000_000L), 2000);
        var rollover = at(file, "2025-02-27T16:00:00Z");
        expect(Refused.class, () -> rollover.reserve(PLAYER, limits(31, 0, 0), 2000));
        check(
                "2025-02-28".equals(string(read(file), "cycle"))
                        && number(read(file), "spent") == 0
                        && object(read(file), "pending").size() == 0,
                "Refusal persists natural cycle rollover");
        var fresh = rollover.reserve(PLAYER, limits(31, 1_000_000_000L, 300_000_000L), 2000);
        rollover.settle(last.id(), 9000);
        rollover.settle(fresh.id(), 42);
        check(
                number(rollover.summary(31), "spentNanoUsd") == 42
                        && string(rollover.summary(31), "cycleEnd").equals("2025-03-31"),
                "No old cycle charge in March");
    }

    private static void admission(Path file) throws Exception {
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        var config = limits(1, 1_000_000_000L, MINIMUM + 100 * OUTPUT + 1);
        var hold = ledger.reserve(PLAYER, config, 2000);
        check(
                hold.outputTokens() == 1124
                        && number(ledger.summary(1), "pendingNanoUsd") == MINIMUM + 100 * OUTPUT,
                "Shrink and round down without falsely rejecting");
        check(
                expect(Refused.class, () -> ledger.reserve(PLAYER, config, 1))
                        .getMessage()
                        .contains("今日个人"),
                "Individual limit");
        ledger.settle(hold.id(), 0);
        check(
                expect(Refused.class, () -> ledger.reserve(PLAYER, config, 20_000))
                        .getMessage()
                        .contains("上下文过大"),
                "Context limit");
        check(
                expect(Refused.class, () -> ledger.reserve(PLAYER, limits(1, 0, 100_000_000), 1))
                        .getMessage()
                        .contains("全服本期"),
                "Server limit");
        check(number(ledger.summary(1), "pendingNanoUsd") == 0, "No holds on refusal");
        var damaged = read(file);
        damaged.addProperty("cycleDay", 0);
        write(file, damaged);
        expect(IllegalStateException.class, () -> ledger.reserve(PLAYER, config, 2000));
        damaged.addProperty("cycleDay", 1);
        damaged.addProperty("end", "2000-01-01");
        write(file, damaged);
        expect(IllegalStateException.class, () -> ledger.summary(1));
        Files.writeString(file, "{}");
        expect(IllegalStateException.class, () -> ledger.reserve(PLAYER, config, 2000));
    }

    private static void race(Path file) throws Exception {
        long total = 3 * (MAX_OUTPUT * OUTPUT + 2000 * INPUT);
        var config = limits(1, total, total);
        var pool = Executors.newFixedThreadPool(12);
        var gate = new CountDownLatch(1);
        var ledger = new WzGeminiBudget(file, Clock.systemUTC());
        try {
            var calls = new ArrayList<Future<Reservation>>();
            for (int i = 0; i < 24; i++)
                calls.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return new WzGeminiBudget(file, Clock.systemUTC())
                                                .reserve(UUID.randomUUID(), config, 2000);
                                    } catch (Refused denied) {
                                        return null;
                                    }
                                }));
            gate.countDown();
            var admitted = new ArrayList<Reservation>();
            for (var call : calls) {
                var hold = call.get(10, TimeUnit.SECONDS);
                if (hold != null) admitted.add(hold);
            }
            check(
                    admitted.size() == 3 && number(ledger.summary(1), "pendingNanoUsd") == total,
                    "Cross-instance atomic admission");
            var callbacks = new ArrayList<Future<?>>();
            for (var hold : admitted)
                for (int i = 0; i < 8; i++)
                    callbacks.add(
                            pool.submit(
                                    () -> {
                                        var another = new WzGeminiBudget(file, Clock.systemUTC());
                                        another.changeCycle(15);
                                        another.settle(hold.id(), 123);
                                    }));
            for (var callback : callbacks) callback.get(10, TimeUnit.SECONDS);
            var summary = ledger.summary(15);
            check(
                    number(summary, "spentNanoUsd") == 369
                            && number(summary, "pendingNanoUsd") == 0,
                    "Concurrent duplicate callbacks settle each operation exactly once");
        } finally {
            pool.shutdownNow();
        }
    }
}
