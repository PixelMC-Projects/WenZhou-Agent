package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

/** Helium has a fixed tariff and endpoint. Trial mode never opens a server credential. */
final class WzGeminiSettings {
    static final String MODEL = "gemini-helium";
    static final Set<String> LEVELS = Set.of("minimal", "low", "medium", "high", "xhigh");
    static final Config DEFAULTS =
            new Config(false, "medium", 1, 36_000_000_000L, 400_000_000L, 1_600_000_000L, "0");
    private static final Set<String> FIELDS =
            Set.of(
                    "enabled",
                    "thinkingLevel",
                    "billingCycleDay",
                    "monthlyBudgetNanoUsd",
                    "weeklyPlayerLimitNanoUsd",
                    "monthlyPlayerLimitNanoUsd",
                    "revision",
                    "key");
    private static final long MAX_AMOUNT = 9_007_199_254_740_991L;

    record Config(
            boolean enabled,
            String level,
            int cycleDay,
            long serverMonthly,
            long weekly,
            long playerMonthly,
            String revision) {
        Config {
            if (!LEVELS.contains(level)
                    || cycleDay < 1
                    || cycleDay > 31
                    || serverMonthly < 0
                    || serverMonthly > MAX_AMOUNT
                    || weekly < 0
                    || weekly > MAX_AMOUNT
                    || playerMonthly < 0
                    || playerMonthly > MAX_AMOUNT
                    || revision.isBlank()) throw new IllegalArgumentException("Gemini 思考等级或预算设置无效");
        }

        JsonObject json() {
            var result = new JsonObject();
            result.addProperty("enabled", enabled);
            result.addProperty("thinkingLevel", level);
            result.addProperty("billingCycleDay", cycleDay);
            result.addProperty("monthlyBudgetNanoUsd", serverMonthly);
            result.addProperty("weeklyPlayerLimitNanoUsd", weekly);
            result.addProperty("monthlyPlayerLimitNanoUsd", playerMonthly);
            result.addProperty("revision", revision);
            return result;
        }

        static Config parse(JsonObject input, String revision) {
            if (!FIELDS.containsAll(input.keySet())
                    || !input.has("enabled")
                    || !input.get("enabled").isJsonPrimitive()
                    || !input.getAsJsonPrimitive("enabled").isBoolean())
                throw new IllegalArgumentException("Gemini 设置参数无效");
            return new Config(
                    flag(input, "enabled"),
                    string(input, "thinkingLevel"),
                    (int) integer(input, "billingCycleDay", 31),
                    integer(input, "monthlyBudgetNanoUsd", MAX_AMOUNT),
                    integer(input, "weeklyPlayerLimitNanoUsd", MAX_AMOUNT),
                    integer(input, "monthlyPlayerLimitNanoUsd", MAX_AMOUNT),
                    revision);
        }

        private static long integer(JsonObject input, String name, long max) {
            var value = input.get(name);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                try {
                    long n = value.getAsBigDecimal().longValueExact();
                    if (n >= 0 && n <= max) return n;
                } catch (ArithmeticException invalid) {
                    // Reject fractional and overflowing values.
                }
            }
            throw new IllegalArgumentException("Gemini 预算或周期无效");
        }
    }

    private final WzCredential credential;
    private final String trialKey;
    private volatile Config config;

    WzGeminiSettings(Path directory) {
        Path home = directory.resolve("gemini");
        credential = new WzCredential(home);
        trialKey = "";
        config = stored(read(home.resolve("credential.json")));
    }

    WzGeminiSettings(String trialKey) {
        credential = null;
        this.trialKey =
                trialKey != null && trialKey.strip().matches("[A-Za-z0-9_-]{16,256}")
                        ? trialKey.strip()
                        : "";
        config =
                new Config(
                        !this.trialKey.isEmpty(),
                        DEFAULTS.level(),
                        DEFAULTS.cycleDay(),
                        DEFAULTS.serverMonthly(),
                        DEFAULTS.weekly(),
                        DEFAULTS.playerMonthly(),
                        "trial");
    }

    private static Config stored(JsonObject file) {
        if (file.size() == 0) return DEFAULTS;
        JsonObject settings = object(file, "settings");
        // Migrate only persisted v1 data. Stale admin clients cannot write a daily policy.
        if (settings.has("dailyPlayerLimitNanoUsd")
                && !settings.has("weeklyPlayerLimitNanoUsd")
                && !settings.has("monthlyPlayerLimitNanoUsd")) {
            long daily = Config.integer(settings, "dailyPlayerLimitNanoUsd", MAX_AMOUNT);
            long monthly = Config.integer(settings, "monthlyBudgetNanoUsd", MAX_AMOUNT);
            settings.remove("dailyPlayerLimitNanoUsd");
            if (daily == 500_000_000L && monthly == 35_000_000_000L)
                settings.addProperty("monthlyBudgetNanoUsd", DEFAULTS.serverMonthly());
            settings.addProperty("weeklyPlayerLimitNanoUsd", Math.min(daily, DEFAULTS.weekly()));
            settings.addProperty("monthlyPlayerLimitNanoUsd", DEFAULTS.playerMonthly());
        }
        return Config.parse(settings, string(settings, "revision"));
    }

    // Offline Manager status reads only public metadata, never decrypting either key.
    static JsonObject savedStatus(Path directory) {
        try {
            JsonObject file = read(directory.resolve("gemini/credential.json"));
            return status(
                    stored(file), !string(file, "ciphertext").isEmpty(), number(file, "updatedAt"));
        } catch (RuntimeException invalid) {
            return error("Gemini 配置暂不可用");
        }
    }

    private static JsonObject status(Config config, boolean configured, long updated) {
        JsonObject result = config.json();
        result.addProperty("configured", configured);
        result.addProperty("updatedAt", updated);
        return result;
    }

    Config config() {
        return config;
    }

    private String key() {
        return credential == null ? trialKey : credential.key();
    }

    synchronized boolean available() {
        return config.enabled() && !key().isEmpty();
    }

    synchronized String authorizedKey(Config snapshot) {
        if (!available() || !snapshot.revision().equals(config.revision())) return "";
        return key();
    }

    synchronized JsonObject status() {
        return status(config, !key().isEmpty(), credential == null ? 0 : credential.updatedAt());
    }

    synchronized JsonObject configure(
            JsonObject input, java.util.function.IntConsumer changeCycle) {
        if (credential == null) throw new IllegalStateException("单机试用不支持管理服务设置");
        if (!config.revision().equals(string(input, "revision")))
            throw new IllegalStateException("Gemini 设置已变更，请刷新后重试");
        Config next = Config.parse(input, UUID.randomUUID().toString());
        String secret = key();
        if (input.has("key")) {
            if (!input.get("key").isJsonPrimitive() || !input.getAsJsonPrimitive("key").isString())
                throw new IllegalArgumentException("Gemini 密钥格式无效");
            secret = string(input, "key").strip();
            if (!secret.isEmpty() && !secret.matches("[A-Za-z0-9_-]{16,256}"))
                throw new IllegalArgumentException("Gemini 密钥格式无效");
        }
        if (next.enabled() && secret.isEmpty())
            throw new IllegalArgumentException("启用 Gemini 前请先配置密钥");
        // Refuse a policy change before replacing the credentials if the ledger is unreadable.
        if (config.cycleDay() != next.cycleDay()) changeCycle.accept(next.cycleDay());
        try {
            credential.set(secret, next.json());
        } catch (RuntimeException failed) {
            if (config.cycleDay() != next.cycleDay()) changeCycle.accept(config.cycleDay());
            throw failed;
        }
        config = next;
        return status();
    }
}
