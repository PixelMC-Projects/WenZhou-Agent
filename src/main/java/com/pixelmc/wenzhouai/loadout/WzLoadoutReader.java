/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.loadout;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.registries.ForgeRegistries;

/** Shared by two mod jars in distinct packages. Caller authenticates the current player. */
public final class WzLoadoutReader {
    private static final WzSynergyRules RULES = new WzSynergyRules();
    private static final int MAX_BYTES = 4096;

    private WzLoadoutReader() {}

    public static void reload() {
        RULES.reload(FMLPaths.GAMEDIR.get());
    }

    public static void stop() {
        RULES.stop();
    }

    record Hand(String id, String name) {}

    record Slots(List<String> normal, List<String> special) {
        static Slots from(List<String> all, List<String> special) {
            var normal = new ArrayList<>(all);
            for (String id : special) if (!normal.remove(id)) throw new IllegalStateException();
            return new Slots(List.copyOf(normal), List.copyOf(special));
        }
    }

    record Stomach(int level, Map<String, Slots> colors) {}

    record Bonus(String key, String name, String attribute, double amount, int operation) {}

    record Part<T>(String status, T value) {}

    interface Read<T> {
        T get() throws ReflectiveOperationException;
    }

    static <T> Part<T> optional(boolean installed, Read<T> read) {
        if (!installed) return new Part<>("mod_not_installed", null);
        try {
            return new Part<>("live", Objects.requireNonNull(read.get()));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            return new Part<>("unavailable", null);
        }
    }

    public static JsonObject read(ServerPlayer player) {
        var server = player.getServer();
        if (server == null
                || !server.isSameThread()
                || player.hasDisconnected()
                || server.getPlayerList().getPlayer(player.getUUID()) != player)
            throw new IllegalStateException("Player loadout requires an active server connection");
        var mods = ModList.get();
        boolean stomach = mods.isLoaded("dimensional_stomach");
        return snapshot(
                hand(player.getMainHandItem()),
                hand(player.getOffhandItem()),
                optional(mods.isLoaded("curios"), () -> curios(player)),
                optional(stomach, () -> stomach(player)),
                optional(stomach, () -> bonuses(player.getUUID())),
                RULES.snapshot());
    }

    private static String id(ItemStack stack) {
        return Objects.requireNonNull(ForgeRegistries.ITEMS.getKey(stack.getItem())).toString();
    }

    private static Hand hand(ItemStack stack) {
        return stack.isEmpty() ? null : new Hand(id(stack), stack.getHoverName().getString());
    }

    private static List<String> curios(ServerPlayer player) throws ReflectiveOperationException {
        var api = Class.forName("top.theillusivec4.curios.api.CuriosApi");
        var capability =
                (LazyOptional<?>)
                        api.getMethod("getCuriosInventory", LivingEntity.class)
                                .invoke(null, player);
        var inventory = capability.resolve().orElseThrow();
        var type = Class.forName("top.theillusivec4.curios.api.type.capability.ICuriosItemHandler");
        IItemHandler slots = (IItemHandler) type.getMethod("getEquippedCurios").invoke(inventory);
        var ids = new ArrayList<String>();
        for (int i = 0; i < slots.getSlots(); i++) {
            var stack = slots.getStackInSlot(i);
            if (!stack.isEmpty()) ids.add(id(stack));
        }
        return List.copyOf(ids);
    }

    private static Stomach stomach(ServerPlayer player) throws ReflectiveOperationException {
        var capability = Class.forName("moe.ytonidc.dimensional_stomach.StomachCapability");
        Objects.requireNonNull(
                capability.getMethod("getSlotManager", Player.class).invoke(null, player));
        var api = Class.forName("dev.stomachbridge.StomachBridgeAPI");
        var contents = api.getMethod("getContentIds", Player.class, String.class);
        var special = api.getMethod("getSpecialContentIds", Player.class, String.class);
        var values = new LinkedHashMap<String, Slots>();
        for (String color : WzSynergyRules.COLORS)
            values.put(
                    color,
                    Slots.from(
                            strings(contents.invoke(null, player, color)),
                            strings(special.invoke(null, player, color))));
        return new Stomach(
                (int) api.getMethod("getLevel", Player.class).invoke(null, player), values);
    }

    private static List<String> strings(Object value) {
        return ((List<?>) value).stream().map(String.class::cast).toList();
    }

    private static List<Bonus> bonuses(UUID player) throws ReflectiveOperationException {
        var tracker = Class.forName("dev.stomachbridge.SynergyTracker");
        var entries = (List<?>) tracker.getMethod("snapshot", UUID.class).invoke(null, player);
        var result = new ArrayList<Bonus>();
        for (Object entry : entries) {
            var type = entry.getClass();
            double amount = type.getField("amount").getDouble(entry);
            if (!Double.isFinite(amount)) throw new IllegalStateException();
            result.add(
                    new Bonus(
                            (String) type.getField("synergyKey").get(entry),
                            (String) type.getField("synergyName").get(entry),
                            (String) type.getField("attrKey").get(entry),
                            amount,
                            type.getField("operation").getInt(entry)));
        }
        return result;
    }

    static JsonObject snapshot(
            Hand main,
            Hand off,
            Part<List<String>> curios,
            Part<Stomach> stomach,
            Part<List<Bonus>> tracker,
            WzSynergyRules.Index rules) {
        var body = new JsonObject();
        var personal = new JsonObject();
        personal.addProperty("status", "live");
        body.add("personal", personal);
        body.addProperty(
                "privacy_note", "仅用于回答本人。satisfied 表示满足脚本条件，20 tick 刷新；已生效属性以 activeSynergies 为准。");
        body.addProperty("status", "live");
        body.addProperty("curiosStatus", curios.status());
        body.addProperty("stomachStatus", stomach.status());
        body.addProperty("trackerStatus", tracker.status());
        body.addProperty("rulesStatus", rules.status());
        if (curios.value() == null
                || stomach.value() == null
                || tracker.value() == null
                || !"ready".equals(rules.status())) body.addProperty("partial", true);
        var out = new Bounded(body);
        out.hand("mainHand", main);
        out.hand("offHand", off);
        var equipped = array(body, "curios");
        var active = array(body, "activeSynergies");
        var satisfied = array(body, "satisfied");
        var missing = array(body, "missingFood");
        var colors = new JsonObject();
        if (stomach.value() != null) {
            body.addProperty("level", stomach.value().level());
            body.add("stomach", colors);
            for (String color : WzSynergyRules.COLORS) {
                var row = new JsonObject();
                array(row, "special");
                array(row, "normal");
                colors.add(color, row);
            }
        }
        out.start();
        if (curios.value() != null) out.ids(equipped, curios.value());
        if (tracker.value() != null) {
            for (var bonus : tracker.value()) {
                var row = new JsonObject();
                row.addProperty("synergyKey", bonus.key());
                row.addProperty("synergyName", bonus.name());
                row.addProperty("attrKey", bonus.attribute());
                row.addProperty("amount", bonus.amount());
                row.addProperty("operation", bonus.operation());
                out.add(active, row);
            }
        }
        if (stomach.value() != null) {
            var slots = stomach.value().colors();
            for (String color : WzSynergyRules.COLORS)
                out.ids(
                        colors.getAsJsonObject(color).getAsJsonArray("special"),
                        slots.get(color).special());
            if (curios.value() != null) {
                for (var rule : rules.rules()) {
                    if (Collections.disjoint(rule.accessories(), curios.value())) continue;
                    var absent =
                            rule.food().stream()
                                    .filter(
                                            id ->
                                                    rule.color() == null
                                                            ? slots.values().stream()
                                                                    .noneMatch(
                                                                            s ->
                                                                                    s.special()
                                                                                            .contains(
                                                                                                    id))
                                                            : !slots.get(rule.color())
                                                                    .special()
                                                                    .contains(id))
                                    .toList();
                    var row = new JsonObject();
                    row.addProperty("key", rule.key());
                    row.addProperty("name", rule.name());
                    if (absent.isEmpty()) {
                        out.add(satisfied, row);
                    } else if (missing.size() < 8) {
                        row.addProperty("color", rule.color() == null ? "ANY" : rule.color());
                        absent.forEach(array(row, "requiredSpecial")::add);
                        out.add(missing, row);
                    } else out.truncated = true;
                }
            }
            for (String color : WzSynergyRules.COLORS)
                out.ids(
                        colors.getAsJsonObject(color).getAsJsonArray("normal"),
                        slots.get(color).normal());
        }
        return out.finish();
    }

    private static JsonArray array(JsonObject parent, String field) {
        var result = new JsonArray();
        parent.add(field, result);
        return result;
    }

    /** Keep complete elements only. UTF-8 length includes JSON quoting, separators and the flag. */
    private static final class Bounded {
        final JsonObject body;
        boolean truncated;
        int remaining;

        Bounded(JsonObject body) {
            this.body = body;
        }

        void hand(String field, Hand hand) {
            if (hand == null) {
                body.add(field, null);
                return;
            }
            var item = new JsonObject();
            item.addProperty("id", hand.id());
            item.addProperty("name", hand.name());
            if (size(item) > 768) {
                item.remove("name");
                truncated = true;
                if (size(item) > 768) return;
            }
            body.add(field, item);
        }

        static int size(JsonElement element) {
            return element.toString().getBytes(StandardCharsets.UTF_8).length;
        }

        void start() {
            body.addProperty("truncated", true);
            remaining = MAX_BYTES - size(body);
        }

        void ids(JsonArray array, List<String> values) {
            for (String value : values) add(array, new JsonPrimitive(value));
        }

        void add(JsonArray array, JsonElement value) {
            int bytes = size(value) + (array.isEmpty() ? 0 : 1);
            if (bytes > remaining) {
                truncated = true;
                return;
            }
            array.add(value);
            remaining -= bytes;
        }

        JsonObject finish() {
            if (!truncated) body.remove("truncated");
            return body;
        }
    }
}
