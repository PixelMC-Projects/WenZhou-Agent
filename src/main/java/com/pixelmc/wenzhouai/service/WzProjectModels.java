package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pixelmc.wenzhouai.manager.WzDirectory;
import com.pixelmc.wenzhouai.manager.WzManagerStorage;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** The project model ID is separate from IDs issued by a personal ChatGPT session. */
final class WzProjectModels {
    static final String TERRA = "terra-api";
    static final String GEMINI = "gemini-api";
    private static final String SELECTED = "selectedManagedModel";
    private final WzDirectory directory;
    private final java.util.Map<UUID, String> trials =
            new java.util.concurrent.ConcurrentHashMap<>();

    WzProjectModels(WzDirectory directory) {
        this.directory = directory;
    }

    static boolean managed(String id) {
        return GEMINI.equals(id) || TERRA.equals(id);
    }

    static String selected(JsonObject preferences) {
        if (preferences.has(SELECTED)) return string(preferences, SELECTED);
        return flag(preferences, "projectTerraSelected") ? TERRA : "";
    }

    private JsonObject preferences(UUID player) throws Exception {
        if (directory == null) {
            var saved = new JsonObject();
            saved.addProperty(SELECTED, trials.getOrDefault(player, ""));
            return saved;
        }
        var row = directory.read(player, WzDirectory.MODEL_PREFERENCES).get(4, TimeUnit.SECONDS);
        return object(row, "value");
    }

    void disconnected(UUID player) {
        trials.remove(player);
    }

    static JsonObject call(UUID player, String op, JsonObject input) throws Exception {
        JsonObject request = input.deepCopy();
        request.addProperty("op", op);
        request.addProperty("player", player.toString());
        return WzManagerStorage.request(request).get(8, TimeUnit.SECONDS);
    }

    static JsonObject available(UUID player) {
        try {
            var result = call(player, "terra.view", new JsonObject());
            if (flag(result, "granted") && (flag(result, "available") || billingBlocked(result)))
                return result;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            // Older Managers keep their existing DeepSeek and personal routes.
        }
        return new JsonObject();
    }

    static boolean billingBlocked(JsonObject terra) {
        return flag(terra, "granted") && !flag(terra, "available") && flag(terra, "billingBlocked");
    }

    /** Null means a legacy connection, empty means unavailable on a capable connection. */
    JsonObject view(
            UUID player, WzOwnerModels owner, String global, JsonObject terra, String gemini)
            throws Exception {
        boolean terraReady = flag(terra, "available");
        boolean geminiReady = gemini != null && !gemini.isEmpty();
        if (owner == null && gemini == null && !terraReady) return new JsonObject();
        var saved = preferences(player);
        JsonObject result = owner == null ? new JsonObject() : owner.viewFrom(saved, global);
        String choice = selected(saved);
        boolean keepGemini = gemini != null && GEMINI.equals(choice);
        if (owner == null && !terraReady && !geminiReady && !keepGemini) return result;
        if (owner == null) {
            result.addProperty("managedOnly", true);
            result.addProperty("model", WzOwnerModels.DEEPSEEK);
            result.addProperty("effectiveEffort", global);
            result.add("models", new JsonArray());
            result.add("efforts", new JsonObject());
        }
        if (terraReady) {
            option(result, TERRA, owner == null ? "GPT-6.1 Terra" : "GPT-6.1 Terra · 服务器");
            result.add("terraQuota", terra.get("terraQuota"));
        }
        if (geminiReady || keepGemini) {
            option(result, GEMINI, "Gemini Helium").addProperty("enabled", geminiReady);
        }
        if (keepGemini) {
            // Keep a disabled choice pinned until the player explicitly changes it.
            result.addProperty("model", GEMINI);
            result.addProperty("effectiveEffort", gemini);
        } else if (TERRA.equals(choice) && terraReady) {
            result.addProperty("model", TERRA);
            result.add("effectiveEffort", terra.get("effort"));
        } else if ((TERRA.equals(choice) && billingBlocked(terra))
                || GEMINI.equals(choice)
                || WzOwnerModels.DEEPSEEK.equals(choice)) {
            result.addProperty("model", WzOwnerModels.DEEPSEEK);
            String preference = string(object(result, "efforts"), WzOwnerModels.DEEPSEEK);
            result.addProperty(
                    "effectiveEffort",
                    preference.isEmpty() || "inherit".equals(preference) ? global : preference);
        }
        return result;
    }

    private static JsonObject option(JsonObject picker, String model, String label) {
        var entry = new JsonObject();
        entry.addProperty("id", model);
        entry.addProperty("label", label);
        picker.getAsJsonArray("models").add(entry);
        return entry;
    }

    JsonObject change(
            UUID player,
            JsonObject body,
            WzOwnerModels owner,
            String global,
            JsonObject terra,
            String gemini)
            throws Exception {
        String id = string(body, "model");
        if (!managed(id) && owner != null) {
            var changed = owner.change(body, global);
            if (!changed.has("error"))
                changed.add("modelPicker", view(player, owner, global, terra, gemini));
            return changed;
        }
        if (TERRA.equals(id) && billingBlocked(terra))
            return error("Terra 项目余额不可用，问舟将使用 DeepSeek。");
        if (!body.keySet().equals(Set.of("model"))
                || !switch (id) {
                    case TERRA -> flag(terra, "available");
                    case GEMINI -> gemini != null && !gemini.isEmpty();
                    case WzOwnerModels.DEEPSEEK -> flag(terra, "available") || gemini != null;
                    default -> false;
                }) return error("无权选择此模型或更改推理设置");
        if (directory == null) {
            trials.put(player, id);
        } else {
            var row =
                    directory.read(player, WzDirectory.MODEL_PREFERENCES).get(4, TimeUnit.SECONDS);
            var saved = object(row, "value").deepCopy();
            saved.remove("projectTerraSelected");
            saved.addProperty(SELECTED, id);
            directory
                    .saveModelPreferences(player, saved, number(row, "revision"))
                    .get(4, TimeUnit.SECONDS);
        }
        var result = new JsonObject();
        result.add("modelPicker", view(player, owner, global, terra, gemini));
        return result;
    }

    static WzOwnerModels.Turn resolve(
            UUID player,
            String selection,
            WzOwnerModels owner,
            String global,
            boolean authenticated,
            String gemini)
            throws Exception {
        if (GEMINI.equals(selection)) {
            if (gemini == null || gemini.isEmpty())
                throw new WenzhouChat.Notice("Gemini 服务不可用，请手动切换模型。");
            return new WzOwnerModels.Turn(WzOwnerModels.Kind.GEMINI_API, GEMINI, gemini, 0);
        }
        if (TERRA.equals(selection))
            return resolveTerra(authenticated ? available(player) : new JsonObject(), global);
        if (selection.isEmpty() || WzOwnerModels.DEEPSEEK.equals(selection))
            return new WzOwnerModels.Turn(
                    WzOwnerModels.Kind.DEEPSEEK, WzOwnerModels.DEEPSEEK, global, 0);
        if (owner == null) throw new WenzhouChat.Notice("无权指定模型或思考强度");
        return owner.resolve(selection);
    }

    static WzOwnerModels.Turn resolveTerra(JsonObject view, String global)
            throws WenzhouChat.Notice {
        if (billingBlocked(view))
            return new WzOwnerModels.Turn(
                    WzOwnerModels.Kind.DEEPSEEK, WzOwnerModels.DEEPSEEK, global, 0);
        if (!flag(view, "granted") || !flag(view, "available"))
            throw new WenzhouChat.Notice("当前没有可用的 Terra 权限或服务");
        if (flag(object(view, "terraQuota"), "exhausted"))
            throw new WenzhouChat.Notice("Terra 额度已用完，可切换至 DeepSeek");
        return new WzOwnerModels.Turn(
                WzOwnerModels.Kind.TERRA_API, TERRA, string(view, "effort"), 0);
    }
}
