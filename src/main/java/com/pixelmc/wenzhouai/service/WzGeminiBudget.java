package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;

/** Local, single-server ledger. Reopen under the same lock even for late callbacks after a restart. */
final class WzGeminiBudget {
    private static final Object LOCK = new Object();
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final int MAX_OUTPUT = 8192;
    static final int MIN_OUTPUT = 1024;
    static final long INPUT = 1500, CACHED = 75, OUTPUT = 7500;
    private final Path file;
    private final Clock clock;

    record Reservation(UUID id, int outputTokens) {}

    static final class Refused extends Exception {
        final boolean context;

        Refused(String message, boolean context) {
            super(message);
            this.context = context;
        }
    }

    WzGeminiBudget(Path file, Clock clock) {
        this.file = file;
        this.clock = clock.withZone(ZONE);
    }

    static LocalDate boundary(YearMonth month, int day) {
        return month.atDay(Math.min(day, month.lengthOfMonth()));
    }

    static LocalDate start(LocalDate today, int day) {
        YearMonth month = YearMonth.from(today);
        var current = boundary(month, day);
        return today.isBefore(current) ? boundary(month.minusMonths(1), day) : current;
    }

    private static LocalDate next(LocalDate today, int day) {
        return boundary(YearMonth.from(start(today, day)).plusMonths(1), day);
    }

    private static long amount(JsonObject row, String key) {
        var v = row.get(key);
        if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
            long n = v.getAsBigDecimal().longValueExact();
            if (n >= 0) return n;
        }
        throw new IllegalStateException("Gemini 账本金额异常");
    }

    private JsonObject load() {
        var state = read(file);
        if (state.size() == 0 && java.nio.file.Files.notExists(file)) return state;
        if (!(state.get("pending") instanceof JsonObject pending)
                || !(state.get("dailySpent") instanceof JsonObject daily)) {
            throw new IllegalStateException("Gemini 账本不可用");
        }
        long policy = amount(state, "cycleDay");
        var cycle = LocalDate.parse(string(state, "cycle"));
        var day = LocalDate.parse(string(state, "day"));
        if (policy < 1
                || policy > 31
                || cycle.isAfter(day)
                || !next(day, (int) policy).toString().equals(string(state, "end"))) {
            throw new IllegalStateException("Gemini 账期无效");
        }
        amount(state, "spent");
        for (String player : daily.keySet()) {
            UUID.fromString(player);
            amount(daily, player);
        }
        for (var entry : pending.entrySet()) {
            UUID.fromString(entry.getKey());
            var hold = entry.getValue().getAsJsonObject();
            UUID.fromString(string(hold, "player"));
            var heldDay = LocalDate.parse(string(hold, "day"));
            if (!cycle.toString().equals(string(hold, "cycle"))
                    || heldDay.isBefore(cycle)
                    || heldDay.isAfter(day)
                    || amount(hold, "reserved") == 0) {
                throw new IllegalStateException("Gemini 预留记录异常");
            }
        }
        return state;
    }

    private JsonObject current(JsonObject state, int cycleDay) {
        if (cycleDay < 1 || cycleDay > 31) throw new IllegalArgumentException();
        LocalDate today = LocalDate.now(clock);
        boolean first = state.size() == 0;
        if (!first
                && cycleDay == number(state, "cycleDay")
                && today.toString().equals(string(state, "day"))) return state;
        if (!first && today.isBefore(LocalDate.parse(string(state, "day"))))
            throw new IllegalStateException("Gemini 账本时间异常");
        if (first || !today.isBefore(LocalDate.parse(string(state, "end")))) {
            state.addProperty("cycle", start(today, cycleDay).toString());
            state.addProperty("spent", 0L);
            // Late replies for expired windows must never debit a new window.
            state.add("pending", new JsonObject());
        }
        if (!today.toString().equals(string(state, "day"))) {
            state.addProperty("day", today.toString());
            state.add("dailySpent", new JsonObject());
        }
        // A policy change moves the next boundary, never the balance or pending reservations.
        state.addProperty("cycleDay", cycleDay);
        state.addProperty("end", next(today, cycleDay).toString());
        // A read or a denied request can be the first operation across a midnight boundary.
        if (!first) write(file, state);
        return state;
    }

    private static long pending(JsonObject state, String player) {
        long sum = 0;
        for (var entry : state.getAsJsonObject("pending").entrySet()) {
            var row = entry.getValue().getAsJsonObject();
            if (player == null
                    || (player.equals(string(row, "player"))
                            && string(state, "day").equals(string(row, "day"))))
                sum = Math.addExact(sum, amount(row, "reserved"));
        }
        return sum;
    }

    private static long daily(JsonObject state, String player) {
        var players = state.getAsJsonObject("dailySpent");
        return players.has(player) ? amount(players, player) : 0;
    }

    Reservation reserve(UUID player, WzGeminiSettings.Config config, long inputBound)
            throws Refused {
        if (inputBound <= 0) throw new IllegalArgumentException();
        synchronized (LOCK) {
            var state = current(load(), config.cycleDay());
            String id = player.toString();
            long monthly =
                    config.monthly() - Math.addExact(amount(state, "spent"), pending(state, null));
            long daily = config.daily() - Math.addExact(daily(state, id), pending(state, id));
            long remaining = Math.min(monthly, daily);
            long minimum = MIN_OUTPUT * OUTPUT;
            if (remaining < minimum) {
                throw new Refused(
                        (monthly <= daily ? "全服本期" : "今日个人") + " Gemini 可用额度不足，请切换 DeepSeek。",
                        false);
            }
            if (inputBound > (remaining - minimum) / INPUT) {
                boolean oversized =
                        inputBound > (Math.min(config.daily(), config.monthly()) - minimum) / INPUT;
                throw new Refused(
                        oversized
                                ? "本次上下文过大，请新开话题。"
                                : (monthly <= daily ? "全服本期" : "今日个人")
                                        + " Gemini 剩余额度不足以处理本次上下文，请新开话题或切换 DeepSeek。",
                        true);
            }
            long input = inputBound * INPUT;
            int tokens = (int) Math.min(MAX_OUTPUT, (remaining - input) / OUTPUT);
            UUID operation = UUID.randomUUID();
            var row = new JsonObject();
            row.addProperty("player", id);
            row.add("day", state.get("day"));
            row.add("cycle", state.get("cycle"));
            row.addProperty("createdAt", clock.millis());
            row.addProperty("reserved", input + tokens * OUTPUT);
            state.getAsJsonObject("pending").add(operation.toString(), row);
            write(file, state);
            return new Reservation(operation, tokens);
        }
    }

    // A missing operation was already settled, released, or belongs to an expired cycle.
    void settle(UUID operation, long actual) {
        if (actual < 0) throw new IllegalArgumentException();
        synchronized (LOCK) {
            var state = load();
            if (state.size() == 0) throw new IllegalStateException("Gemini 预留记录缺失");
            current(state, (int) number(state, "cycleDay"));
            var entry = state.getAsJsonObject("pending").remove(operation.toString());
            if (entry == null) return;
            var row = entry.getAsJsonObject();
            state.addProperty("spent", Math.addExact(amount(state, "spent"), actual));
            if (string(state, "day").equals(string(row, "day"))) {
                String player = string(row, "player");
                state.getAsJsonObject("dailySpent")
                        .addProperty(player, Math.addExact(daily(state, player), actual));
            }
            write(file, state);
        }
    }

    JsonObject summary(int cycleDay) {
        synchronized (LOCK) {
            var state = current(load(), cycleDay);
            var result = new JsonObject();
            result.addProperty("spentNanoUsd", amount(state, "spent"));
            result.addProperty("pendingNanoUsd", pending(state, null));
            result.add("cycleEnd", state.get("end"));
            return result;
        }
    }

    void changeCycle(int day) {
        synchronized (LOCK) {
            var state = load();
            if (state.size() == 0) write(file, current(state, day));
            else current(state, day);
        }
    }
}
