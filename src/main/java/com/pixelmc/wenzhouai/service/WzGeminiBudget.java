package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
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

    private static LocalDate monday(LocalDate day) {
        return day.with(DayOfWeek.MONDAY);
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
        if (!(state.get("pending") instanceof JsonObject pending)) {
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
        if (state.has("dailySpent")) {
            // v1 kept only the last day's attribution. The full server balance stays intact.
            if (state.has("weeklySpent")
                    || state.has("monthlySpent")
                    || !(state.get("dailySpent") instanceof JsonObject daily))
                throw new IllegalStateException("Gemini 账本版本冲突");
            state.add("weeklySpent", daily.deepCopy());
            state.add("monthlySpent", daily);
        }
        for (String key : new String[] {"weeklySpent", "monthlySpent"}) {
            if (!(state.get(key) instanceof JsonObject balances))
                throw new IllegalStateException("Gemini 个人账本不可用");
            for (String player : balances.keySet()) {
                UUID.fromString(player);
                amount(balances, player);
            }
        }
        for (var entry : pending.entrySet()) {
            UUID.fromString(entry.getKey());
            var hold = entry.getValue().getAsJsonObject();
            UUID.fromString(string(hold, "player"));
            var heldDay = LocalDate.parse(string(hold, "day"));
            var heldCycle = LocalDate.parse(string(hold, "cycle"));
            if (heldDay.isBefore(heldCycle)
                    || heldDay.isAfter(day)
                    || (heldDay.isBefore(cycle)
                            ? heldDay.isBefore(monday(day))
                            : !heldCycle.equals(cycle))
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
        boolean legacy = state.remove("dailySpent") != null;
        if (!first
                && !legacy
                && cycleDay == number(state, "cycleDay")
                && today.toString().equals(string(state, "day"))) return state;
        if (!first && today.isBefore(LocalDate.parse(string(state, "day"))))
            throw new IllegalStateException("Gemini 账本时间异常");
        if (first) state.add("pending", new JsonObject());
        if (first || !today.isBefore(LocalDate.parse(string(state, "end")))) {
            // Close under the policy in force at the boundary, even on a simultaneous edit.
            int previous = first ? cycleDay : (int) number(state, "cycleDay");
            state.addProperty("cycle", start(today, previous).toString());
            state.addProperty("spent", 0L);
            state.add("monthlySpent", new JsonObject());
        }
        var week = monday(today);
        if (first || LocalDate.parse(string(state, "day")).isBefore(week))
            state.add("weeklySpent", new JsonObject());
        state.addProperty("day", today.toString());
        // A pending call can still belong to this week after the billing cycle ends, or vice versa.
        var cycle = LocalDate.parse(string(state, "cycle"));
        var earliest = week.isBefore(cycle) ? week : cycle;
        state.getAsJsonObject("pending")
                .entrySet()
                .removeIf(
                        entry ->
                                LocalDate.parse(string(entry.getValue().getAsJsonObject(), "day"))
                                        .isBefore(earliest));
        // A policy change moves the next boundary, never the balance or pending reservations.
        state.addProperty("cycleDay", cycleDay);
        state.addProperty("end", next(today, cycleDay).toString());
        // A read or a denied request can be the first operation across a midnight boundary.
        if (!first) write(file, state);
        return state;
    }

    private static long pending(JsonObject state, String player, LocalDate since) {
        long sum = 0;
        for (var entry : state.getAsJsonObject("pending").entrySet()) {
            var row = entry.getValue().getAsJsonObject();
            if ((player == null || player.equals(string(row, "player")))
                    && !LocalDate.parse(string(row, "day")).isBefore(since))
                sum = Math.addExact(sum, amount(row, "reserved"));
        }
        return sum;
    }

    private static long spent(JsonObject players, String player) {
        return players.has(player) ? amount(players, player) : 0;
    }

    private static void charge(JsonObject players, String player, long actual) {
        players.addProperty(player, Math.addExact(spent(players, player), actual));
    }

    Reservation reserve(UUID player, WzGeminiSettings.Config config, long inputBound)
            throws Refused {
        if (inputBound <= 0) throw new IllegalArgumentException();
        synchronized (LOCK) {
            var state = current(load(), config.cycleDay());
            String id = player.toString();
            var cycle = LocalDate.parse(string(state, "cycle"));
            var week = monday(LocalDate.parse(string(state, "day")));
            long server =
                    config.serverMonthly()
                            - Math.addExact(amount(state, "spent"), pending(state, null, cycle));
            long monthly =
                    config.playerMonthly()
                            - Math.addExact(
                                    spent(state.getAsJsonObject("monthlySpent"), id),
                                    pending(state, id, cycle));
            long weekly =
                    config.weekly()
                            - Math.addExact(
                                    spent(state.getAsJsonObject("weeklySpent"), id),
                                    pending(state, id, week));
            long remaining = Math.min(server, Math.min(monthly, weekly));
            String scope = remaining == server ? "全服本期" : remaining == monthly ? "个人本月" : "个人本周";
            long minimum = MIN_OUTPUT * OUTPUT;
            if (remaining < minimum) {
                throw new Refused(scope + " Gemini 可用额度不足，请切换 DeepSeek。", false);
            }
            if (inputBound > (remaining - minimum) / INPUT) {
                long ceiling =
                        Math.min(
                                config.serverMonthly(),
                                Math.min(config.weekly(), config.playerMonthly()));
                boolean oversized = inputBound > (ceiling - minimum) / INPUT;
                throw new Refused(
                        oversized
                                ? "本次上下文过大，请新开话题。"
                                : scope + " Gemini 剩余额度不足以处理本次上下文，请新开话题或切换 DeepSeek。",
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
            String player = string(row, "player");
            if (string(state, "cycle").equals(string(row, "cycle"))) {
                state.addProperty("spent", Math.addExact(amount(state, "spent"), actual));
                charge(state.getAsJsonObject("monthlySpent"), player, actual);
            }
            if (!LocalDate.parse(string(row, "day"))
                    .isBefore(monday(LocalDate.parse(string(state, "day")))))
                charge(state.getAsJsonObject("weeklySpent"), player, actual);
            write(file, state);
        }
    }

    JsonObject summary(int cycleDay) {
        synchronized (LOCK) {
            var state = current(load(), cycleDay);
            var result = new JsonObject();
            result.addProperty("spentNanoUsd", amount(state, "spent"));
            result.addProperty(
                    "pendingNanoUsd",
                    pending(state, null, LocalDate.parse(string(state, "cycle"))));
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
