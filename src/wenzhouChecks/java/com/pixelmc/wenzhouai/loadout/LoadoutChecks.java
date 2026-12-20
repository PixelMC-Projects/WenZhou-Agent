/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.loadout;

import static com.pixelmc.wenzhouai.loadout.WzLoadoutReader.*;
import static com.pixelmc.wenzhouai.service.WenzhouChecks.*;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class LoadoutChecks {
    private static final String TABLE =
            """
            // var SYNERGY_TABLE = [malformed]
            var BRIDGE = 'SYNERGY_TABLE = [ ]' // decoy
            var DEBUG = false
            /* const SYNERGY_TABLE = [] */
            var SYNERGY_TABLE = [
             {key:'fortune_bank',accessory:'meetyourfight:slicers_dice',food:'meetyourfight:velvet_fortune',
              color:'RED',name:'§a命运骰宴',effects:[['minecraft:luck',12,1],],},
             {key:"double",name:"双菜",accessory:['m:first','m:second'],food:['m:a','m:b'],color:'BLUE',
              spell:{school:{fire:0.2,ice:0.05}}},
             {key:'any',name:'任选',accessory:'m:second',food:['m:a','m:b'],color:null},
            ]
            throw new Error('parser must never execute this')
            """;
    private static final List<String> WORN = List.of("m:second", "meetyourfight:slicers_dice");

    private static Stomach stomach(List<String> blue) {
        return new Stomach(
                7,
                Map.of(
                        "RED", new Slots(List.of(), List.of("meetyourfight:velvet_fortune", "m:b")),
                        "BLUE", new Slots(List.of("m:b"), blue),
                        "YELLOW", new Slots(List.of(), List.of())));
    }

    private static JsonObject snapshotOf(
            Part<List<String>> curios, Stomach stomach, WzSynergyRules.Index rules) {
        return snapshot(
                new Hand("m:main", "手持物品"),
                new Hand("m:off", "副手"),
                curios,
                optional(true, () -> stomach),
                optional(true, () -> List.of(new Bonus("double", "双菜", "power", 0.15, 2))),
                rules);
    }

    public static void run(Path root, Path actual) throws Exception {
        var slots = Slots.from(List.of("m:apple", "m:pie", "m:apple"), List.of("m:apple"));
        check(
                slots.normal().equals(List.of("m:pie", "m:apple")) && slots.special().size() == 1,
                "Special slot subtracted by multiplicity");
        var index = WzSynergyRules.parse(TABLE);
        check(
                index.rules().size() == 3,
                "Comments, strings, numbers, nested arrays/objects and trailing commas");
        var stomach = stomach(List.of("m:a"));
        var read = snapshotOf(optional(true, () -> WORN), stomach, index);
        check(
                read.getAsJsonObject("personal").get("status").getAsString().equals("live")
                        && read.getAsJsonObject("mainHand").size() == 2
                        && read.getAsJsonObject("offHand").size() == 2,
                "Structured personal marker and whitelisted hands");
        var missing = read.getAsJsonArray("missingFood");
        check(
                missing.size() == 1
                        && missing.get(0)
                                .getAsJsonObject()
                                .get("color")
                                .getAsString()
                                .equals("BLUE")
                        && missing.get(0)
                                .getAsJsonObject()
                                .getAsJsonArray("requiredSpecial")
                                .toString()
                                .equals("[\"m:b\"]"),
                "Wrong color and ordinary slots excluded");
        var satisfied = read.getAsJsonArray("satisfied");
        check(
                satisfied.size() == 2
                        && satisfied.toString().contains("命运骰宴")
                        && satisfied.toString().contains("任选")
                        && read.toString().contains("20 tick"),
                "Potion-only and any color across special slots");
        check(
                read.getAsJsonArray("activeSynergies")
                        .get(0)
                        .getAsJsonObject()
                        .keySet()
                        .equals(
                                java.util.Set.of(
                                        "synergyKey",
                                        "synergyName",
                                        "attrKey",
                                        "operation",
                                        "amount")),
                "Only confirmed tracker fields");
        var complete =
                snapshotOf(
                        optional(true, () -> List.of("m:first", "m:second")),
                        stomach(List.of("m:a", "m:b")),
                        index);
        check(
                complete.getAsJsonArray("satisfied").size() == 2
                        && complete.getAsJsonArray("missingFood").isEmpty(),
                "Any accessory, every food, no duplicate matches");
        var unknown =
                snapshotOf(
                        optional(
                                true,
                                () -> {
                                    throw new NoSuchMethodException();
                                }),
                        stomach,
                        index);
        var empty = snapshotOf(optional(true, List::of), stomach, index);
        var absent =
                snapshotOf(
                        optional(
                                false,
                                () -> {
                                    throw new AssertionError("Optional mod required");
                                }),
                        stomach,
                        index);
        check(
                "unavailable".equals(unknown.get("curiosStatus").getAsString())
                        && unknown.get("partial").getAsBoolean()
                        && "mod_not_installed".equals(absent.get("curiosStatus").getAsString())
                        && "live".equals(empty.get("curiosStatus").getAsString())
                        && !empty.has("partial"),
                "Missing vs failed vs truly empty Curios");
        var huge =
                snapshotOf(
                        optional(true, () -> Collections.nCopies(500, "模组:料理\"\\🍜")),
                        stomach,
                        index);
        check(
                huge.toString().getBytes(StandardCharsets.UTF_8).length <= 4096
                        && huge.get("truncated").getAsBoolean()
                        && !read.has("truncated")
                        && huge.getAsJsonObject("personal")
                                .get("status")
                                .getAsString()
                                .equals("live"),
                "4 KiB UTF-8 plus flag and marker");
        var many = new StringBuilder("var SYNERGY_TABLE=[");
        for (int i = 0; i < 10; i++)
            many.append("{key:'s")
                    .append(i)
                    .append("',name:'x',accessory:'m:second',food:'m:c',color:'RED'},");
        var limited =
                snapshotOf(
                        optional(true, () -> WORN),
                        stomach,
                        WzSynergyRules.parse(many.append(']').toString()));
        check(
                limited.getAsJsonArray("missingFood").size() == 8
                        && limited.get("truncated").getAsBoolean(),
                "Limit hints to eight");
        var rules = new WzSynergyRules();
        try {
            rules.reload(root).get(5, TimeUnit.SECONDS);
            check(rules.snapshot().status().equals("absent"), "Missing script");
            Path file = root.resolve(WzSynergyRules.SCRIPT);
            Files.createDirectories(file.getParent());
            Files.writeString(file, TABLE);
            rules.reload(root).get(5, TimeUnit.SECONDS);
            var previous = rules.snapshot();
            check(previous.rules().size() == 3, "Async load");
            java.util.concurrent.CompletableFuture<Void> pending;
            synchronized (rules) {
                pending = rules.reload(root);
                Files.writeString(file, TABLE.replace("§a命运骰宴", "新规则"));
                check(
                        pending == rules.reload(root) && rules.snapshot() == previous,
                        "Overlapping reloads retain one snapshot until the latest read completes");
            }
            pending.get(5, TimeUnit.SECONDS);
            check(
                    previous.rules().get(0).name().endsWith("命运骰宴")
                            && rules.snapshot().rules().get(0).name().equals("新规则"),
                    "Published a different complete immutable snapshot");
            Files.writeString(file.resolveSibling("backup.js"), TABLE);
            for (String invalid :
                    List.of(
                            TABLE.replace("'双菜'", "run()").replace("\"双菜\"", "run()"),
                            TABLE.replace("false", "doSomething()"),
                            TABLE.replace("0.2", "1+2"),
                            TABLE.replace("color:null", "color:'WHITE'"),
                            "var SYNERGY_TABLE = [].map(x=>x)",
                            "var SYNERGY_TABLE = []\n|| calculate()",
                            "var SYNERGY_TABLE = []\n.map(x=>x)",
                            "/* unterminated",
                            "var SYNERGY_TABLE = [" + "[".repeat(100))) {
                Files.writeString(file, invalid);
                rules.reload(root).get(5, TimeUnit.SECONDS);
                check(
                        rules.snapshot().status().equals("unavailable")
                                && rules.snapshot().rules().isEmpty(),
                        "Unsupported expression or damaged file clears stale rules");
            }
            Files.writeString(file, TABLE + " ".repeat(512 * 1024));
            rules.reload(root).get(5, TimeUnit.SECONDS);
            check(rules.snapshot().status().equals("unavailable"), "Oversized script fails closed");
            Files.delete(file);
            rules.reload(root).get(5, TimeUnit.SECONDS);
            check(rules.snapshot().status().equals("absent"), "Never reads backup");
            if (actual != null) {
                rules.reload(actual).get(5, TimeUnit.SECONDS);
                var live = rules.snapshot();
                check(
                        live.rules().size() == 60
                                && live.rules().stream()
                                        .anyMatch(
                                                rule ->
                                                        rule.key().equals("fortune_bank")
                                                                && rule.name().contains("命运骰宴")
                                                                && rule.color().equals("RED"))
                                && live.rules().stream()
                                        .anyMatch(
                                                rule ->
                                                        rule.key().equals("naga_feast")
                                                                && rule.accessories().size() == 2),
                        "Beta 2.8.0 live literal table");
                System.out.println(
                        "Beta 2.8.0 read-only fixture: " + live.rules().size() + " rules");
            }
        } finally {
            rules.stop();
        }
        check(rules.snapshot().rules().isEmpty(), "Server stop discards index");
    }
}
