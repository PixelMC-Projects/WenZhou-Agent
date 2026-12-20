/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pixelmc.wenzhouai.client.ClientModelChecks;
import com.pixelmc.wenzhouai.loadout.LoadoutChecks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs only local fixtures. Production credentials, network and world data are never required. */
public final class WenzhouChecks {
    private static final AtomicInteger COUNT = new AtomicInteger();

    public static void check(boolean value, String detail) {
        if (!value) throw new AssertionError(detail);
        COUNT.incrementAndGet();
    }

    interface Action {
        void run() throws Exception;
    }

    static <T extends Exception> T expect(Class<T> type, Action action) throws Exception {
        try {
            action.run();
        } catch (Exception failure) {
            if (!type.isInstance(failure)) throw failure;
            COUNT.incrementAndGet();
            return type.cast(failure);
        }
        throw new AssertionError("Expected " + type.getName());
    }

    public static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "wenzhou-");
        try {
            GeminiBudgetChecks.run(root);
            GeminiProtocolChecks.run(root);
            ChatChecks.run(root);
            ClientModelChecks.run();
            LoadoutChecks.run(root, args.length == 0 ? null : Path.of(args[0]));
            System.out.println("WenZhou local checks passed: " + COUNT.get());
        } finally {
            try (var files = Files.walk(root)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(file);
            }
        }
    }
}
