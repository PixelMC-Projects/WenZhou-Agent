package com.pixelmc.wenzhouai.service;

import static com.pixelmc.wenzhouai.service.WzData.string;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;

/** Tracks per-turn personal-data reads and recently inspected method references for follow-ups. */
final class WzTurnNotes {
    private boolean personalGameplayRead;
    private final LinkedHashMap<String, String> methodRefs = new LinkedHashMap<>();

    boolean personalGameplayRead() {
        return personalGameplayRead;
    }

    private void rememberMethod(String id, String label) {
        if (id.isEmpty()) return;
        methodRefs.remove(id);
        methodRefs.put(id, label);
        if (methodRefs.size() > 3) methodRefs.remove(methodRefs.keySet().iterator().next());
    }

    JsonObject methodRefs() {
        var refs = new JsonObject();
        methodRefs.forEach(refs::addProperty);
        return refs;
    }

    static String followupRefs(List<JsonObject> recent) {
        var kept = new LinkedHashMap<String, String>();
        for (var turn : recent) {
            var refs = turn.get("methodRefs");
            if (refs == null || !refs.isJsonObject()) continue;
            for (var entry : refs.getAsJsonObject().entrySet()) {
                String id = entry.getKey();
                if (!WzMethodEvidence.current(id)) continue;
                kept.remove(id);
                kept.put(id, entry.getValue().getAsString());
            }
        }
        while (kept.size() > 3) kept.remove(kept.keySet().iterator().next());
        var text = new StringBuilder();
        kept.forEach((id, label) -> text.append("\n").append(label).append(" → ").append(id));
        return text.isEmpty() ? "" : "\n\n本会话可复查的代码位置（read_method）：" + text;
    }

    void observe(String kind, String target, JsonObject result) {
        if (result == null) return;
        result.remove("memory_facts");
        if (result.has("personal") && result.get("personal").isJsonObject()) {
            personalGameplayRead = true;
            return;
        }
        if (string(result, "status").equals("installed_code")) {
            if (kind.equals("read_method")) {
                rememberMethod(target, "已读取 " + string(result, "method"));
            } else if (kind.equals("locate_gameplay")) {
                JsonElement methods = result.get("methods");
                if (methods != null
                        && methods.isJsonArray()
                        && !methods.getAsJsonArray().isEmpty()
                        && methods.getAsJsonArray().get(0).isJsonObject()) {
                    var first = methods.getAsJsonArray().get(0).getAsJsonObject();
                    rememberMethod(
                            string(first, "method_id"),
                            "定位候选 " + target + " · " + string(first, "method"));
                }
            }
        }
    }
}
