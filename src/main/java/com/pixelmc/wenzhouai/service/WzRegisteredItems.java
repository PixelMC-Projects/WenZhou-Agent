package com.pixelmc.wenzhouai.service;

import com.google.gson.JsonParser;

import net.minecraft.Util;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;

/** Joins registered items' actual description keys to language assets once per resource reload. */
final class WzRegisteredItems {
    record Row(
            String id, String description, String display, String modName, String entityLootTable) {
        Row(String id, String description, String display, String modName) {
            this(id, description, display, modName, null);
        }
    }

    record Catalog(WzItemIndex index, WzEntityNames entities, int unreadableLanguageFiles) {
        com.google.gson.JsonObject resolveName(String kind, String name) {
            if ("find_entity".equals(kind)) return entities.find(name);
            var item = index.find(name);
            if (!item.has("error")
                    && !Set.of("exact", "id", "id_pattern")
                            .contains(WzData.string(item, "match"))) {
                var entity = entities.find(name);
                if (WzData.number(entity, "total") > 0) return entity;
            }
            return item;
        }
    }

    private static final Map<ResourceManager, CompletableFuture<Catalog>> CACHE =
            new WeakHashMap<>();
    private static final int FILE_LIMIT = 4_000_000;

    static synchronized CompletableFuture<Catalog> index(MinecraftServer server) {
        var resources = server.getResourceManager();
        var previous = CACHE.get(resources);
        if (previous != null && !previous.isCompletedExceptionally()) return previous;
        var index =
                server.submit(WzRegisteredItems::snapshot)
                        .thenApplyAsync(
                                rows -> {
                                    List<Path> roots = new ArrayList<>();
                                    var vanilla =
                                            WzVanillaLanguage.assets(
                                                    FMLPaths.CONFIGDIR
                                                            .get()
                                                            .resolve(
                                                                    "wenzhouai/lang-cache/1.20.1/assets"));
                                    vanilla.ifPresent(roots::add);
                                    ModList.get()
                                            .getModFiles()
                                            .forEach(
                                                    file ->
                                                            roots.add(
                                                                    file.getFile()
                                                                            .findResource(
                                                                                    "assets")));
                                    try {
                                        roots.addAll(
                                                com.pixelmc.pixelmcmanager.api.PackGameplayApi
                                                        .languageAssetRoots());
                                    } catch (LinkageError oldManager) {
                                        // An older Manager still permits normal mod and
                                        // pack-language lookups.
                                    }
                                    roots.add(
                                            FMLPaths.CONFIGDIR
                                                    .get()
                                                    .resolve("wenzhouai/pack-language/assets"));
                                    Catalog catalog = from(rows, roots);
                                    return vanilla.isPresent()
                                            ? catalog
                                            : new Catalog(
                                                    catalog.index(),
                                                    catalog.entities(),
                                                    catalog.unreadableLanguageFiles() + 1);
                                },
                                Util.ioPool());
        CACHE.put(resources, index);
        return index;
    }

    private static List<Row> snapshot() {
        Map<String, String> mods = new HashMap<>();
        ModList.get().getMods().forEach(mod -> mods.put(mod.getModId(), mod.getDisplayName()));
        List<Row> rows = new ArrayList<>();
        Language language = Language.getInstance();
        for (var entry : BuiltInRegistries.ITEM.entrySet()) {
            var id = entry.getKey().location();
            String key = entry.getValue().getDescriptionId();
            String name = language.getOrDefault(key, "");
            rows.add(
                    new Row(
                            id.toString(),
                            key,
                            name,
                            mods.getOrDefault(id.getNamespace(), id.getNamespace())));
        }
        for (var entry : BuiltInRegistries.ENTITY_TYPE.entrySet()) {
            var id = entry.getKey().location();
            var type = entry.getValue();
            String key = type.getDescriptionId();
            rows.add(
                    new Row(
                            id.toString(),
                            key,
                            language.getOrDefault(key, ""),
                            mods.getOrDefault(id.getNamespace(), id.getNamespace()),
                            type.getDefaultLootTable().toString()));
        }
        return rows;
    }

    static Catalog from(List<Row> rows, List<Path> roots) {
        var chinese = new HashMap<String, List<String>>();
        var english = new HashMap<String, List<String>>();
        var modAliases = new HashMap<String, Set<String>>();
        var registeredKeys = new java.util.HashSet<String>();
        for (Row row : rows) registeredKeys.add(row.description());
        int unreadable = 0;
        for (Path assets : roots) {
            if (!Files.isDirectory(assets, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var namespaces = Files.list(assets)) {
                for (Path namespace : namespaces.toList()) {
                    if (!Files.isDirectory(namespace, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path lang = namespace.resolve("lang");
                    if (!Files.isDirectory(lang, LinkOption.NOFOLLOW_LINKS)) continue;
                    String ns =
                            namespace.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                    // An addon may translate another mod's keys in its own namespace.
                    unreadable +=
                            read(lang.resolve("en_us.json"), registeredKeys, english, null, ns);
                    unreadable +=
                            read(
                                    lang.resolve("zh_cn.json"),
                                    registeredKeys,
                                    chinese,
                                    modAliases,
                                    ns);
                }
            } catch (IOException | java.io.UncheckedIOException ignored) {
                unreadable++;
            }
        }
        WzKnowledgeGraph.registerModAliases(modAliases);
        var entities = new WzEntityNames();
        List<WzItemIndex.Entry> items = new ArrayList<>(rows.size());
        for (Row row : rows) {
            List<String> zh = chinese.getOrDefault(row.description(), List.of());
            List<String> en = english.getOrDefault(row.description(), List.of());
            String display =
                    !zh.isEmpty()
                            ? zh.get(0)
                            : !row.display().isEmpty()
                                    ? net.minecraft.ChatFormatting.stripFormatting(row.display())
                                    : !en.isEmpty() ? en.get(0) : row.id();
            if (row.entityLootTable() != null) {
                entities.add(
                        new WzEntityNames.Entry(row.id(), display, row.entityLootTable()), zh, en);
            } else {
                items.add(new WzItemIndex.Entry(row.id(), row.modName(), display, zh, en));
            }
        }
        return new Catalog(new WzItemIndex(items), entities, unreadable);
    }

    private static int read(
            Path path,
            Set<String> keys,
            Map<String, List<String>> lang,
            Map<String, Set<String>> modAliases,
            String namespace) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return 0;
        try (var file = Files.newInputStream(path)) {
            byte[] bytes = file.readNBytes(FILE_LIMIT + 1);
            if (bytes.length > FILE_LIMIT) return 1;
            var labels =
                    JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            for (var entry : labels.entrySet()) {
                if (!entry.getValue().isJsonPrimitive()
                        || !entry.getValue().getAsJsonPrimitive().isString()) continue;
                String key = entry.getKey();
                if (modAliases != null)
                    collectModAlias(key, entry.getValue().getAsString(), namespace, modAliases);
                if (!keys.contains(key)) continue;
                String name =
                        net.minecraft.ChatFormatting.stripFormatting(entry.getValue().getAsString())
                                .strip();
                if (name.isEmpty()
                        || name.length() > 160
                        || name.codePoints().anyMatch(Character::isISOControl)) continue;
                var aliases = lang.computeIfAbsent(key, ignored -> new ArrayList<>());
                // Keep source variants searchable; later pack-level names are displayed first.
                aliases.remove(name);
                aliases.add(0, name);
            }
            return 0;
        } catch (IOException | RuntimeException ignored) {
            return 1;
        }
    }

    private static void collectModAlias(
            String key, String rawValue, String namespace, Map<String, Set<String>> modAliases) {
        String modId = extractModIdFromLangKey(key, namespace);
        if (modId == null || modId.isEmpty() || "minecraft".equals(modId) || "forge".equals(modId))
            return;
        String clean = WzKnowledgeGraph.stripNoise(rawValue);
        if (clean.length() < 2 || clean.length() > 28) return;
        // Require at least one CJK char so generic English tab labels like "Blocks" don't pollute
        // aliases.
        if (!clean.codePoints()
                .anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN))
            return;
        modAliases.computeIfAbsent(modId, ignored -> new java.util.LinkedHashSet<>()).add(clean);
    }

    static String extractModIdFromLangKey(String key, String namespace) {
        if (key == null || key.isEmpty()) return null;
        if (key.startsWith("modmenu.nameTranslation.")) {
            return key.substring("modmenu.nameTranslation.".length())
                    .toLowerCase(java.util.Locale.ROOT);
        }
        if (key.startsWith("itemGroup.")
                || key.startsWith("item_group.")
                || key.startsWith("creativetab.")
                || key.startsWith("creative_tab.")
                || key.startsWith("creativeModeTab.")) {
            int firstDot = key.indexOf('.');
            String rest = key.substring(firstDot + 1);
            int secondDot = rest.indexOf('.');
            String candidate =
                    (secondDot > 0 ? rest.substring(0, secondDot) : rest)
                            .toLowerCase(java.util.Locale.ROOT);
            // Ignore sub-category tabs (e.g. itemGroup.<mod>.weapons -> "武器") so generic category
            // nouns never hijack unrelated queries as a mod alias.
            if (secondDot > 0) {
                String sub = rest.substring(secondDot + 1).toLowerCase(java.util.Locale.ROOT);
                if (!sub.equals(candidate)
                        && !Set.of("main", "tab", "general", "default", "base").contains(sub)) {
                    return null;
                }
            }
            if (candidate.equals(namespace)) return candidate;
            // Some mods name their primary tab "itemGroup.main" inside their own namespace
            if (!namespace.isEmpty()
                    && !"minecraft".equals(namespace)
                    && secondDot < 0
                    && Set.of("main", "tab", "general", "default", "creative_tab")
                            .contains(candidate)) {
                return namespace;
            }
            return candidate.matches("[a-z0-9_-]{3,40}") ? candidate : null;
        }
        if (!namespace.isEmpty()
                && (key.equals(namespace + ".itemGroup")
                        || key.equals(namespace + ".itemGroup.main")
                        || key.equals(namespace + ".itemGroup." + namespace)
                        || key.equals(namespace + ".creativetab.main")
                        || key.equals(namespace + ".creative_tab.main"))) {
            return namespace;
        }
        return null;
    }

    private WzRegisteredItems() {}
}
