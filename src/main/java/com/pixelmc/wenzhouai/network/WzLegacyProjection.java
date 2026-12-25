/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.network;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Set;

/**
 * Read-only wire projection for pre-managedModels clients (such as 0.2.10 / {@code 41c74b3}).
 *
 * <p>Older clients only recognize {@code deepseek}, {@code openai_api} and {@code chatgpt_plan}
 * billing sources and fall unknown receipts into the CNY DeepSeek total, corrupting the display
 * when {@code nanoYuan} is absent. This projection filters unrecognized receipts solely on the
 * outbound wire copy without altering stored history, shares, actual billing ledgers, permissions
 * or responses sent to managed-model clients.
 */
public final class WzLegacyProjection {
    private static final Set<String> LEGACY_BILLING =
            Set.of("deepseek", "openai_api", "chatgpt_plan");
    private static final Set<String> LIST_MESSAGE_ACTIONS =
            Set.of("history", "share.preview", "share.open");

    private WzLegacyProjection() {}

    public static boolean supportsLegacyBilling(JsonObject receipt) {
        if (receipt == null) return false;
        JsonElement billing = receipt.get("billing");
        return billing != null
                && billing.isJsonPrimitive()
                && billing.getAsJsonPrimitive().isString()
                && LEGACY_BILLING.contains(billing.getAsString());
    }

    public static JsonObject projectResponse(
            String action, JsonObject message, boolean managedModels) {
        if (managedModels || message == null || action == null) return message;
        if ("ask".equals(action)) return projectTurn(message);
        if (!LIST_MESSAGE_ACTIONS.contains(action)) return message;
        JsonElement rawMessages = message.get("messages");
        if (rawMessages == null || !rawMessages.isJsonArray()) return message;
        JsonArray messages = rawMessages.getAsJsonArray();
        JsonArray projectedMessages = null;
        for (int i = 0; i < messages.size(); i++) {
            JsonElement item = messages.get(i);
            if (!item.isJsonObject()) {
                if (projectedMessages != null) projectedMessages.add(item);
                continue;
            }
            JsonObject original = item.getAsJsonObject();
            JsonObject projected = projectTurn(original);
            if (projected != original) {
                if (projectedMessages == null) {
                    projectedMessages = new JsonArray();
                    for (int prev = 0; prev < i; prev++) projectedMessages.add(messages.get(prev));
                }
            }
            if (projectedMessages != null) projectedMessages.add(projected);
        }
        if (projectedMessages == null) return message;
        JsonObject copy = shallowCopy(message);
        copy.add("messages", projectedMessages);
        return copy;
    }

    public static JsonObject projectEvent(JsonObject event, boolean managedModels) {
        if (managedModels || event == null) return event;
        if (!"usage".equals(string(event, "type"))) return event;
        JsonElement rawReceipt = event.get("receipt");
        if (rawReceipt == null || !rawReceipt.isJsonObject()) return event;
        if (supportsLegacyBilling(rawReceipt.getAsJsonObject())) return event;
        JsonObject projected = new JsonObject();
        projected.addProperty("type", "usage");
        copyString(event, projected, "conversationId");
        copyString(event, projected, "requestId");
        projected.addProperty("missing", true);
        return projected;
    }

    private static JsonObject projectTurn(JsonObject turn) {
        boolean filtered = false;
        JsonArray filteredReceipts = null;
        JsonElement rawReceipts = turn.get("usageReceipts");
        if (rawReceipts != null && rawReceipts.isJsonArray()) {
            JsonArray receipts = rawReceipts.getAsJsonArray();
            for (int i = 0; i < receipts.size(); i++) {
                JsonElement item = receipts.get(i);
                boolean keep = item.isJsonObject() && supportsLegacyBilling(item.getAsJsonObject());
                if (!keep) {
                    if (!filtered) {
                        filtered = true;
                        filteredReceipts = new JsonArray();
                        for (int prev = 0; prev < i; prev++)
                            filteredReceipts.add(receipts.get(prev));
                    }
                } else if (filteredReceipts != null) {
                    filteredReceipts.add(item);
                }
            }
        }

        boolean eventsChanged = false;
        JsonArray projectedEvents = null;
        JsonElement rawEvents = turn.get("events");
        if (rawEvents != null && rawEvents.isJsonArray()) {
            JsonArray events = rawEvents.getAsJsonArray();
            for (int i = 0; i < events.size(); i++) {
                JsonElement item = events.get(i);
                if (!item.isJsonObject()) {
                    if (projectedEvents != null) projectedEvents.add(item);
                    continue;
                }
                JsonObject original = item.getAsJsonObject();
                JsonObject projected = projectEvent(original, false);
                if (projected != original) {
                    if (!eventsChanged) {
                        eventsChanged = true;
                        projectedEvents = new JsonArray();
                        for (int prev = 0; prev < i; prev++) projectedEvents.add(events.get(prev));
                    }
                }
                if (projectedEvents != null) projectedEvents.add(projected);
            }
        }

        if (!filtered && !eventsChanged) return turn;
        JsonObject copy = shallowCopy(turn);
        if (filteredReceipts != null) copy.add("usageReceipts", filteredReceipts);
        if (projectedEvents != null) copy.add("events", projectedEvents);
        copy.addProperty("usageMissing", true);
        return copy;
    }

    private static JsonObject shallowCopy(JsonObject source) {
        JsonObject copy = new JsonObject();
        for (var entry : source.entrySet()) copy.add(entry.getKey(), entry.getValue());
        return copy;
    }

    private static void copyString(JsonObject from, JsonObject to, String key) {
        String value = string(from, key);
        if (!value.isEmpty()) to.addProperty(key, value);
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : "";
    }
}
