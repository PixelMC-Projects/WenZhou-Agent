/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.wenzhouai.loadout;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only the literal table is data. Neither KubeJS nor a JS engine is invoked. */
final class WzSynergyRules {
    static final String SCRIPT = "kubejs/server_scripts/src/synergy/stomach_synergy.js";
    static final List<String> COLORS = List.of("RED", "BLUE", "YELLOW");
    private static final int MAX_BYTES = 512 * 1024;

    record Rule(
            String key, String name, List<String> accessories, List<String> food, String color) {}

    record Index(String status, List<Rule> rules) {}

    private static final Index UNAVAILABLE = new Index("unavailable", List.of());
    private volatile Index index = UNAVAILABLE;
    private ExecutorService worker;
    private CompletableFuture<Void> loading;
    private long generation;

    Index snapshot() {
        return index;
    }

    // Coalesce reloads. Never publish a result from an older reload or a previous server.
    synchronized CompletableFuture<Void> reload(Path root) {
        generation++;
        if (worker == null)
            worker =
                    Executors.newSingleThreadExecutor(
                            task -> {
                                var thread = new Thread(task, "Player loadout rules");
                                thread.setDaemon(true);
                                return thread;
                            });
        if (loading == null) {
            var done = new CompletableFuture<Void>();
            loading = done;
            worker.execute(() -> refresh(root, done));
        }
        return loading;
    }

    private void refresh(Path root, CompletableFuture<Void> done) {
        for (; ; ) {
            long request;
            synchronized (this) {
                if (loading != done) return;
                request = generation;
            }
            Index next = read(root.resolve(SCRIPT));
            synchronized (this) {
                if (loading != done) return;
                if (request != generation) continue;
                index = next;
                loading = null;
            }
            done.complete(null);
            return;
        }
    }

    synchronized void stop() {
        if (worker != null) worker.shutdownNow();
        worker = null;
        if (loading != null) loading.cancel(false);
        loading = null;
        index = UNAVAILABLE;
    }

    private static Index read(Path path) {
        try (var stream = Files.newInputStream(path)) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) return UNAVAILABLE;
            String script =
                    StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return parse(script);
        } catch (NoSuchFileException absent) {
            return new Index("absent", List.of());
        } catch (IOException | RuntimeException invalid) {
            return UNAVAILABLE;
        }
    }

    static Index parse(String script) {
        var table = new Literals(script).table();
        var rules = new ArrayList<Rule>();
        var keys = new HashSet<String>();
        for (var entry : table) {
            var row = entry.getAsJsonObject();
            String key = text(row.get("key"));
            String name = text(row.get("name"));
            var colorValue = row.get("color");
            if (colorValue == null || !keys.add(key)) throw new IllegalArgumentException();
            var color = colorValue.isJsonNull() ? null : text(colorValue);
            if (color != null && !COLORS.contains(color)) throw new IllegalArgumentException();
            rules.add(new Rule(key, name, ids(row.get("accessory")), ids(row.get("food")), color));
        }
        return new Index("ready", List.copyOf(rules));
    }

    private static String text(JsonElement value) {
        if (value == null
                || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank()
                || value.getAsString().length() > 256) throw new IllegalArgumentException();
        return value.getAsString();
    }

    private static List<String> ids(JsonElement value) {
        var result = new ArrayList<String>();
        if (value != null && value.isJsonArray()) {
            for (var item : value.getAsJsonArray()) result.add(text(item));
        } else result.add(text(value));
        if (result.isEmpty() || result.size() > 32) throw new IllegalArgumentException();
        return List.copyOf(result);
    }

    /** Accept declarations, object/array literals, quoted strings, finite decimals, booleans and null. */
    private static final class Literals {
        final String source;
        int at;

        Literals(String source) {
            this.source = source;
        }

        JsonArray table() {
            while (Set.of("var", "let", "const").contains(identifier())) {
                String name = identifier();
                require('=');
                var literal = value(0);
                int end = at;
                skip();
                if (!take(';') && at < source.length()) {
                    // In the pack the declarations end at a newline. Do not accept a continued
                    // expression (e.g. a call, property lookup or binary operator on the next
                    // line).
                    if (source.substring(end, at).indexOf('\n') < 0)
                        throw new IllegalArgumentException();
                    int next = at;
                    String token = identifier();
                    if (token.equals("in") || token.equals("instanceof"))
                        throw new IllegalArgumentException();
                    at = next;
                }
                if (name.equals("SYNERGY_TABLE")) return literal.getAsJsonArray();
            }
            throw new IllegalArgumentException();
        }

        private JsonElement value(int depth) {
            if (depth > 12) throw new IllegalArgumentException();
            if (take('[')) {
                var array = new JsonArray();
                while (!take(']')) {
                    array.add(value(depth + 1));
                    if (take(']')) break;
                    require(',');
                }
                return array;
            }
            if (take('{')) {
                var obj = new JsonObject();
                while (!take('}')) {
                    String key = quoted() ? string() : identifier();
                    if (obj.has(key)) throw new IllegalArgumentException();
                    require(':');
                    obj.add(key, value(depth + 1));
                    if (take('}')) break;
                    require(',');
                }
                return obj;
            }
            if (quoted()) return new JsonPrimitive(string());
            int start = at;
            if (peek('-')) at++;
            while (at < source.length() && Character.isDigit(source.charAt(at))) at++;
            if (at > start) {
                if (peek('.')) {
                    at++;
                    while (at < source.length() && Character.isDigit(source.charAt(at))) at++;
                }
                double n = Double.parseDouble(source.substring(start, at));
                if (!Double.isFinite(n)) throw new IllegalArgumentException();
                return new JsonPrimitive(n);
            }
            return switch (identifier()) {
                case "null" -> JsonNull.INSTANCE;
                case "true" -> new JsonPrimitive(true);
                case "false" -> new JsonPrimitive(false);
                default -> throw new IllegalArgumentException();
            };
        }

        private boolean peek(char ch) {
            return at < source.length() && source.charAt(at) == ch;
        }

        private boolean take(char ch) {
            skip();
            if (!peek(ch)) return false;
            at++;
            return true;
        }

        private void require(char ch) {
            if (!take(ch)) throw new IllegalArgumentException();
        }

        private void skip() {
            while (at < source.length()) {
                if (Character.isWhitespace(source.charAt(at)) || peek('\ufeff')) at++;
                else if (source.startsWith("//", at)) {
                    while (at < source.length() && !peek('\n') && !peek('\r')) at++;
                } else if (source.startsWith("/*", at)) {
                    int end = source.indexOf("*/", at + 2);
                    if (end < 0) throw new IllegalArgumentException();
                    at = end + 2;
                } else return;
            }
        }

        private String identifier() {
            skip();
            int start = at;
            if (at >= source.length() || !Character.isJavaIdentifierStart(source.charAt(at)))
                throw new IllegalArgumentException();
            while (at < source.length() && Character.isJavaIdentifierPart(source.charAt(at))) at++;
            return source.substring(start, at);
        }

        private boolean quoted() {
            return peek('\'') || peek('"');
        }

        private String string() {
            char quote = source.charAt(at++);
            var out = new StringBuilder();
            while (at < source.length()) {
                char ch = source.charAt(at++);
                if (ch == quote) return out.toString();
                if (ch == '\n' || ch == '\r') throw new IllegalArgumentException();
                if (ch == '\\') {
                    char escape = source.charAt(at++);
                    ch =
                            switch (escape) {
                                case '\\', '\'', '"', '/' -> escape;
                                case 'n' -> '\n';
                                case 'r' -> '\r';
                                case 't' -> '\t';
                                case 'u' -> {
                                    int code =
                                            Integer.parseUnsignedInt(
                                                    source.substring(at, at + 4), 16);
                                    at += 4;
                                    yield (char) code;
                                }
                                default -> throw new IllegalArgumentException();
                            };
                }
                out.append(ch);
            }
            throw new IllegalArgumentException();
        }
    }
}
