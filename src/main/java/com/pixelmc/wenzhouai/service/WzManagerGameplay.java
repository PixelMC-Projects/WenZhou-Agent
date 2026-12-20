package com.pixelmc.wenzhouai.service;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

final class WzManagerGameplay {
    static final Set<String> TOOLS =
            Set.of(
                    "player_loadout",
                    "food_book_stats",
                    "event_outputs",
                    "structure_generation",
                    "structure_chests",
                    "chest_sources",
                    "trade_offers",
                    "merchant_offers",
                    "quest_search",
                    "quest_detail",
                    "quest_rewards",
                    "shop_balance",
                    "shop_categories",
                    "shop_entries",
                    "shop_detail",
                    "shop_quote",
                    "shop_item");

    static CompletableFuture<JsonObject> read(
            UUID sender, String kind, String target, int page, String options) {
        var args = new JsonObject();
        if ("player_loadout".equals(kind)) {
            if (!"*".equals(target) || page != 1 || !options.isEmpty())
                return CompletableFuture.completedFuture(
                        WenzhouReadTools.message("invalid_request", "配装查询不接受参数。"));
        } else {
            args.addProperty("target", target);
            args.addProperty("page", page);
            if (options.equals("@global")) args.addProperty("view", "global");
            else if (options.startsWith("{")) {
                var opts = JsonParser.parseString(options).getAsJsonObject();
                for (String k : List.of("view", "quantity"))
                    if (opts.has(k)) args.add(k, opts.get(k));
            }
        }
        try {
            if ("player_loadout".equals(kind) && !supportsLoadout())
                return CompletableFuture.completedFuture(
                        WenzhouReadTools.message("unsupported", "当前 Manager 不支持配装查询。"));
            return com.pixelmc.pixelmcmanager.api.PlayerGameplayApi.request(
                            sender, kind, args.toString())
                    .thenApply(s -> JsonParser.parseString(s).getAsJsonObject());
        } catch (LinkageError | RuntimeException old) {
            return CompletableFuture.completedFuture(
                    WenzhouReadTools.message("unavailable", "当前服务端 Manager 尚未提供 gameplay.read。"));
        }
    }

    private static boolean supportsLoadout() {
        if (com.pixelmc.pixelmcmanager.api.PlayerGameplayApi.protocolVersion() != 1) return false;
        var descriptor =
                JsonParser.parseString(
                                com.pixelmc.pixelmcmanager.api.PlayerGameplayApi.descriptor())
                        .getAsJsonObject();
        for (var entry : descriptor.getAsJsonArray("capabilities")) {
            var cap = entry.getAsJsonObject();
            if ("gameplay.read".equals(WzData.string(cap, "id"))
                    && WzData.number(cap, "version") == 1
                    && "self".equals(WzData.string(cap, "audience"))
                    && cap.has("actions")
                    && cap.getAsJsonArray("actions").contains(new JsonPrimitive("player_loadout")))
                return true;
        }
        return false;
    }

    private WzManagerGameplay() {}
}
