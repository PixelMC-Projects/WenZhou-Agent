/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.client;

import static com.pixelmc.wenzhouai.service.WenzhouChecks.*;
import java.util.List;

public final class ClientModelChecks {
    public static void run() {
        var data =
                json(
                        """
                {"managedOnly":true,"model":"gemini-api","models":[{"id":"terra-api"},{"id":"gemini-api","label":"Gemini Helium"}]}
                """);
        var selected = WzModelPicker.State.from(data);
        check(
                selected.gemini()
                        && !selected.chatGpt()
                        && !selected.terra()
                        && !selected.showEffort()
                        && "gemini-api".equals(selected.snapshot())
                        && !selected.accepts("gemini-api", "high"),
                "No owner controls on Gemini");
        data.getAsJsonArray("models").get(1).getAsJsonObject().addProperty("enabled", false);
        var disabled = WzModelPicker.State.from(data);
        check(
                disabled.gemini()
                        && disabled.selected().label().contains("已停用")
                        && disabled.snapshot().equals("gemini-api"),
                "A disabled Gemini selection cannot silently change provider");
        var turn = new WzConversation.Turn("question");
        turn.modelSelection = "gemini-api";
        for (String provider :
                List.of("deepseek", "chatgpt_plan", "openai_api", "gemini_api", "unknown")) {
            var receipt =
                    json(
                            "{\"hit\":1,\"miss\":2,\"output\":3,\"reasoning\":1,\"nanoYuan\":7000000}");
            receipt.addProperty("billing", provider);
            receipt.addProperty("id", provider);
            receipt.addProperty("nanoUsd", provider.equals("gemini_api") ? 320000000 : 150000000);
            turn.receipts.add(receipt);
        }
        var cache = new WzUsage.Cache();
        var turns = List.of(turn);
        var gemini = cache.get(turns, "gemini-api");
        check(
                "$0.3200".equals(gemini.cost())
                        && gemini.costLabel().contains("Gemini")
                        && gemini.rows().stream().anyMatch(r -> r.label().contains("未识别")),
                "Gemini currency and unknown source");
        check(
                "$0.1500".equals(cache.get(turns, "terra-api").cost()),
                "Terra total independent of Gemini");
        var ds = cache.get(turns, "deepseek");
        check(
                "¥0.007".equals(ds.cost())
                        && ds.rows().stream().filter(r -> r.label().contains("美元")).count() == 2,
                "Unknown, Terra, ChatGPT and Gemini excluded from CNY");
    }
}
