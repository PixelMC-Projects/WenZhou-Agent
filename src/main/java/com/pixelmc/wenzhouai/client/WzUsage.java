/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

record WzUsage(
        String title,
        String cost,
        String note,
        List<Row> rows,
        String displayCost,
        String costLabel) {
    private static String group(String id) {
        return switch (id) {
            case WzModelPicker.TERRA -> "openai_api";
            case WzModelPicker.GEMINI -> "gemini_api";
            default -> "personal";
        };
    }

    /** Turns and their receipts are append-only until the selected conversation changes. */
    static final class Cache {
        private record Stamp(
                WzConversation.Turn turn, int receiptCount, boolean answered, boolean missing) {
            boolean matches(WzConversation.Turn current) {
                return turn == current
                        && receiptCount == current.receipts.size()
                        && answered == (current.reply != null)
                        && missing == current.usageMissing;
            }
        }

        private List<Stamp> stamps = List.of();
        private WzUsage usage;
        private String selected;

        WzUsage get(List<WzConversation.Turn> turns, String selection) {
            if (selection.equals(selected) && turns.size() == stamps.size()) {
                int index = 0;
                while (index < turns.size() && stamps.get(index).matches(turns.get(index))) index++;
                if (index == turns.size()) return usage;
            }
            stamps =
                    turns.stream()
                            .map(
                                    turn ->
                                            new Stamp(
                                                    turn,
                                                    turn.receipts.size(),
                                                    turn.reply != null,
                                                    turn.usageMissing))
                            .toList();
            selected = selection;
            usage = from(turns, selection);
            return usage;
        }

        void clear() {
            stamps = List.of();
            usage = null;
            selected = null;
        }
    }

    record Row(String label, String value) {}

    static WzUsage from(List<WzConversation.Turn> turns, String selection) {
        String source = group(selection);
        boolean dollars = !"personal".equals(source);
        long hit = 0, miss = 0, output = 0, reasoning = 0, nano = 0;
        int planReports = 0, deepSeekReports = 0;
        boolean missing = false, known = false;
        int unknown = 0;
        var otherCosts = new java.util.LinkedHashMap<String, Long>();
        Set<String> seen = new HashSet<>();
        for (WzConversation.Turn turn : turns) {
            if (group(turn.modelSelection.split("/", 2)[0]).equals(source))
                missing |= turn.usageMissing || turn.reply != null && turn.receipts.isEmpty();
            for (JsonElement item : turn.receipts) {
                if (!item.isJsonObject()) continue;
                JsonObject receipt = item.getAsJsonObject();
                String billing = WzConversation.str(receipt, "billing");
                String id = WzConversation.str(receipt, "id");
                if (id.isEmpty() || !seen.add(id)) continue;
                String bucket =
                        switch (billing) {
                            case "deepseek", "chatgpt_plan" -> "personal";
                            case "openai_api", "gemini_api" -> billing;
                            default -> "";
                        };
                if (bucket.isEmpty()) {
                    unknown++;
                    missing = true;
                    continue;
                }
                if (!source.equals(bucket)) {
                    if (!"personal".equals(bucket))
                        otherCosts.merge(
                                bucket,
                                WzConversation.number(receipt, "nanoUsd", -1),
                                (a, b) -> a < 0 || b < 0 ? -1L : a + b);
                    continue;
                }
                long h = WzConversation.number(receipt, "hit", -1);
                long m = WzConversation.number(receipt, "miss", -1);
                long o = WzConversation.number(receipt, "output", -1);
                if (h < 0 || m < 0 || o < 0) {
                    missing = true;
                    continue;
                }
                known = true;
                hit += h;
                miss += m;
                output += o;
                long r = WzConversation.number(receipt, "reasoning", -1);
                reasoning = reasoning < 0 || r < 0 ? -1 : reasoning + r;
                missing |= r < 0;
                if ("chatgpt_plan".equals(billing)) {
                    planReports++;
                } else {
                    if ("deepseek".equals(billing)) deepSeekReports++;
                    long n = WzConversation.number(receipt, dollars ? "nanoUsd" : "nanoYuan", -1);
                    missing |= n < 0;
                    nano = nano < 0 || n < 0 ? -1 : nano + n;
                }
            }
        }
        boolean unavailable = missing && !known;
        NumberFormat numbers = NumberFormat.getIntegerInstance(Locale.SIMPLIFIED_CHINESE);
        NumberFormat money = NumberFormat.getNumberInstance(Locale.SIMPLIFIED_CHINESE);
        money.setMinimumFractionDigits(dollars ? 4 : 3);
        money.setMaximumFractionDigits(dollars ? 4 : 3);
        money.setRoundingMode(java.math.RoundingMode.HALF_UP);
        boolean planOnly = planReports > 0 && deepSeekReports == 0;
        boolean mixed = planReports > 0 && deepSeekReports > 0;
        String cost =
                planOnly
                        ? "ChatGPT 套餐"
                        : unavailable || nano < 0
                                ? "—"
                                : (dollars ? "$" : "¥") + money.format(BigDecimal.valueOf(nano, 9));
        String costRow =
                planOnly ? "计费来源" : mixed ? "DeepSeek 累计费用" : dollars ? usdLabel(source) : "累计费用";
        NumberFormat percent = NumberFormat.getPercentInstance(Locale.SIMPLIFIED_CHINESE);
        percent.setMaximumFractionDigits(1);
        String note = !missing ? "" : unavailable ? "用量未记录" : "仅含已记录用量";
        if (mixed) note = "套餐 " + numbers.format(planReports) + " 次" + (missing ? " · 用量不全" : "");
        var rows =
                new ArrayList<>(
                        List.of(
                                new Row("未命中输入", unavailable ? "—" : numbers.format(miss)),
                                new Row("命中输入", unavailable ? "—" : numbers.format(hit)),
                                new Row("输出", unavailable ? "—" : numbers.format(output)),
                                new Row(
                                        "其中思考",
                                        unavailable || reasoning < 0
                                                ? "—"
                                                : numbers.format(reasoning)),
                                new Row(
                                        "缓存命中率",
                                        hit + miss == 0
                                                ? "—"
                                                : percent.format((double) hit / (hit + miss))),
                                new Row(costRow, cost)));
        money.setMinimumFractionDigits(4);
        money.setMaximumFractionDigits(4);
        otherCosts.forEach(
                (provider, value) ->
                        rows.add(
                                new Row(
                                        usdLabel(provider),
                                        value < 0
                                                ? "—"
                                                : "$"
                                                        + money.format(
                                                                BigDecimal.valueOf(value, 9)))));
        if (unknown > 0) rows.add(new Row("未识别计费来源", numbers.format(unknown)));
        String title =
                otherCosts.isEmpty() || planOnly
                        ? "本对话用量"
                        : providerName(source) + " 用量";
        return new WzUsage(
                title,
                cost,
                note,
                List.copyOf(rows),
                missing ? cost + " *" : cost,
                planOnly ? "本对话用量计入 ChatGPT 套餐" : "本对话" + costRow + " " + cost);
    }

    private static String providerName(String source) {
        return switch (source) {
            case "gemini_api" -> "Gemini";
            case "openai_api" -> "Terra";
            default -> "DeepSeek";
        };
    }

    private static String usdLabel(String source) {
        return providerName(source) + " 累计费用（美元）";
    }
}
