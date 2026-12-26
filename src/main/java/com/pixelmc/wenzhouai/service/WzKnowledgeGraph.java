package com.pixelmc.wenzhouai.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Server-only, read-only SQLite knowledge graph lookup mounted externally under {@code
 * config/wenzhouai/kb/} (or {@code -Dwenzhouai.kb.dir=...}).
 *
 * <p>Both {@code knowledge.db} and {@code sqlite-jdbc*.jar} stay out of the client mod jar so
 * players never download server-only binaries or databases.
 */
public final class WzKnowledgeGraph {
    private static final int PAGE_SIZE = 12;
    private static final int PREVIEW_SIZE = 5;
    private static final int MAX_PAGE = 20;
    private static final int MAX_NODES = 8;
    private static final int MAX_RAW_EDGES = 400;
    private static final int MAX_SUMMARY_CHARS = 280;
    private static final int SMALL_MOD_MECH_THRESHOLD = 35;
    private static final int MAX_FAMILY_EDGES = 8;
    private static final int MAX_GENERAL_MOD_EDGES = 6;
    private static final int MAX_RELATED_NODES = 5;
    private static final int QUERY_TIMEOUT_SECONDS = 5;
    private static final Object LOCK = new Object();

    private static final Pattern FORMATTING_AND_PUA =
            Pattern.compile("§[0-9a-fk-orA-FK-OR]|[\\uE000-\\uF8FF\\p{Cc}\\p{Cf}]+");
    private static final Pattern RESOURCE_ID_TOKEN =
            Pattern.compile(
                    "^(?:(?:item|entity|mechanic|loot|tag|block|structure|biome|quest|mod):)?"
                            + "([a-z0-9_.-]+):([a-z0-9_./-]+)$");
    private static final Pattern SNAKE_PATH_TOKEN = Pattern.compile("^[a-z0-9]+(?:_[a-z0-9]+)+$");
    private static final Pattern STAGE_SUFFIX = Pattern.compile("_[0-9]+$");
    private static final Pattern LATIN_SPAN =
            Pattern.compile("[A-Za-z][A-Za-z0-9'_-]*(?:\\s+[A-Za-z][A-Za-z0-9'_-]*)*");
    private static final Pattern CJK_SPAN = Pattern.compile("[\\p{IsHan}]+(?:\\s+[\\p{IsHan}]+)*");
    private static final Pattern ALIAS_SPLIT = Pattern.compile("[,;|/、\\r\\n]+");
    private static final Set<String> NODE_PREFIXES =
            Set.of(
                    "item",
                    "entity",
                    "mechanic",
                    "loot",
                    "tag",
                    "block",
                    "structure",
                    "biome",
                    "quest",
                    "mod");
    private static final Set<String> CJK_STOP_STEMS =
            Set.of(
                    "方块", "物品", "头盔", "胸甲", "护腿", "靴子", "药水", "工具", "碎片", "刷怪蛋", "台阶", "楼梯", "栅栏",
                    "木板", "原木", "矿石", "锭", "颗粒", "种子", "花盆");
    private static final Set<String> STOP_STEMS =
            Set.of(
                    "the",
                    "and",
                    "for",
                    "with",
                    "from",
                    "item",
                    "block",
                    "food",
                    "mod",
                    "raw",
                    "cooked",
                    "small",
                    "large",
                    "big",
                    "mini",
                    "wooden",
                    "wood",
                    "stone",
                    "iron",
                    "gold",
                    "diamond",
                    "netherite",
                    "oak",
                    "spruce",
                    "birch",
                    "jungle",
                    "acacia",
                    "dark",
                    "white",
                    "black",
                    "red",
                    "blue",
                    "green",
                    "yellow",
                    "purple",
                    "pink",
                    "orange",
                    "cyan",
                    "gray",
                    "grey",
                    "light",
                    "brown",
                    "lime",
                    "magenta");

    /**
     * Built-in common Chinese mod name aliases used only when the mapped {@code mod_id} actually
     * exists in {@code knowledge.db}'s {@code mods} table. Runtime language harvesting via {@link
     * #registerModAliases(Map)} supplements this automatically for any modpack.
     */
    private static final Map<String, String> BUILTIN_MOD_ALIASES = buildBuiltinModAliases();

    private static final ConcurrentHashMap<String, Set<String>> RUNTIME_MOD_ALIASES =
            new ConcurrentHashMap<>();
    private static final AtomicLong ALIAS_VERSION = new AtomicLong(0L);

    private static volatile ThreadPoolExecutor executor;
    private static URLClassLoader driverLoader;
    private static Driver sqliteDriver;
    private static Path loadedDriverPath;
    private static long loadedDriverMtime = -1L;
    private static volatile CachedCatalog cachedCatalog;

    private WzKnowledgeGraph() {}

    /** Registers mod-id Chinese aliases harvested from loaded {@code zh_cn.json} language packs. */
    static void registerModAliases(Map<String, Set<String>> aliasesByMod) {
        if (aliasesByMod == null || aliasesByMod.isEmpty()) return;
        boolean changed = false;
        for (var entry : aliasesByMod.entrySet()) {
            String modId =
                    entry.getKey() == null ? "" : entry.getKey().strip().toLowerCase(Locale.ROOT);
            if (modId.isEmpty() || "minecraft".equals(modId) || "forge".equals(modId)) continue;
            for (String rawAlias : entry.getValue()) {
                String clean = normalizeModAlias(rawAlias);
                if (clean.length() < 2 || clean.length() > 32) continue;
                Set<String> bucket =
                        RUNTIME_MOD_ALIASES.computeIfAbsent(
                                clean, ignored -> ConcurrentHashMap.newKeySet());
                if (bucket.add(modId)) changed = true;
            }
        }
        if (changed) ALIAS_VERSION.incrementAndGet();
    }

    /**
     * Fast, bounded Top-5 knowledge graph preview attached to unique {@code find_item}, {@code
     * find_entity}, and {@code item_overview} hits so models immediately see server KubeJS
     * overrides, core mechanics, or mod-family rules + signposts on Round 1.
     */
    static JsonObject preview(String targetId) {
        String term = sanitize(targetId);
        if (term.isEmpty() || term.length() > 240) return null;
        try {
            JsonObject full = runQuery(term, 1, List.of(), PREVIEW_SIZE);
            if (!"live".equals(WzData.string(full, "status"))) return null;
            JsonArray edges = full.getAsJsonArray("edges");
            JsonArray related = full.getAsJsonArray("related_nodes");
            boolean hasEdges = edges != null && !edges.isEmpty();
            boolean hasRelated = related != null && !related.isEmpty();
            if (!hasEdges && !hasRelated) return null;
            JsonObject compact = new JsonObject();
            compact.addProperty("total_edges", WzData.number(full, "total"));
            compact.addProperty("more", WzData.flag(full, "more"));
            String fallback = WzData.string(full, "fallback");
            if (!fallback.isEmpty()) compact.addProperty("fallback", fallback);
            if (hasEdges) {
                compact.addProperty(
                        "note",
                        fallback.isEmpty()
                                ? "博物星图已直接附带该词条最核心的本服魔改与源码/图鉴机制，够答可直接采用，勿再反编译复核；如需更多条目可调"
                                        + " query_knowledge_graph。"
                                : "该具体变体在星图中无独立直连边，已自动附带同模组最相关的通用规则与核心词条路标；可先直接参考，或按"
                                        + " related_nodes 进一步查星图。");
                compact.add("edges", edges);
            } else {
                compact.addProperty(
                        "note", "该具体变体在星图中无独立直连边，已列出同模组有机制记载的核心词条（related_nodes），可优先查其中相关词条。");
            }
            if (hasRelated) compact.add("related_nodes", related);
            return compact;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static CompletableFuture<JsonObject> query(String rawQuery, int page, String hints) {
        String term = sanitize(rawQuery);
        if (term.isEmpty() || term.length() > 240 || page < 1 || page > MAX_PAGE) {
            return CompletableFuture.completedFuture(
                    message(
                            "invalid_request",
                            "请输入 1 至 240 字符的中文名、英文名、物品/生物 ID 或机制关键词，页码范围 1 至 20。"));
        }
        List<String> filters = parseFilters(hints);
        ThreadPoolExecutor pool = worker();
        var future = new CompletableFuture<JsonObject>();
        try {
            pool.execute(
                    () -> {
                        try {
                            future.complete(runQuery(term, page, filters));
                        } catch (Throwable failed) {
                            future.complete(message("unavailable", "知识图谱查询暂不可用，请改用本服实时工具核查。"));
                        }
                    });
        } catch (RejectedExecutionException busy) {
            return CompletableFuture.completedFuture(
                    message("unavailable", "知识图谱查询队列已满，请稍后再试或使用实时工具。"));
        }
        return future.orTimeout(QUERY_TIMEOUT_SECONDS + 2L, TimeUnit.SECONDS)
                .exceptionally(
                        ex -> {
                            Throwable cause =
                                    ex instanceof java.util.concurrent.CompletionException
                                                    && ex.getCause() != null
                                            ? ex.getCause()
                                            : ex;
                            if (cause instanceof java.util.concurrent.TimeoutException) {
                                JsonObject timeout =
                                        message("timeout", "知识图谱检索超时，请缩小关键词范围或改用实时工具。");
                                timeout.addProperty("time_limit_reached", true);
                                return timeout;
                            }
                            return message("unavailable", "知识图谱查询未完成。");
                        });
    }

    /** Closes the isolated driver classloader and worker pool when the server stops. */
    public static void close() {
        ThreadPoolExecutor currentPool;
        URLClassLoader currentLoader;
        synchronized (LOCK) {
            currentPool = executor;
            executor = null;
            currentLoader = driverLoader;
            driverLoader = null;
            sqliteDriver = null;
            loadedDriverPath = null;
            loadedDriverMtime = -1L;
            cachedCatalog = null;
        }
        if (currentPool != null) currentPool.shutdownNow();
        if (currentLoader != null) {
            try {
                currentLoader.close();
            } catch (IOException ignored) {
                // Best-effort resource cleanup on shutdown.
            }
        }
    }

    private static ThreadPoolExecutor worker() {
        ThreadPoolExecutor current = executor;
        if (current != null && !current.isShutdown()) return current;
        synchronized (LOCK) {
            if (executor == null || executor.isShutdown()) {
                var pool =
                        new ThreadPoolExecutor(
                                1,
                                2,
                                60L,
                                TimeUnit.SECONDS,
                                new ArrayBlockingQueue<>(16),
                                runnable -> {
                                    Thread thread = new Thread(runnable, "wenzhou-kb-reader");
                                    thread.setDaemon(true);
                                    return thread;
                                });
                pool.allowCoreThreadTimeOut(true);
                executor = pool;
            }
            return executor;
        }
    }

    static Path kbDirectory() {
        String override = System.getProperty("wenzhouai.kb.dir", "").strip();
        if (!override.isEmpty()) return Path.of(override);
        try {
            return FMLPaths.CONFIGDIR.get().resolve("wenzhouai").resolve("kb");
        } catch (Throwable outsideForge) {
            return Path.of("config", "wenzhouai", "kb");
        }
    }

    private static Driver resolveDriver(Path kbDir) throws Exception {
        Path jar = findDriverJar(kbDir);
        if (jar == null) {
            // Fallback: allow environments where sqlite-jdbc is already on the classpath.
            try {
                Class<?> cls = Class.forName("org.sqlite.JDBC");
                return (Driver) cls.getDeclaredConstructor().newInstance();
            } catch (Throwable missing) {
                return null;
            }
        }
        long mtime = Files.getLastModifiedTime(jar).toMillis();
        synchronized (LOCK) {
            if (sqliteDriver != null
                    && jar.equals(loadedDriverPath)
                    && mtime == loadedDriverMtime) {
                return sqliteDriver;
            }
            URLClassLoader previous = driverLoader;
            URLClassLoader fresh =
                    new URLClassLoader(
                            new URL[] {jar.toUri().toURL()},
                            WzKnowledgeGraph.class.getClassLoader());
            Class<?> cls = Class.forName("org.sqlite.JDBC", true, fresh);
            Driver driver = (Driver) cls.getDeclaredConstructor().newInstance();
            driverLoader = fresh;
            sqliteDriver = driver;
            loadedDriverPath = jar;
            loadedDriverMtime = mtime;
            if (previous != null) {
                try {
                    previous.close();
                } catch (IOException ignored) {
                }
            }
            return driver;
        }
    }

    private static Path findDriverJar(Path kbDir) {
        if (!Files.isDirectory(kbDir)) return null;
        try (Stream<Path> stream = Files.list(kbDir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(
                            path -> {
                                String name =
                                        path.getFileName().toString().toLowerCase(Locale.ROOT);
                                return name.startsWith("sqlite-jdbc") && name.endsWith(".jar");
                            })
                    .max(Comparator.comparing(path -> path.getFileName().toString()))
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Connection openReadOnly(Driver driver, Path dbPath) throws SQLException {
        URI fileUri = dbPath.toAbsolutePath().normalize().toUri();
        String rawPath = fileUri.getRawPath();
        String url = "jdbc:sqlite:file:" + rawPath + "?mode=ro&immutable=1";
        Properties props = new Properties();
        props.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
        Connection conn = driver.connect(url, props);
        if (conn == null) throw new SQLException("SQLite driver refused read-only URI");
        return conn;
    }

    private static ModCatalog loadModCatalog(Connection conn, Path dbPath) throws SQLException {
        long mtime = -1L;
        try {
            mtime = Files.getLastModifiedTime(dbPath).toMillis();
        } catch (IOException ignored) {
        }
        long aliasVer = ALIAS_VERSION.get();
        CachedCatalog current = cachedCatalog;
        if (current != null
                && dbPath.equals(current.path)
                && mtime == current.mtime
                && aliasVer == current.aliasVersion) {
            return current.catalog;
        }
        Set<String> modIds = new HashSet<>();
        Map<String, String> modNames = new HashMap<>();
        Map<String, Set<String>> aliasToMods = new HashMap<>();
        try (PreparedStatement ps =
                        prepare(conn, "SELECT mod_id, COALESCE(mod_name,'') FROM mods");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString(1);
                if (id == null || id.isBlank()) continue;
                String lowerId = id.strip().toLowerCase(Locale.ROOT);
                String name = rs.getString(2) == null ? "" : rs.getString(2).strip();
                modIds.add(lowerId);
                modNames.put(lowerId, name);
                addCatalogAlias(aliasToMods, lowerId, lowerId);
                if (!name.isEmpty()) {
                    addCatalogAlias(aliasToMods, name, lowerId);
                }
            }
        }
        for (var entry : BUILTIN_MOD_ALIASES.entrySet()) {
            if (modIds.contains(entry.getValue())) {
                addCatalogAlias(aliasToMods, entry.getKey(), entry.getValue());
            }
        }
        for (var entry : RUNTIME_MOD_ALIASES.entrySet()) {
            for (String modId : entry.getValue()) {
                if (modIds.contains(modId)) {
                    addCatalogAlias(aliasToMods, entry.getKey(), modId);
                }
            }
        }
        ModCatalog built = new ModCatalog(modIds, modNames, aliasToMods);
        cachedCatalog = new CachedCatalog(built, dbPath, mtime, aliasVer);
        return built;
    }

    private static void addCatalogAlias(
            Map<String, Set<String>> map, String rawAlias, String modId) {
        String key = normalizeModAlias(rawAlias);
        if (key.length() < 2) return;
        map.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(modId);
    }

    private static JsonObject runQuery(String term, int page, List<String> filters) {
        return runQuery(term, page, filters, PAGE_SIZE);
    }

    private static JsonObject runQuery(String term, int page, List<String> filters, int pageSize) {
        Path kbDir = kbDirectory();
        Path dbPath = kbDir.resolve("knowledge.db");
        if (!Files.isRegularFile(dbPath)) {
            return message("unavailable", "当前服务器未挂载整合包知识图谱数据库，请直接使用本服实时工具查询。");
        }
        Driver driver;
        try {
            driver = resolveDriver(kbDir);
        } catch (Exception failed) {
            return message("unavailable", "知识图谱只读驱动加载失败，请改用本服实时工具。");
        }
        if (driver == null) {
            return message("unavailable", "当前服务器缺少 SQLite 只读驱动，无法查阅知识图谱，请改用本服实时工具。");
        }

        long started = System.nanoTime();
        try (Connection conn = openReadOnly(driver, dbPath)) {
            ModCatalog catalog = loadModCatalog(conn, dbPath);
            ParsedQuery pq = parseQuery(catalog, term, filters);

            // Avoid a broad substring search for a complete sentence before trying its subject.
            String subject = questionSubject(pq.cleanTerm);
            NodeLookup nodeLookup = null;
            if (!subject.equals(pq.cleanTerm) && subject.length() >= 2) {
                List<NodeRow> exact = findHardAnchorNodes(conn, pq);
                if (!exact.isEmpty()) {
                    nodeLookup = new NodeLookup(exact, true);
                } else {
                    ParsedQuery shorter = parseQuery(catalog, subject, filters);
                    exact = findHardAnchorNodes(conn, shorter);
                    if (!exact.isEmpty()
                            && (pq.modScope == null || pq.modScope.equals(shorter.modScope))) {
                        nodeLookup = new NodeLookup(exact, true);
                        pq = shorter;
                    } else if (pq.modScope == null
                            && (shorter.modScope != null && shorter.subjectTokens.isEmpty()
                                    || SOURCE_INTENT.matcher(term).find()
                                            && term.matches(".*(?:获取|获得)(?:途径|方式|方法)[？?。]*$"))) {
                        // A category such as a deck of cards need not be an exact item name.
                        pq = shorter;
                    }
                }
            }
            // Resolve a quest request only against exact names. Preserve names containing
            // conjunctions, and never silently discard an unknown half of a comparison.
            if (nodeLookup == null && pq.modScope == null && !subject.equals(pq.cleanTerm)) {
                String topic =
                        subject.replaceFirst("^(?:方寸史诗[· ：:]*)", "")
                                .replaceFirst("(?:的)?(?:任务|展位|成就)$", "")
                                .strip();
                if (!topic.equals(subject) || topic.matches(".*[和与、及].*")) {
                    List<NodeRow> quests = questAnchors(conn, topic);
                    if (!quests.isEmpty()) nodeLookup = new NodeLookup(quests, true);
                }
            }
            if (nodeLookup == null) nodeLookup = findNodes(conn, pq);
            List<NodeRow> matchedNodes = nodeLookup.nodes;
            List<EdgeRow> collected = new ArrayList<>();
            Set<Long> seenEdgeIds = new LinkedHashSet<>();

            // Stage 1: Direct 1-hop edges for matched nodes
            if (!matchedNodes.isEmpty()) {
                for (EdgeRow edge : findOneHopEdges(conn, matchedNodes)) {
                    if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                }
            }
            int directEdgeCount = collected.size();

            // Stage 2: Text search across edges (mod-scoped & keywords-aware) when direct edges are
            // sparse or lack non-recipe mechanics. Avoid polluting a pinpoint hard-anchor hit that
            // already has mechanic edges.
            boolean hasDirectMechanic = hasMechanicEdge(collected);
            if (!nodeLookup.anchored || !hasDirectMechanic || collected.size() < pageSize) {
                if (matchedNodes.size() < 2 || collected.size() < pageSize || !hasDirectMechanic) {
                    for (EdgeRow edge : findTextEdges(conn, pq, matchedNodes)) {
                        if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                    }
                }
            }

            // Stage 3: Workstation operation guides for special non-vanilla recipe_types
            List<EdgeRow> workstationGuides = findWorkstationGuides(conn, collected, seenEdgeIds);
            if (!workstationGuides.isEmpty()) {
                List<EdgeRow> merged = new ArrayList<>(workstationGuides.size() + collected.size());
                merged.addAll(workstationGuides);
                merged.addAll(collected);
                collected = merged;
            }

            // Stage 4: Variant-to-family & small-mod general mechanic fallback (fixes the 29.6%
            // zero-direct-edge items without polluting large mods)
            String fallbackType = "";
            String targetMod = resolvePrimaryMod(pq, matchedNodes);
            boolean needModFallback =
                    targetMod != null
                            && !"minecraft".equals(targetMod)
                            && (directEdgeCount == 0
                                    || collected.isEmpty()
                                    || (!hasMechanicEdge(collected) && !filters.isEmpty()));
            if (needModFallback) {
                FallbackResult fb =
                        findModMechanicFallback(
                                conn,
                                targetMod,
                                pq,
                                matchedNodes,
                                seenEdgeIds,
                                collected.isEmpty());
                if (!fb.edges.isEmpty()) {
                    for (EdgeRow edge : fb.edges) {
                        if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                    }
                    fallbackType = fb.kind;
                }
            }

            // Stage 5: Keywords-driven recall rescue when primary search returned 0 edges.
            // Without a modScope, require >= 2 distinct keywords so a single generic word like
            // "掉落" cannot pull random unrelated mod entries.
            if (collected.isEmpty()
                    && !filters.isEmpty()
                    && (targetMod != null || filters.size() >= 2)) {
                for (EdgeRow edge : findKeywordEdges(conn, filters, targetMod)) {
                    if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                }
                if (!collected.isEmpty() && fallbackType.isEmpty()) {
                    fallbackType = "keyword_recall";
                }
            }

            // Directory signpost: when direct edges were 0 or fallback fired, list core nodes in
            // the same mod that actually hold mechanic edges so the model can jump straight to them
            List<RelatedNode> relatedNodes = List.of();
            if (targetMod != null
                    && !"minecraft".equals(targetMod)
                    && (directEdgeCount == 0 || !fallbackType.isEmpty() || collected.isEmpty())) {
                relatedNodes = findRelatedModNodes(conn, targetMod, pq, matchedNodes);
            }

            // Fishing targets often belong to a different namespace than their catch rules.
            // Merge before pagination without displacing the normal search for other intents.
            List<EdgeRow> catches = findCatchRules(conn, term, pq);
            Set<Long> focused = new LinkedHashSet<>();
            for (EdgeRow row : catches) focused.add(row.edgeId);
            if (!focused.isEmpty()) {
                collected.removeIf(row -> focused.contains(row.edgeId));
                collected.addAll(0, catches);
                fallbackType = "";
            } else if (!nodeLookup.anchored && !FISHING_INTENT.matcher(term).find()) {
                // A rarity mentioned in a catch requirement is weaker evidence than the
                // mechanic of the rarity itself. Keep those reverse references available.
                collected.sort(
                        Comparator.comparing(
                                row ->
                                        row.detailJson.contains("\"fish_item\"")
                                                && row.detailJson.contains("rarity_count")));
            }

            if (catches.isEmpty() && matchedNodes.size() == 1) {
                String target = matchedNodes.get(0).nodeId;
                String request = term + " " + String.join(" ", filters);
                boolean copy = request.contains("复制");
                boolean shop = request.contains("商店") || request.contains("购买");
                if (copy || shop) {
                    for (EdgeRow row : collected) {
                        if (target.equals(row.dstId)
                                && ((copy && row.detailJson.contains("\"self_input_count\""))
                                        || (shop && row.srcId.startsWith("shop:")))) {
                            focused.add(row.edgeId);
                        }
                    }
                    if (!focused.isEmpty()) {
                        Set<String> targets = Set.of(target);
                        collected.sort(
                                Comparator.comparingInt(
                                        row ->
                                                isTargetOverride(row, targets)
                                                        ? 0
                                                        : focused.contains(row.edgeId) ? 1 : 2));
                    }
                }
            }

            if (nodeLookup.anchored && focused.isEmpty() && !matchedNodes.isEmpty()) {
                Set<String> anchors = new LinkedHashSet<>();
                for (NodeRow node : matchedNodes) anchors.add(node.nodeId);
                String request = term + " " + String.join(" ", filters);
                boolean craft = CRAFT_INTENT.matcher(request).find();
                boolean obtain = craft || SOURCE_INTENT.matcher(request).find();
                // When both alternatives exist, expose them together on short item previews.
                boolean alternatives =
                        collected.stream()
                                        .anyMatch(
                                                row ->
                                                        anchors.contains(row.dstId)
                                                                && row.srcId.startsWith("shop:"))
                                && collected.stream()
                                        .anyMatch(
                                                row ->
                                                        anchors.contains(row.dstId)
                                                                && row.srcId.startsWith("quest:")
                                                                && row.summary.startsWith(
                                                                        "【FTB奖励"));
                boolean drops =
                        request.contains("掉什么")
                                || request.contains("掉落物")
                                || filters.contains("掉落");
                // Intent words act on the result type. A quest requiring an item may
                // contain “获取” verbatim while the actual source just states the action.
                if (!filters.isEmpty() && (obtain || drops)) {
                    for (EdgeRow row : collected) {
                        if (isTargetOverride(row, anchors)) continue;
                        if (drops
                                && anchors.contains(row.srcId)
                                && "DROP_LOOT".equals(row.relType)
                                && !row.detailJson.contains("\"biome_blacklist\""))
                            focused.add(row.edgeId);
                        if (obtain
                                && anchors.contains(row.dstId)
                                && evidenceRank(row, anchors, craft, true, false, false) <= 4)
                            focused.add(row.edgeId);
                    }
                }
                collected.sort(
                        Comparator.comparingInt(
                                row ->
                                        evidenceRank(
                                                row, anchors, craft, obtain, drops, alternatives)));
            }

            if (!nodeLookup.anchored && focused.isEmpty() && !matchedNodes.isEmpty()) {
                // Only promote a category overview for its own name, never unrelated
                // reverse references from a fuzzy search.
                String label = pq.cleanTerm;
                collected.sort(
                        Comparator.comparingInt(
                                row ->
                                        row.detailJson.contains("\"category_guide\":true")
                                                        && row.summary.startsWith(
                                                                "【" + label + "获取】")
                                                ? 0
                                                : 1));
            }

            // Deduplicate repeated multi-ingredient summaries for the same recipe/mechanic.
            List<EdgeRow> deduped = deduplicateEdges(collected);
            if (nodeLookup.anchored
                    && filters.isEmpty()
                    && focused.isEmpty()
                    && deduped.size() > pageSize) {
                // An item may have more uses than sources. Fill a lower slot only if
                // the corresponding direct drop would otherwise be off the first page.
                Set<String> anchors = new LinkedHashSet<>();
                for (NodeRow n : matchedNodes) anchors.add(n.nodeId);
                int slot = Math.min(4, pageSize - 1);
                int promoted = 0;
                for (int i = pageSize; i < deduped.size() && slot < pageSize; i++) {
                    EdgeRow row = deduped.get(i);
                    if (!"DROP_LOOT".equals(row.relType)
                            || !row.srcId.startsWith("entity:")
                            || !row.dstId.startsWith("item:")
                            || !anchors.contains(row.dstId)
                            || row.detailJson.contains("\"biome_blacklist\"")
                            || row.detailJson.contains("\"removed_loot\"")) continue;
                    while (slot < pageSize
                            && (isTargetOverride(deduped.get(slot), anchors)
                                    || directGuide(deduped.get(slot), anchors))) slot++;
                    if (slot < pageSize) {
                        deduped.add(slot++, deduped.remove(i));
                        if (++promoted == 2) break;
                    }
                }
            }
            boolean filterApplied = false;
            boolean filterFallback = false;
            List<EdgeRow> active = deduped;
            if (!filters.isEmpty() && fallbackType.isEmpty()) {
                // Keep overrides only for the target itself, never for unrelated fuzzy matches.
                Set<String> targets = new LinkedHashSet<>();
                if (nodeLookup.anchored || matchedNodes.size() == 1) {
                    for (NodeRow node : matchedNodes) targets.add(node.nodeId);
                }
                for (EdgeRow row : catches) targets.add(row.dstId);
                List<EdgeRow> narrowed = new ArrayList<>();
                for (EdgeRow row : deduped) {
                    boolean match = focused.contains(row.edgeId) || matchesFilters(row, filters);
                    if (match || isTargetOverride(row, targets) || directGuide(row, targets))
                        narrowed.add(row);
                    filterApplied |= match;
                }
                if (filterApplied) {
                    active = narrowed;
                } else if (!deduped.isEmpty()) {
                    filterFallback = true;
                }
            }

            int total = active.size();
            int start = (page - 1) * pageSize;
            if (page > 1 && start >= total) {
                return message("invalid_page", "页码超出当前知识图谱结果范围。");
            }
            int end = Math.min(total, start + pageSize);
            List<EdgeRow> slice = start < end ? active.subList(start, end) : List.of();

            Map<String, String> nameCache = loadChineseNames(conn, matchedNodes, slice);

            boolean foundAnything = !matchedNodes.isEmpty() || total > 0 || !relatedNodes.isEmpty();
            JsonObject result = new JsonObject();
            result.addProperty("status", foundAnything ? "live" : "not_found");
            result.addProperty("query", term);
            result.addProperty("page", page);
            result.addProperty("total", total);
            result.addProperty("node_count", matchedNodes.size());
            result.addProperty("more", end < total);
            result.addProperty("elapsed_ms", (System.nanoTime() - started) / 1_000_000L);
            if (targetMod != null) result.addProperty("mod_scope", targetMod);
            if (!fallbackType.isEmpty()) result.addProperty("fallback", fallbackType);
            if (filterApplied) result.addProperty("filtered", true);
            if (filterFallback) {
                result.addProperty("filter_fallback", true);
                result.addProperty("message", "关键词筛选无精确命中，已回退展示该主题最核心的图谱关系；可换关键词或翻页查看。");
            } else if (!foundAnything) {
                result.addProperty("message", "知识图谱中未找到与该词匹配的节点或机制边，请尝试更短的核心词或使用实时工具。");
            } else if ("mod_family_mechanic".equals(fallbackType)) {
                result.addProperty(
                        "message",
                        "该具体变体在图谱中无独立直连边，已按词根与关键词自动召回同模组（"
                                + targetMod
                                + "）的关联家族机制；如还需查具体载体/工作站，可优先查阅 related_nodes 中的核心词条。");
            } else if ("mod_general_mechanic".equals(fallbackType)) {
                result.addProperty(
                        "message",
                        "该具体变体在图谱中无独立直连边，已自动附上同模组（"
                                + targetMod
                                + "）的核心通用机制与核心词条目录（related_nodes），可据此直接作答或进一步查阅。");
            } else if ("keyword_recall".equals(fallbackType)) {
                result.addProperty(
                        "message", "主查询词未直接命中词条，以下为仅按 keywords 宽泛召回的参考机制，请核对目标对象是否一致，勿张冠李戴。");
            } else if (total == 0 && !relatedNodes.isEmpty()) {
                result.addProperty(
                        "message",
                        "该具体变体在图谱中无独立直连边，已列出同模组（"
                                + targetMod
                                + "）记载机制最多的核心词条（related_nodes）；可优先查这些核心词条，若仍缺少细节再用实时工具核实。");
            } else {
                result.addProperty(
                        "message", "已按查询意图返回本服知识图谱，先核对目标ID、关系方向和当前覆盖规则。不同ID分别判断，条件缺失或证据冲突时补查实时工具。");
            }

            JsonArray nodesArr = new JsonArray();
            for (NodeRow n : matchedNodes) {
                JsonObject obj = new JsonObject();
                obj.addProperty("id", n.nodeId);
                obj.addProperty("type", n.nodeType);
                if (!n.nameZh.isEmpty()) obj.addProperty("name_zh", stripNoise(n.nameZh));
                if (!n.nameEn.isEmpty()) obj.addProperty("name_en", n.nameEn);
                nodesArr.add(obj);
            }
            result.add("nodes", nodesArr);

            JsonArray edgesArr = new JsonArray();
            for (EdgeRow e : slice) {
                JsonObject obj = new JsonObject();
                obj.addProperty("rel_type", e.relType);
                obj.addProperty("confidence", e.confidence);
                obj.addProperty("src", formatEndpoint(e.srcId, nameCache));
                obj.addProperty("dst", formatEndpoint(e.dstId, nameCache));
                obj.addProperty("summary", truncate(e.summary, MAX_SUMMARY_CHARS));
                appendCompactDetail(obj, e.detailJson);
                if (!e.sourceRef.isEmpty()) obj.addProperty("source_ref", e.sourceRef);
                if (!e.scope.isEmpty()) obj.addProperty("scope", e.scope);
                edgesArr.add(obj);
            }
            result.add("edges", edgesArr);

            if (!relatedNodes.isEmpty()) {
                JsonArray relArr = new JsonArray();
                for (RelatedNode rn : relatedNodes) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("id", rn.nodeId);
                    if (!rn.nameZh.isEmpty()) obj.addProperty("name_zh", stripNoise(rn.nameZh));
                    if (!rn.nameEn.isEmpty()) obj.addProperty("name_en", rn.nameEn);
                    obj.addProperty("mechanic_edges", rn.mechanicCount);
                    relArr.add(obj);
                }
                result.add("related_nodes", relArr);
            }
            return result;
        } catch (SQLException failed) {
            return message("unavailable", "知识图谱读取异常，请改用本服实时工具核查。");
        }
    }

    private static ParsedQuery parseQuery(ModCatalog catalog, String term, List<String> filters) {
        String cleanTerm = stripNoise(term);
        List<String> tokens = splitSearchTokens(cleanTerm);
        String modScope = null;
        Set<Integer> modTokenIndices = new HashSet<>();

        // 1. Explicit resource ID namespace (e.g. displaydelight:plated_cookie)
        for (int i = 0; i < tokens.size(); i++) {
            Matcher m = RESOURCE_ID_TOKEN.matcher(tokens.get(i).toLowerCase(Locale.ROOT));
            if (m.matches()) {
                String ns = m.group(1);
                if (!NODE_PREFIXES.contains(ns) && catalog.modIds.contains(ns)) {
                    modScope = ns;
                    break;
                }
            }
        }

        // 2. Exact mod_id or Chinese/English mod alias token (check 2-word spans then 1-word)
        if (modScope == null) {
            for (int i = 0; i + 1 < tokens.size(); i++) {
                String pair = normalizeModAlias(tokens.get(i) + " " + tokens.get(i + 1));
                String matched = catalog.uniqueModForAlias(pair);
                if (matched != null) {
                    modScope = matched;
                    modTokenIndices.add(i);
                    modTokenIndices.add(i + 1);
                    break;
                }
            }
        }
        if (modScope == null) {
            for (int i = 0; i < tokens.size(); i++) {
                String key = normalizeModAlias(tokens.get(i));
                if (catalog.modIds.contains(key)) {
                    modScope = key;
                    modTokenIndices.add(i);
                    break;
                }
                String matched = catalog.uniqueModForAlias(key);
                if (matched != null) {
                    modScope = matched;
                    modTokenIndices.add(i);
                    break;
                }
            }
        }

        List<String> subjectTokens = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (!modTokenIndices.contains(i)) subjectTokens.add(tokens.get(i));
        }

        // Extract Latin & CJK contiguous spans so bilingual queries like "Ennegel Block 恩内格尔方块"
        // can anchor on the exact English or Chinese phrase without failing AND.
        List<String> latinSpans = new ArrayList<>();
        Matcher lm = LATIN_SPAN.matcher(cleanTerm);
        while (lm.find()) {
            String span = lm.group().strip();
            if (span.length() >= 3) latinSpans.add(span);
        }
        List<String> cjkSpans = new ArrayList<>();
        Matcher cm = CJK_SPAN.matcher(cleanTerm);
        while (cm.find()) {
            String span = cm.group().strip();
            if (span.length() >= 2) cjkSpans.add(span);
        }

        return new ParsedQuery(
                cleanTerm, tokens, subjectTokens, modScope, filters, latinSpans, cjkSpans);
    }

    private static NodeLookup findNodes(Connection conn, ParsedQuery pq) throws SQLException {
        // 1. Hard-anchor pass: exact node_id, resource path, exact English/Chinese name or alias.
        List<NodeRow> anchored = findHardAnchorNodes(conn, pq);
        if (!anchored.isEmpty()) {
            return new NodeLookup(anchored, true);
        }

        Map<String, NodeRow> found = new LinkedHashMap<>();

        // 2. Mod-scoped search first when a mod is explicitly named (e.g. "丰饶盛宴 蜡烛",
        //    "displaydelight 曲奇 拼盘", or pure-mod query "丰饶盛宴"/"暮色森林") so vanilla items
        //    never drown out the requested mod.
        if (pq.modScope != null) {
            if (pq.subjectTokens.isEmpty()) {
                findTopModNodes(conn, pq.modScope, found);
                return new NodeLookup(new ArrayList<>(found.values()), false);
            }
            findModScopedNodes(conn, pq.modScope, pq.subjectTokens, found);
            if (!found.isEmpty()) {
                return new NodeLookup(new ArrayList<>(found.values()), false);
            }
        }

        List<String> searchTokens = pq.subjectTokens.isEmpty() ? pq.tokens : pq.subjectTokens;
        String effectiveTerm = String.join(" ", searchTokens);

        // 3. Multi-token AND match (includes aliases & mod_name)
        if (found.size() < MAX_NODES && searchTokens.size() >= 2) {
            StringBuilder where = new StringBuilder();
            for (int i = 0; i < searchTokens.size(); i++) {
                if (i > 0) where.append(" AND ");
                where.append(
                        "(n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                                + " COALESCE(n.aliases,'') LIKE ? ESCAPE '\\' OR n.node_id LIKE ?"
                                + " ESCAPE '\\' OR n.mod_id LIKE ? ESCAPE '\\' OR"
                                + " COALESCE(m.mod_name,'') LIKE ? ESCAPE '\\')");
            }
            String multiSql =
                    "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                            + " COALESCE(n.name_en,''), COALESCE(n.aliases,'') FROM nodes n LEFT"
                            + " JOIN mods m ON m.mod_id = n.mod_id WHERE "
                            + where
                            + " ORDER BY "
                            + (pq.modScope != null
                                    ? "CASE WHEN n.mod_id = ? THEN 0 ELSE 1 END, "
                                    : "")
                            + "CASE n.node_type WHEN 'entity' THEN 0 WHEN 'item' THEN 1 WHEN"
                            + " 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(n.name_zh,"
                            + " n.node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, multiSql)) {
                int p = 1;
                for (String tk : searchTokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    for (int k = 0; k < 6; k++) ps.setString(p++, pat);
                }
                if (pq.modScope != null) ps.setString(p++, pq.modScope);
                ps.setInt(p, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            }
        }

        // 4. Trigram FTS5 (already indexes aliases & mod_id)
        String ftsTerm = quoteFtsQuery(effectiveTerm);
        if (found.size() < MAX_NODES
                && ftsTerm != null
                && effectiveTerm.codePointCount(0, effectiveTerm.length()) >= 3) {
            String ftsSql =
                    "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                            + " COALESCE(n.name_en,''), COALESCE(n.aliases,'') FROM nodes_fts f"
                            + " JOIN nodes n ON n.node_id = f.node_id WHERE nodes_fts MATCH ?"
                            + " ORDER BY "
                            + (pq.modScope != null
                                    ? "CASE WHEN n.mod_id = ? THEN 0 ELSE 1 END, "
                                    : "")
                            + "CASE WHEN n.name_zh = ? THEN 0 WHEN n.node_id LIKE ? ESCAPE '\\'"
                            + " THEN 1 ELSE 2 END, CASE n.node_type WHEN 'entity' THEN 0 WHEN"
                            + " 'item' THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END,"
                            + " LENGTH(COALESCE(n.name_zh, n.node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, ftsSql)) {
                int p = 1;
                ps.setString(p++, ftsTerm);
                if (pq.modScope != null) ps.setString(p++, pq.modScope);
                ps.setString(p++, effectiveTerm);
                ps.setString(p++, "%:" + escapeLike(effectiveTerm));
                ps.setInt(p, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            } catch (SQLException ignored) {
                // Fall back to LIKE search below if FTS syntax is rejected.
            }
        }

        // 5. LIKE fallback (essential for 1-2 char Chinese terms like "女仆", "森蚺", "焰魔", "蜡烛"
        //    and aliases)
        if (found.size() < MAX_NODES && searchTokens.size() <= 1 && !effectiveTerm.isEmpty()) {
            String pat = "%" + escapeLike(effectiveTerm) + "%";
            String likeSql =
                    "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                            + " COALESCE(name_en,''), COALESCE(aliases,'') FROM nodes WHERE name_zh"
                            + " LIKE ? ESCAPE '\\' OR name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(aliases,'') LIKE ? ESCAPE '\\' OR node_id LIKE ? ESCAPE"
                            + " '\\' ORDER BY "
                            + (pq.modScope != null
                                    ? "CASE WHEN mod_id = ? THEN 0 ELSE 1 END, "
                                    : "")
                            + "CASE WHEN name_zh = ? THEN 0 WHEN name_zh LIKE ? ESCAPE '\\' THEN 1"
                            + " ELSE 2 END, CASE node_type WHEN 'entity' THEN 0 WHEN 'item' THEN 1"
                            + " WHEN 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(name_zh,"
                            + " node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, likeSql)) {
                int p = 1;
                ps.setString(p++, pat);
                ps.setString(p++, pat);
                ps.setString(p++, pat);
                ps.setString(p++, pat);
                if (pq.modScope != null) ps.setString(p++, pq.modScope);
                ps.setString(p++, effectiveTerm);
                ps.setString(p++, escapeLike(effectiveTerm) + "%");
                ps.setInt(p, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            }
        }

        // 6. Relaxed multi-token scoring fallback (fixed mod_scope priority + aliases included)
        if (found.isEmpty() && pq.tokens.size() >= 2) {
            findRelaxedScoredNodes(conn, pq, found);
        }

        return new NodeLookup(new ArrayList<>(found.values()), false);
    }

    /**
     * Locks pinpoint anchors (exact node_id, resource path, exact English/Chinese name or alias)
     * before any fuzzy multi-token AND can zero out bilingual queries such as {@code
     * "undergardendelight:indigo_mushroom_colony 靛蓝蘑菇群"} or {@code "Ennegel Block 恩内格尔方块"}.
     */
    private static List<NodeRow> findHardAnchorNodes(Connection conn, ParsedQuery pq)
            throws SQLException {
        Map<String, NodeRow> found = new LinkedHashMap<>();

        // A. Resource ID tokens (exact, prefixed, and growth-stage stripped like _0/_1/_2)
        for (String token : pq.tokens) {
            String lower = token.toLowerCase(Locale.ROOT);
            Matcher rm = RESOURCE_ID_TOKEN.matcher(lower);
            if (rm.matches()) {
                String stripped = rm.group(1) + ":" + rm.group(2);
                queryExactId(conn, lower, found);
                queryExactId(conn, stripped, found);
                if (found.isEmpty() && STAGE_SUFFIX.matcher(rm.group(2)).find()) {
                    String basePath = STAGE_SUFFIX.matcher(rm.group(2)).replaceFirst("");
                    queryExactId(conn, rm.group(1) + ":" + basePath, found);
                }
            }
        }
        if (!found.isEmpty()) return new ArrayList<>(found.values());

        // B. Full cleaned term exact match (node_id / name_zh / name_en / PUA-cleaned / alias).
        //    If the query is purely a mod name (subjectTokens empty), skip so findTopModNodes runs.
        if (pq.modScope == null || !pq.subjectTokens.isEmpty()) {
            queryExactNameOrAlias(conn, pq.cleanTerm, pq.modScope, pq.modScope != null, found);
            if (!found.isEmpty()) return new ArrayList<>(found.values());
        }

        // C. Individual snake_case resource path tokens (ONLY subject tokens — never mod_id tokens
        //    like "touhou_little_maid" — and excluding node_type='mod' so "mod:xxx" never hijacks
        //    a scoped query like "touhou_little_maid 蛋糕").
        List<String> anchorSubject = pq.subjectTokens;
        for (String token : anchorSubject) {
            String lower = token.toLowerCase(Locale.ROOT);
            if (SNAKE_PATH_TOKEN.matcher(lower).matches() && lower.length() >= 4) {
                queryPathSuffix(conn, lower, pq.modScope, found);
                if (found.isEmpty() && STAGE_SUFFIX.matcher(lower).find()) {
                    queryPathSuffix(
                            conn, STAGE_SUFFIX.matcher(lower).replaceFirst(""), pq.modScope, found);
                }
            }
        }
        if (!found.isEmpty()) return new ArrayList<>(found.values());

        // D. Contiguous English / CJK phrase spans from bilingual queries (e.g. "Ennegel Block"
        //    inside "Ennegel Block 恩内格尔方块"). When modScope is explicitly specified (e.g.
        //    "bountifulfares 蜡烛"), strictly constrain anchors inside modScope so vanilla items
        //    like minecraft:candle never hijack the mod-scoped query.
        if (pq.tokens.size() >= 2 && (pq.modScope == null || !pq.subjectTokens.isEmpty())) {
            boolean strictMod = pq.modScope != null;
            for (String span : pq.latinSpans) {
                if (!span.equalsIgnoreCase(pq.cleanTerm)
                        && (pq.modScope == null || !span.equalsIgnoreCase(pq.modScope))) {
                    queryExactNameOrAlias(conn, span, pq.modScope, strictMod, found);
                }
            }
            for (String span : pq.cjkSpans) {
                if (!span.equals(pq.cleanTerm)
                        && span.length() >= 2
                        && (pq.modScope == null || pq.subjectTokens.contains(span))) {
                    queryExactNameOrAlias(conn, span, pq.modScope, strictMod, found);
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    private static void queryExactId(Connection conn, String id, Map<String, NodeRow> found)
            throws SQLException {
        String sql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                        + " COALESCE(name_en,''), COALESCE(aliases,'') FROM nodes WHERE node_id = ?"
                        + " OR node_id IN ('item:' || ?, 'entity:' || ?, 'mechanic:' || ?,"
                        + " 'loot:' || ?) ORDER BY CASE node_type WHEN 'entity' THEN 0 WHEN 'item'"
                        + " THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END LIMIT ?";
        try (PreparedStatement ps = prepare(conn, sql)) {
            for (int i = 1; i <= 5; i++) ps.setString(i, id);
            ps.setInt(6, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
    }

    private static void queryPathSuffix(
            Connection conn, String path, String modScope, Map<String, NodeRow> found)
            throws SQLException {
        String suffix = "%:" + escapeLike(path);
        String sql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                    + " COALESCE(name_en,''), COALESCE(aliases,'') FROM nodes WHERE node_type !="
                    + " 'mod' AND node_id LIKE ? ESCAPE '\\'"
                        + (modScope != null ? " AND mod_id = ?" : "")
                        + " ORDER BY CASE node_type WHEN 'entity' THEN 0 WHEN 'item' THEN 1 WHEN"
                        + " 'mechanic' THEN 2 ELSE 3 END LIMIT ?";
        try (PreparedStatement ps = prepare(conn, sql)) {
            int p = 1;
            ps.setString(p++, suffix);
            if (modScope != null) ps.setString(p++, modScope);
            ps.setInt(p, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
    }

    private static void queryExactNameOrAlias(
            Connection conn,
            String phrase,
            String modScope,
            boolean strictMod,
            Map<String, NodeRow> found)
            throws SQLException {
        String clean = stripNoise(phrase);
        if (clean.isEmpty()) return;
        String lower = clean.toLowerCase(Locale.ROOT);
        String prefixPat = escapeLike(clean) + "%";
        String containsPat = "%" + escapeLike(clean) + "%";
        String sql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                    + " COALESCE(name_en,''), COALESCE(aliases,'') FROM nodes WHERE node_type !="
                    + " 'mod' AND "
                        + (strictMod && modScope != null ? "mod_id = ? AND " : "")
                        + "(name_zh = ? OR LOWER(name_en) = ? OR name_zh LIKE ? ESCAPE '\\' OR"
                        + " COALESCE(aliases,'') LIKE ? ESCAPE '\\') ORDER BY "
                        + (!strictMod && modScope != null
                                ? "CASE WHEN mod_id = ? THEN 0 ELSE 1 END, "
                                : "")
                        + "CASE WHEN name_zh = ? OR LOWER(name_en) = ? OR COALESCE(aliases,'') = ?"
                        + " THEN 0 WHEN COALESCE(aliases,'') LIKE ? ESCAPE '\\' THEN 1 ELSE 2 END,"
                        + " LENGTH(COALESCE(name_zh, node_id)) ASC, CASE node_type WHEN 'entity'"
                        + " THEN 0 WHEN 'item' THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END LIMIT 200";
        try (PreparedStatement ps = prepare(conn, sql)) {
            int p = 1;
            if (strictMod && modScope != null) ps.setString(p++, modScope);
            ps.setString(p++, clean);
            ps.setString(p++, lower);
            ps.setString(p++, prefixPat);
            ps.setString(p++, containsPat);
            if (!strictMod && modScope != null) ps.setString(p++, modScope);
            ps.setString(p++, clean);
            ps.setString(p++, lower);
            ps.setString(p++, clean);
            ps.setString(p, containsPat);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) {
                    String zh = stripNoise(rs.getString(4));
                    String en = rs.getString(5) == null ? "" : rs.getString(5).strip();
                    String aliases = rs.getString(6) == null ? "" : rs.getString(6);
                    boolean exactMatch =
                            zh.equalsIgnoreCase(clean)
                                    || en.equalsIgnoreCase(clean)
                                    || exactAliasMatch(aliases, clean);
                    if (exactMatch) addNode(found, rs);
                }
            }
        }
    }

    private static boolean exactAliasMatch(String aliases, String target) {
        if (aliases == null || aliases.isBlank()) return false;
        for (String piece : ALIAS_SPLIT.split(aliases)) {
            if (stripNoise(piece).equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private static void findModScopedNodes(
            Connection conn,
            String modScope,
            List<String> subjectTokens,
            Map<String, NodeRow> found)
            throws SQLException {
        // First try strict AND inside the mod
        StringBuilder andWhere = new StringBuilder("mod_id = ?");
        for (int i = 0; i < subjectTokens.size(); i++) {
            andWhere.append(
                    " AND (name_zh LIKE ? ESCAPE '\\' OR name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(aliases,'') LIKE ? ESCAPE '\\' OR node_id LIKE ? ESCAPE"
                            + " '\\')");
        }
        String andSql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                        + " COALESCE(name_en,''), COALESCE(aliases,'') FROM nodes WHERE "
                        + andWhere
                        + " ORDER BY CASE node_type WHEN 'entity' THEN 0 WHEN 'item' THEN 1 WHEN"
                        + " 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(name_zh, node_id)) ASC"
                        + " LIMIT ?";
        try (PreparedStatement ps = prepare(conn, andSql)) {
            int p = 1;
            ps.setString(p++, modScope);
            for (String tk : subjectTokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 4; k++) ps.setString(p++, pat);
            }
            ps.setInt(p, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
        if (!found.isEmpty() || subjectTokens.size() < 2) return;

        // Relaxed OR scoring inside the requested mod (e.g. "displaydelight 曲奇 拼盘" hits "盘装曲奇"!)
        StringBuilder scoreExpr = new StringBuilder();
        StringBuilder anyOr = new StringBuilder();
        for (int i = 0; i < subjectTokens.size(); i++) {
            if (i > 0) {
                scoreExpr.append(" + ");
                anyOr.append(" OR ");
            }
            scoreExpr.append(
                    "(CASE WHEN name_zh LIKE ? ESCAPE '\\' OR name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(aliases,'') LIKE ? ESCAPE '\\' OR node_id LIKE ? ESCAPE"
                            + " '\\' THEN 3 ELSE 0 END)");
            anyOr.append(
                    "(name_zh LIKE ? ESCAPE '\\' OR name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(aliases,'') LIKE ? ESCAPE '\\' OR node_id LIKE ? ESCAPE"
                            + " '\\')");
        }
        String orSql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                        + " COALESCE(name_en,''), COALESCE(aliases,''), ("
                        + scoreExpr
                        + ") AS sc FROM nodes WHERE mod_id = ? AND ("
                        + anyOr
                        + ") ORDER BY sc DESC, CASE node_type WHEN 'entity' THEN 0 WHEN 'item'"
                        + " THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(name_zh,"
                        + " node_id)) ASC LIMIT ?";
        try (PreparedStatement ps = prepare(conn, orSql)) {
            int p = 1;
            for (String tk : subjectTokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 4; k++) ps.setString(p++, pat);
            }
            ps.setString(p++, modScope);
            for (String tk : subjectTokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 4; k++) ps.setString(p++, pat);
            }
            ps.setInt(p, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
    }

    private static void findTopModNodes(
            Connection conn, String modScope, Map<String, NodeRow> found) throws SQLException {
        String sql =
                "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                        + " COALESCE(n.name_en,''), COALESCE(n.aliases,'') FROM nodes n LEFT JOIN"
                        + " (SELECT dst_id AS nid, COUNT(*) AS cnt FROM edges WHERE mod_id = ? AND"
                        + " rel_type != 'CRAFT_PROCESS' GROUP BY dst_id) e ON e.nid = n.node_id"
                        + " WHERE n.mod_id = ? AND n.node_type IN ('item','entity') ORDER BY"
                        + " COALESCE(e.cnt, 0) DESC, LENGTH(COALESCE(n.name_zh, n.node_id)) ASC"
                        + " LIMIT ?";
        try (PreparedStatement ps = prepare(conn, sql)) {
            ps.setString(1, modScope);
            ps.setString(2, modScope);
            ps.setInt(3, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
    }

    private static void findRelaxedScoredNodes(
            Connection conn, ParsedQuery pq, Map<String, NodeRow> found) throws SQLException {
        List<String> tokens = pq.tokens;
        StringBuilder scoreExpr = new StringBuilder();
        StringBuilder nameHitExpr = new StringBuilder();
        StringBuilder anyOr = new StringBuilder();
        if (pq.modScope != null) {
            scoreExpr.append("(CASE WHEN n.mod_id = ? THEN 10 ELSE 0 END) + ");
        }
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                scoreExpr.append(" + ");
                nameHitExpr.append(" + ");
                anyOr.append(" OR ");
            }
            scoreExpr.append(
                    "(CASE WHEN n.name_zh = ? OR LOWER(n.name_en) = LOWER(?) THEN 8 WHEN"
                            + " n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(n.aliases,'') LIKE ? ESCAPE '\\' OR n.node_id LIKE ?"
                            + " ESCAPE '\\' THEN 3 WHEN n.mod_id LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(m.mod_name,'') LIKE ? ESCAPE '\\' THEN 2 ELSE 0 END)");
            nameHitExpr.append(
                    "(CASE WHEN n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(n.aliases,'') LIKE ? ESCAPE '\\' OR n.node_id LIKE ?"
                            + " ESCAPE '\\' THEN 1 ELSE 0 END)");
            anyOr.append(
                    "(n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                            + " COALESCE(n.aliases,'') LIKE ? ESCAPE '\\' OR n.node_id LIKE ?"
                            + " ESCAPE '\\')");
        }
        int minScore = pq.modScope != null ? 3 : 4;
        String relaxedSql =
                "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                        + " COALESCE(n.name_en,''), COALESCE(n.aliases,''), ("
                        + scoreExpr
                        + ") AS score FROM nodes n LEFT JOIN mods m ON m.mod_id = n.mod_id WHERE ("
                        + anyOr
                        + ") AND ("
                        + nameHitExpr
                        + ") >= 1 AND ("
                        + scoreExpr
                        + ") >= "
                        + minScore
                        + " ORDER BY score DESC, CASE n.node_type WHEN 'entity' THEN 0 WHEN 'item'"
                        + " THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(n.name_zh,"
                        + " n.node_id)) ASC LIMIT ?";
        try (PreparedStatement ps = prepare(conn, relaxedSql)) {
            int p = 1;
            // SELECT scoreExpr
            if (pq.modScope != null) ps.setString(p++, pq.modScope);
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                ps.setString(p++, tk);
                ps.setString(p++, tk);
                for (int k = 0; k < 6; k++) ps.setString(p++, pat);
            }
            // WHERE anyOr
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 4; k++) ps.setString(p++, pat);
            }
            // WHERE nameHitExpr
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 4; k++) ps.setString(p++, pat);
            }
            // WHERE scoreExpr >= minScore
            if (pq.modScope != null) ps.setString(p++, pq.modScope);
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                ps.setString(p++, tk);
                ps.setString(p++, tk);
                for (int k = 0; k < 6; k++) ps.setString(p++, pat);
            }
            ps.setInt(p, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
            }
        }
    }

    private static List<EdgeRow> findWorkstationGuides(
            Connection conn, List<EdgeRow> collected, Set<Long> seenEdgeIds) throws SQLException {
        Set<String> guideNodeIds = new LinkedHashSet<>();
        for (EdgeRow e : collected) {
            if (!"CRAFT_PROCESS".equals(e.relType)
                    || e.detailJson == null
                    || !e.detailJson.contains("\"recipe_type\"")) continue;
            try {
                JsonElement parsed = JsonParser.parseString(e.detailJson);
                if (!parsed.isJsonObject()) continue;
                String rt = WzData.string(parsed.getAsJsonObject(), "recipe_type").strip();
                int colon = rt.indexOf(':');
                if (colon <= 0 || colon >= rt.length() - 1) continue;
                String ns = rt.substring(0, colon);
                String path = rt.substring(colon + 1);
                if ("minecraft".equals(ns) || "forge".equals(ns) || "kubejs".equals(ns)) continue;
                guideNodeIds.add("mechanic:" + ns + ":rt_" + path.replace('/', '_'));
                if (guideNodeIds.size() >= 3) break;
            } catch (RuntimeException ignored) {
                // Skip non-standard detail payloads.
            }
        }
        if (guideNodeIds.isEmpty()) return List.of();
        String placeholders =
                String.join(",", java.util.Collections.nCopies(guideNodeIds.size(), "?"));
        String sql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,'') FROM edges WHERE src_id IN ("
                        + placeholders
                        + ") ORDER BY edge_id ASC LIMIT 6";
        List<EdgeRow> guides = new ArrayList<>();
        try (PreparedStatement ps = prepare(conn, sql)) {
            int i = 1;
            for (String nid : guideNodeIds) ps.setString(i++, nid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    EdgeRow row = readEdge(rs, "");
                    if (seenEdgeIds.add(row.edgeId)) guides.add(row);
                }
            }
        }
        return guides;
    }

    private static List<EdgeRow> findOneHopEdges(Connection conn, List<NodeRow> nodes)
            throws SQLException {
        String placeholders = String.join(",", java.util.Collections.nCopies(nodes.size(), "?"));
        String sql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,'') FROM edges WHERE src_id IN ("
                        + placeholders
                        + ") OR dst_id IN ("
                        + placeholders
                        + ") ORDER BY "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC LIMIT ?";
        List<EdgeRow> rows = new ArrayList<>();
        try (PreparedStatement ps = prepare(conn, sql)) {
            int idx = 1;
            for (NodeRow n : nodes) ps.setString(idx++, n.nodeId);
            for (NodeRow n : nodes) ps.setString(idx++, n.nodeId);
            ps.setInt(idx, MAX_RAW_EDGES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(readEdge(rs, ""));
            }
        }
        return rows;
    }

    private static List<EdgeRow> findTextEdges(
            Connection conn, ParsedQuery pq, List<NodeRow> matchedNodes) throws SQLException {
        List<EdgeRow> rows = new ArrayList<>();
        String modScope = resolvePrimaryMod(pq, matchedNodes);
        List<String> baseTokens = pq.subjectTokens.isEmpty() ? pq.tokens : pq.subjectTokens;
        String effectiveTerm = String.join(" ", baseTokens);

        // 1. FTS5 trigram search (scoped/prioritized by modScope when present)
        String ftsTerm = quoteFtsQuery(effectiveTerm);
        if (ftsTerm != null && effectiveTerm.codePointCount(0, effectiveTerm.length()) >= 3) {
            String sql =
                    "SELECT e.edge_id, e.src_id, e.dst_id, e.rel_type, e.summary,"
                            + " COALESCE(e.detail_json,''), e.confidence, COALESCE(e.source_ref,'')"
                            + " FROM edges_fts f JOIN edges e ON e.edge_id = f.edge_id WHERE"
                            + " edges_fts MATCH ?"
                            + (modScope != null ? " AND e.mod_id = ?" : "")
                            + " ORDER BY "
                            + priorityOrderSql("e.source_ref", "e.confidence", "e.rel_type")
                            + ", e.edge_id ASC LIMIT 120";
            try (PreparedStatement ps = prepare(conn, sql)) {
                ps.setString(1, ftsTerm);
                if (modScope != null) ps.setString(2, modScope);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(readEdge(rs, ""));
                }
                if (!rows.isEmpty()) return rows;
            } catch (SQLException ignored) {
                // Fall back to LIKE below.
            }
        }

        if (baseTokens.isEmpty()) return rows;

        // 2. LIKE AND (scoped to modScope first if available)
        queryEdgesLikeAnd(conn, baseTokens, modScope, rows);
        if (!rows.isEmpty()) return rows;
        if (modScope != null && pq.modScope == null) {
            // Only widen globally if user didn't explicitly constrain to a mod.
            queryEdgesLikeAnd(conn, baseTokens, null, rows);
            if (!rows.isEmpty()) return rows;
        }

        // 3. Relaxed multi-token edge fallback. When modScope is known, combine subjectTokens +
        //    keywords for high-precision intra-mod recall; when modScope is absent, only use
        //    baseTokens here so pure-keyword matches go through Stage 5 with the keyword_recall
        //    warning instead of masquerading as direct query hits.
        List<String> combined = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (String tk : baseTokens) {
            if (dedup.add(tk.toLowerCase(Locale.ROOT)) && combined.size() < 8) combined.add(tk);
        }
        if (modScope != null) {
            for (String kw : pq.filters) {
                if (dedup.add(kw.toLowerCase(Locale.ROOT)) && combined.size() < 8) combined.add(kw);
            }
        }
        int minHits = modScope != null ? 1 : 2;
        if (combined.size() >= minHits && (modScope != null || combined.size() >= 2)) {
            queryEdgesRelaxed(conn, combined, modScope, minHits, rows);
        }
        return rows;
    }

    private static void queryEdgesLikeAnd(
            Connection conn, List<String> tokens, String modScope, List<EdgeRow> out)
            throws SQLException {
        StringBuilder where = new StringBuilder();
        if (modScope != null) where.append("mod_id = ? AND ");
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) where.append(" AND ");
            where.append(
                    "(summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR dst_id LIKE ?"
                            + " ESCAPE '\\')");
        }
        String sql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,'') FROM edges WHERE "
                        + where
                        + " ORDER BY "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC LIMIT 80";
        try (PreparedStatement ps = prepare(conn, sql)) {
            int p = 1;
            if (modScope != null) ps.setString(p++, modScope);
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                ps.setString(p++, pat);
                ps.setString(p++, pat);
                ps.setString(p++, pat);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readEdge(rs, ""));
            }
        }
    }

    private static void queryEdgesRelaxed(
            Connection conn, List<String> tokens, String modScope, int minHits, List<EdgeRow> out)
            throws SQLException {
        StringBuilder hitScore = new StringBuilder();
        StringBuilder anyOr = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                hitScore.append(" + ");
                anyOr.append(" OR ");
            }
            hitScore.append(
                    "(CASE WHEN summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR dst_id"
                            + " LIKE ? ESCAPE '\\' THEN 1 ELSE 0 END)");
            anyOr.append(
                    "(summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR dst_id LIKE ?"
                            + " ESCAPE '\\')");
        }
        String sql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,''), ("
                        + hitScore
                        + ") AS hit_count FROM edges WHERE "
                        + (modScope != null ? "mod_id = ? AND " : "")
                        + "("
                        + anyOr
                        + ") AND ("
                        + hitScore
                        + ") >= "
                        + minHits
                        + " ORDER BY hit_count DESC, "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC LIMIT 40";
        try (PreparedStatement ps = prepare(conn, sql)) {
            int p = 1;
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                for (int k = 0; k < 3; k++) ps.setString(p++, pat);
            }
            if (modScope != null) ps.setString(p++, modScope);
            for (int pass = 0; pass < 2; pass++) {
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    for (int k = 0; k < 3; k++) ps.setString(p++, pat);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readEdge(rs, ""));
            }
        }
    }

    /**
     * Variant-to-family & small-mod general mechanic fallback:
     *
     * <ol>
     *   <li>Extracts path stems (e.g. {@code plated_cookie -> plated_, plated, plate, cookie}),
     *       CamelCase splits, CJK stems, and {@code keywords}.
     *   <li>Scores non-{@code CRAFT_PROCESS} mechanic edges within the same {@code mod_id}.
     *   <li>Returns only stem/keyword-relevant edges (up to {@link #MAX_FAMILY_EDGES}).
     *   <li>Big-mod noise guard: if no stem matched and {@code collectedEmpty}, only falls back to
     *       top general mechanics when the mod has {@code <= 35} total mechanic edges; large mods
     *       rely on {@code related_nodes} signposts instead of dumping unrelated entries.
     * </ol>
     */
    private static FallbackResult findModMechanicFallback(
            Connection conn,
            String modId,
            ParsedQuery pq,
            List<NodeRow> matchedNodes,
            Set<Long> seenEdgeIds,
            boolean collectedEmpty)
            throws SQLException {
        List<EdgeRow> candidates = new ArrayList<>();
        String sql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,'') FROM edges WHERE mod_id = ? AND"
                        + " (src_id LIKE 'mechanic:%' OR rel_type != 'CRAFT_PROCESS') ORDER BY "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC LIMIT 5000";
        try (PreparedStatement ps = prepare(conn, sql)) {
            ps.setString(1, modId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    EdgeRow row = readEdge(rs, "mod_family_mechanic");
                    if (!seenEdgeIds.contains(row.edgeId)) candidates.add(row);
                }
            }
        }
        if (candidates.isEmpty()) return new FallbackResult(List.of(), "");

        StemSet stems = extractStems(pq, matchedNodes, modId);
        record ScoredEdge(EdgeRow edge, int score, int order) {}
        List<ScoredEdge> scored = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            EdgeRow edge = candidates.get(i);
            String hay =
                    (edge.summary
                                    + " "
                                    + resourcePath(edge.srcId)
                                    + " "
                                    + resourcePath(edge.dstId)
                                    + " "
                                    + edge.detailJson)
                            .toLowerCase(Locale.ROOT);
            int score = 0;
            for (String prefix : stems.prefixStems) {
                if (hay.contains(prefix)) score += 6;
            }
            for (String kw : pq.filters) {
                if (hay.contains(kw)) score += 5;
            }
            for (String stem : stems.wordStems) {
                if (hay.contains(stem)) score += 3;
            }
            if (score > 0) scored.add(new ScoredEdge(edge, score, i));
        }

        if (!scored.isEmpty()) {
            scored.sort(
                    Comparator.comparingInt(ScoredEdge::score)
                            .reversed()
                            .thenComparingInt(ScoredEdge::order));
            List<EdgeRow> out = new ArrayList<>(Math.min(MAX_FAMILY_EDGES, scored.size()));
            for (int i = 0; i < Math.min(MAX_FAMILY_EDGES, scored.size()); i++) {
                out.add(scored.get(i).edge);
            }
            return new FallbackResult(out, "mod_family_mechanic");
        }

        // Small-mod general fallback (e.g. displaydelight has 25 mechanic edges); skip for huge
        // mods like legendary_monsters (1330) to prevent cross-entity hallucination.
        if (collectedEmpty && candidates.size() <= SMALL_MOD_MECH_THRESHOLD) {
            List<EdgeRow> out = new ArrayList<>(Math.min(MAX_GENERAL_MOD_EDGES, candidates.size()));
            for (int i = 0; i < Math.min(MAX_GENERAL_MOD_EDGES, candidates.size()); i++) {
                EdgeRow raw = candidates.get(i);
                out.add(
                        new EdgeRow(
                                raw.edgeId,
                                raw.srcId,
                                raw.dstId,
                                raw.relType,
                                raw.summary,
                                raw.detailJson,
                                raw.confidence,
                                raw.sourceRef,
                                "mod_general_mechanic"));
            }
            return new FallbackResult(out, "mod_general_mechanic");
        }
        return new FallbackResult(List.of(), "");
    }

    private static List<EdgeRow> findKeywordEdges(
            Connection conn, List<String> filters, String modScope) throws SQLException {
        List<EdgeRow> out = new ArrayList<>();
        int minHits = modScope != null ? 1 : (filters.size() >= 2 ? 2 : 1);
        queryEdgesRelaxed(conn, filters, modScope, minHits, out);
        return out;
    }

    /** Returns Top-5 core nodes in {@code modId} that hold non-recipe mechanic edges. */
    private static List<RelatedNode> findRelatedModNodes(
            Connection conn, String modId, ParsedQuery pq, List<NodeRow> matchedNodes)
            throws SQLException {
        Set<String> matchedIds = new HashSet<>();
        for (NodeRow n : matchedNodes) matchedIds.add(n.nodeId);
        StemSet stems = extractStems(pq, matchedNodes, modId);

        String sql =
                "SELECT n.node_id, COALESCE(n.name_zh,''), COALESCE(n.name_en,''), c.mc FROM ("
                        + "  SELECT nid, COUNT(*) AS mc FROM ("
                        + "    SELECT dst_id AS nid FROM edges WHERE mod_id = ? AND rel_type !="
                        + " 'CRAFT_PROCESS' AND dst_id NOT LIKE 'mechanic:%'"
                        + "    UNION ALL"
                        + "    SELECT src_id AS nid FROM edges WHERE mod_id = ? AND rel_type !="
                        + " 'CRAFT_PROCESS' AND src_id NOT LIKE 'mechanic:%'"
                        + "  ) GROUP BY nid"
                        + ") c JOIN nodes n ON n.node_id = c.nid WHERE n.mod_id = ? AND"
                        + " n.node_type IN ('item','entity') ORDER BY c.mc DESC LIMIT 2000";
        record ScoredRelated(RelatedNode node, int overlap) {}
        List<ScoredRelated> pool = new ArrayList<>();
        try (PreparedStatement ps = prepare(conn, sql)) {
            ps.setString(1, modId);
            ps.setString(2, modId);
            ps.setString(3, modId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String nid = rs.getString(1);
                    if (matchedIds.contains(nid)) continue;
                    String zh = rs.getString(2);
                    String en = rs.getString(3);
                    int mc = rs.getInt(4);
                    String hay = (resourcePath(nid) + " " + zh + " " + en).toLowerCase(Locale.ROOT);
                    int overlap = 0;
                    for (String p : stems.prefixStems) {
                        if (hay.contains(p.replace("_", ""))) overlap += 4;
                    }
                    for (String s : stems.wordStems) {
                        if (hay.contains(s)) overlap += 2;
                    }
                    for (String kw : pq.filters) {
                        if (hay.contains(kw)) overlap += 3;
                    }
                    pool.add(new ScoredRelated(new RelatedNode(nid, zh, en, mc), overlap));
                }
            }
        }
        pool.sort(
                Comparator.comparingInt(ScoredRelated::overlap)
                        .reversed()
                        .thenComparing(
                                Comparator.comparingInt((ScoredRelated r) -> r.node.mechanicCount)
                                        .reversed()));
        List<RelatedNode> out = new ArrayList<>(Math.min(MAX_RELATED_NODES, pool.size()));
        for (int i = 0; i < Math.min(MAX_RELATED_NODES, pool.size()); i++) {
            out.add(pool.get(i).node);
        }
        return out;
    }

    private static StemSet extractStems(ParsedQuery pq, List<NodeRow> matchedNodes, String modId) {
        Set<String> modParts = new HashSet<>();
        if (modId != null && !modId.isEmpty()) {
            modParts.add(modId);
            for (String mp : modId.toLowerCase(Locale.ROOT).split("[_.-]+")) {
                if (!mp.isEmpty()) modParts.add(mp);
            }
        }
        Set<String> prefixStems = new LinkedHashSet<>();
        Set<String> wordStems = new LinkedHashSet<>();
        for (NodeRow n : matchedNodes) {
            String path = resourcePath(n.nodeId);
            String[] parts = path.toLowerCase(Locale.ROOT).split("[_./-]+");
            if (parts.length >= 2
                    && parts[0].length() >= 3
                    && !STOP_STEMS.contains(parts[0])
                    && !modParts.contains(parts[0])) {
                prefixStems.add(parts[0] + "_");
                addEnglishStemVariants(parts[0], modParts, wordStems);
            }
            for (String part : parts) {
                addEnglishStemVariants(part, modParts, wordStems);
            }
            addCjkStems(stripNoise(n.nameZh), wordStems);
        }
        for (String tk : pq.subjectTokens) {
            // If token is a resource ID (modid:path), extract stems only from its path part so
            // namespace words (e.g. "legendary", "monsters") never match every edge in that mod.
            String target = tk.contains(":") ? resourcePath(tk) : tk;
            String decamel =
                    target.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
            for (String part : decamel.split("[_./:-]+")) {
                addEnglishStemVariants(part, modParts, wordStems);
            }
            addCjkStems(target, wordStems);
        }
        return new StemSet(prefixStems, wordStems);
    }

    private static String resourcePath(String nodeOrId) {
        if (nodeOrId == null) return "";
        int lastColon = nodeOrId.lastIndexOf(':');
        return lastColon >= 0 ? nodeOrId.substring(lastColon + 1) : nodeOrId;
    }

    private static void addEnglishStemVariants(
            String raw, Set<String> modParts, Set<String> wordStems) {
        if (raw == null
                || raw.length() < 4
                || STOP_STEMS.contains(raw)
                || modParts.contains(raw)
                || NODE_PREFIXES.contains(raw)) return;
        wordStems.add(raw);
        if (raw.endsWith("ed") && raw.length() >= 5) {
            String base = raw.substring(0, raw.length() - 1); // plated -> plate
            if (base.length() >= 4 && !STOP_STEMS.contains(base) && !modParts.contains(base))
                wordStems.add(base);
        } else if (raw.endsWith("s") && !raw.endsWith("ss") && raw.length() >= 5) {
            String singular = raw.substring(0, raw.length() - 1); // ambushers -> ambusher
            if (singular.length() >= 4
                    && !STOP_STEMS.contains(singular)
                    && !modParts.contains(singular)) {
                wordStems.add(singular);
            }
        }
    }

    private static void addCjkStems(String text, Set<String> stems) {
        if (text == null || text.isBlank()) return;
        Matcher m = CJK_SPAN.matcher(text);
        while (m.find()) {
            String seg = m.group().replaceAll("\\s+", "");
            if (seg.length() >= 2 && seg.length() <= 6 && !CJK_STOP_STEMS.contains(seg)) {
                stems.add(seg);
            }
            if (seg.length() >= 4) {
                // e.g. "盘装曲奇" -> "盘装", "曲奇" (skipping generic suffixes like "方块"/"头盔")
                String head = seg.substring(0, 2);
                String tail = seg.substring(seg.length() - 2);
                if (!CJK_STOP_STEMS.contains(head)) stems.add(head);
                if (!CJK_STOP_STEMS.contains(tail)) stems.add(tail);
            }
        }
    }

    private static String resolvePrimaryMod(ParsedQuery pq, List<NodeRow> matchedNodes) {
        if (pq.modScope != null) return pq.modScope;
        for (NodeRow n : matchedNodes) {
            if (!n.modId.isEmpty() && !"minecraft".equals(n.modId)) return n.modId;
        }
        return matchedNodes.isEmpty() || matchedNodes.get(0).modId.isEmpty()
                ? null
                : matchedNodes.get(0).modId;
    }

    private static boolean hasMechanicEdge(List<EdgeRow> edges) {
        for (EdgeRow e : edges) {
            if (!"CRAFT_PROCESS".equals(e.relType)) return true;
        }
        return false;
    }

    private static JsonObject message(String status, String text) {
        JsonObject result = new JsonObject();
        result.addProperty("status", status);
        result.addProperty("message", text);
        return result;
    }

    private static String priorityOrderSql(String sourceRefCol, String confCol, String relCol) {
        return "CASE "
                + "WHEN "
                + sourceRefCol
                + " LIKE 'server:kubejs/%' OR "
                + sourceRefCol
                + " = 'server:config/badmobs-common.toml' THEN 0 "
                + "WHEN "
                + confCol
                + " = 'llm_extracted' THEN 1 "
                + "WHEN "
                + sourceRefCol
                + " LIKE 'server:%' THEN 2 "
                + "WHEN "
                + relCol
                + " != 'CRAFT_PROCESS' THEN 3 "
                + "ELSE 4 END";
    }

    private static List<EdgeRow> deduplicateEdges(List<EdgeRow> edges) {
        List<EdgeRow> out = new ArrayList<>(edges.size());
        Set<String> seen = new LinkedHashSet<>();
        for (EdgeRow e : edges) {
            String compact = e.summary.replaceAll("\\s+", "");
            if (compact.length() > 120) compact = compact.substring(0, 120);
            String key = e.relType + "|" + e.confidence + "|" + compact;
            if (seen.add(key)) out.add(e);
        }
        return out;
    }

    private static final Pattern COURTESY = Pattern.compile("^(?:请问|我想问一下|我想知道|问一下|麻烦问一下)[，,\\s]*");
    private static final Pattern QUESTION_PREFIX =
            Pattern.compile(
                    "^(?:(?:怎么|如何|怎样|在哪[里儿]?|从哪[里儿]?)(?:才能|可以|能)?(?:完成|达成|做出|制作|合成|获得|获取|拿到|找到|解锁|钓到|钓|种植|复制)|(?:打|击杀|杀)(?:什么|哪种|哪个)(?:怪物?|生物|敌人|怪兽|Boss)(?:可以|会|能|才会|才)?(?:掉落|掉|爆|出|获得)|(?:谁|什么怪物?|哪种生物|哪些怪物?|哪些生物)(?:能|会|可以)?(?:掉落|掉|爆|出)|我想(?:制作|做|合成)|做(?=.+(?:要用|需要))|how"
                        + " (?:do i|to) (?:get|craft|make|find) )\\s*",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern QUESTION_SUFFIX =
            Pattern.compile(
                    "(?:(?:怎么|如何|怎样|从哪[里儿]?|在哪[里儿]?)(?:才能|可以|能)?(?:完成|达成|做|制作|合成|获得|获取|复制|解锁|拿到|弄|种|种植|钓|钓到|找|使用|用|做出来|来的?)|能用吗|能做吗|能合成吗|掉什么|掉落物|(?:的)?(?:获得|获取)(?:方式|途径|方法)|(?:的)?(?:达成|完成|解锁)条件(?:是什么|有哪些)?|(?:的)?(?:合成)?(?:配方|材料|做法)(?:是什么|有哪些|是啥)?|(?:要用|需要)(?:啥|什么|哪些)|[，,](?:要|需要|得用)(?:哪些|什么|啥)(?:材料|原料|东西)|哪里有|在哪[里儿]?|在哪[里儿]?能找到)(?:呢|啊|呀|吗)?$");
    private static final Pattern END_PUNCTUATION = Pattern.compile("[？?。]+$");
    private static final Pattern CRAFT_INTENT =
            Pattern.compile("怎么做|制作|合成|配方|材料|做法|要用|\\b(?:craft|make)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SOURCE_INTENT =
            Pattern.compile(
                    "获得|获取|怎么弄|哪里有|怎么拿|从哪|会掉|掉落|什么怪|哪种生物|哪些怪|哪些生物|谁掉|\\b(?:get|find)\\b",
                    Pattern.CASE_INSENSITIVE);

    private static List<NodeRow> questAnchors(Connection conn, String topic) throws SQLException {
        Map<String, NodeRow> found = new LinkedHashMap<>();
        if (topic.length() < 2) return List.of();
        queryExactNameOrAlias(conn, topic, null, false, found);
        if (found.isEmpty()) {
            String[] parts = topic.split("[和与、及]", -1);
            if (parts.length < 2 || parts.length > 4) return List.of();
            for (String part : parts) {
                if (part.strip().length() < 2) return List.of();
                Map<String, NodeRow> group = new LinkedHashMap<>();
                queryExactNameOrAlias(conn, part.strip(), null, false, group);
                if (group.keySet().stream().noneMatch(WzKnowledgeGraph::questTarget))
                    return List.of();
                found.putAll(group);
            }
        }
        return found.values().stream().filter(n -> questTarget(n.nodeId)).limit(MAX_NODES).toList();
    }

    private static boolean questTarget(String id) {
        return id.startsWith("quest:") || id.startsWith("mechanic:pixelmcmanager:chronicle_");
    }

    private static boolean directGuide(EdgeRow row, Set<String> anchors) {
        return anchors.contains(row.dstId) && row.detailJson.contains("\"direct_guide\":true");
    }

    private static String questionSubject(String term) {
        String body = END_PUNCTUATION.matcher(term).replaceFirst("").strip();
        body = COURTESY.matcher(body).replaceFirst("");
        body = QUESTION_PREFIX.matcher(body).replaceFirst("");
        return QUESTION_SUFFIX.matcher(body).replaceFirst("").strip();
    }

    // Stable ordering. A direct result is stronger evidence of acquisition than an
    // ingredient, reverse reference, or a workstation used by an unrelated recipe.
    private static int evidenceRank(
            EdgeRow row,
            Set<String> anchors,
            boolean craft,
            boolean obtain,
            boolean drops,
            boolean alternatives) {
        if (isTargetOverride(row, anchors)) return 0;
        if (directGuide(row, anchors))
            return row.detailJson.contains("\"continuation\":true") ? 2 : 1;
        boolean source = anchors.contains(row.srcId);
        boolean target = anchors.contains(row.dstId);
        // A creature and an item can share a display name. Keep their direct drop
        // visible even in a short preview. Prefer server replacements to old tables.
        if (target
                && "DROP_LOOT".equals(row.relType)
                && row.srcId.startsWith("entity:")
                && !row.detailJson.contains("\"biome_blacklist\"")) {
            if (obtain) {
                if (row.detailJson.contains("\"removed_loot\"")) return 3;
                if (!craft && row.sourceRef.startsWith("server:kubejs/")) return 1;
                return craft ? 3 : 2;
            }
        }
        if (drops
                && source
                && "DROP_LOOT".equals(row.relType)
                && !row.detailJson.contains("\"biome_blacklist\"")) return 1;
        if (target && craft && "CRAFT_PROCESS".equals(row.relType))
            return row.sourceRef.startsWith("server:kubejs/") ? 1 : 2;

        if ((source || target) && row.detailJson.contains("\"evidence_role\"")) {
            if (target || !obtain) return 3;
        }
        if ((obtain || alternatives)
                && target
                && !source
                && (row.srcId.startsWith("shop:")
                        || (row.srcId.startsWith("quest:") && row.summary.startsWith("【FTB奖励"))))
            return 4;
        if (row.detailJson.contains("\"removed_loot\"")) {
            return target && row.srcId.startsWith("entity:") ? 3 : 6;
        }
        if (target
                && obtain
                && !source
                && ("DROP_LOOT".equals(row.relType)
                        || "CRAFT_PROCESS".equals(row.relType)
                        || "INTERACT_TRIGGER".equals(row.relType)
                        || "WORLD_SPAWN".equals(row.relType))) return 4;
        return 5;
    }

    private static final Pattern FISHING_INTENT =
            Pattern.compile("钓|捕星者|\\bstarcatcher\\b(?!:)|\\bfishing\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CATCH_SUBJECT =
            Pattern.compile("捕星者|星钓|钓鱼|\\bstarcatcher\\b(?!:)|\\bfishing\\b|怎么钓|在哪[里儿]?钓|如何钓|[？?]");

    private static boolean isTargetOverride(EdgeRow row, Set<String> targets) {
        return "RULE_PREREQ".equals(row.relType)
                && targets.contains(row.srcId)
                && (row.detailJson.contains("\"kubejs_remove\"")
                        || row.detailJson.contains("\"pack_override\""));
    }

    private static List<EdgeRow> findCatchRules(Connection conn, String term, ParsedQuery pq)
            throws SQLException {
        String query = term.toLowerCase(Locale.ROOT);
        if (!FISHING_INTENT.matcher(query + " " + String.join(" ", pq.filters)).find())
            return List.of();
        String subject =
                CATCH_SUBJECT
                        .matcher(COURTESY.matcher(query).replaceFirst(""))
                        .replaceAll(" ")
                        .strip();
        if (subject.isEmpty()) return List.of();
        Set<String> words = new HashSet<>(List.of(subject.split("[\\s，、,]+")));
        String prefix = subject.replaceFirst("^(?:熔岩|岩浆)\\s+", "");
        boolean scoped = pq.modScope != null && !"starcatcher".equals(pq.modScope);
        List<EdgeRow> exact = new ArrayList<>();
        List<EdgeRow> partial = new ArrayList<>();
        Map<Long, String> matchedNames = new HashMap<>();
        String sql =
                "SELECT e.edge_id,e.src_id,e.dst_id,e.rel_type,e.summary,e.detail_json,"
                        + "e.confidence,COALESCE(e.source_ref,''),COALESCE(n.name_zh,''),"
                        + "COALESCE(n.aliases,'') FROM edges e JOIN nodes n ON n.node_id=e.dst_id"
                        + " WHERE e.mod_id='starcatcher' AND e.rel_type='WORLD_SPAWN'"
                        + " AND e.detail_json LIKE '%\"fish_item\"%' ORDER BY e.edge_id LIMIT 1024";
        try (PreparedStatement ps = prepare(conn, sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString(3);
                if (!id.startsWith("item:")) continue;
                id = id.substring(5);
                if (scoped && !id.startsWith(pq.modScope + ":")) continue;
                String path = id.substring(id.indexOf(':') + 1);
                boolean byId =
                        words.contains(id) || words.contains("item:" + id) || words.contains(path);
                boolean byPrefix = prefix.length() >= 5 && path.startsWith(prefix + "_");
                String longest = "";
                for (String name : ALIAS_SPLIT.split(rs.getString(9) + "|" + rs.getString(10))) {
                    name = stripNoise(name).toLowerCase(Locale.ROOT);
                    if (name.length() < 2 || name.contains(":")) continue;
                    if (name.length() > longest.length()
                            && (words.contains(name)
                                    || (name.length() >= 3 && query.contains(name)))) {
                        longest = name;
                    }
                    if (prefix.length() >= 4 && name.startsWith(prefix)) byPrefix = true;
                }
                if (byId || !longest.isEmpty()) {
                    EdgeRow edge = readEdge(rs, "");
                    exact.add(edge);
                    if (!byId) matchedNames.put(edge.edgeId, longest);
                } else if (byPrefix) {
                    partial.add(readEdge(rs, ""));
                }
            }
        }
        if (exact.isEmpty()) return partial.size() <= 4 ? partial : List.of();
        // A longer item name can contain a different, shorter item name (e.g. crab and claw).
        exact.removeIf(
                row -> {
                    String name = matchedNames.get(row.edgeId);
                    return name != null
                            && !words.contains(name)
                            && matchedNames.values().stream()
                                    .anyMatch(
                                            other ->
                                                    other.length() > name.length()
                                                            && other.contains(name));
                });
        return exact;
    }

    private static boolean matchesFilters(EdgeRow edge, List<String> filters) {
        String hay =
                (edge.summary
                                + " "
                                + edge.srcId
                                + " "
                                + edge.dstId
                                + " "
                                + edge.relType
                                + " "
                                + edge.sourceRef
                                + " "
                                + edge.detailJson)
                        .toLowerCase(Locale.ROOT);
        for (String kw : filters) {
            if (hay.contains(kw)) return true;
        }
        return false;
    }

    private static Map<String, String> loadChineseNames(
            Connection conn, List<NodeRow> nodes, List<EdgeRow> edges) throws SQLException {
        Map<String, String> map = new LinkedHashMap<>();
        for (NodeRow n : nodes) {
            String clean = stripNoise(n.nameZh);
            if (!clean.isEmpty()) map.put(n.nodeId, clean);
        }
        Set<String> missing = new LinkedHashSet<>();
        for (EdgeRow e : edges) {
            if (!map.containsKey(e.srcId)) missing.add(e.srcId);
            if (!map.containsKey(e.dstId)) missing.add(e.dstId);
        }
        if (missing.isEmpty()) return map;
        List<String> ids = new ArrayList<>(missing);
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        String sql =
                "SELECT node_id, COALESCE(name_zh,'') FROM nodes WHERE node_id IN ("
                        + placeholders
                        + ")";
        try (PreparedStatement ps = prepare(conn, sql)) {
            for (int i = 0; i < ids.size(); i++) ps.setString(i + 1, ids.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String zh = stripNoise(rs.getString(2));
                    if (!zh.isEmpty()) map.put(rs.getString(1), zh);
                }
            }
        }
        return map;
    }

    private static String formatEndpoint(String nodeId, Map<String, String> names) {
        String zh = names.get(nodeId);
        return (zh == null || zh.isEmpty()) ? nodeId : nodeId + " (" + zh + ")";
    }

    private static void appendCompactDetail(JsonObject out, String detailJson) {
        if (detailJson == null || detailJson.isBlank() || !detailJson.startsWith("{")) return;
        try {
            JsonElement parsed = JsonParser.parseString(detailJson);
            if (!parsed.isJsonObject()) return;
            JsonObject detail = parsed.getAsJsonObject();
            String cond = WzData.string(detail, "condition").strip();
            String limit = WzData.string(detail, "limit").strip();
            if (!cond.isEmpty()) out.addProperty("condition", truncate(cond, 120));
            // Older exports sometimes cut a JSON restriction mid-field. Surface the intact
            // structured data when it fits instead of treating that fragment as exhaustive.
            if ((cond.endsWith("…") || cond.length() > 120)
                    && detail.has("restrictions")
                    && detail.get("restrictions").isJsonArray()) {
                JsonArray rules = detail.getAsJsonArray("restrictions");
                if (rules.toString().length() <= 1024) out.add("restrictions", rules);
                else out.addProperty("conditions_incomplete", true);
            }
            if (!limit.isEmpty()) out.addProperty("limit", truncate(limit, 120));
        } catch (RuntimeException ignored) {
            // Skip malformed optional detail payloads.
        }
    }

    private static PreparedStatement prepare(Connection conn, String sql) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(sql);
        ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return ps;
    }

    private static void addNode(Map<String, NodeRow> map, ResultSet rs) throws SQLException {
        String id = rs.getString(1);
        if (id != null && !map.containsKey(id)) {
            map.put(
                    id,
                    new NodeRow(
                            id,
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getString(6)));
        }
    }

    private static EdgeRow readEdge(ResultSet rs, String scope) throws SQLException {
        return new EdgeRow(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                scope);
    }

    private static String sanitize(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\p{Cc}\\p{Cf}]+", " ").strip();
    }

    static String stripNoise(String raw) {
        if (raw == null) return "";
        return FORMATTING_AND_PUA.matcher(raw).replaceAll(" ").replaceAll("\\s+", " ").strip();
    }

    private static String normalizeModAlias(String raw) {
        return stripNoise(raw).toLowerCase(Locale.ROOT);
    }

    private static List<String> parseFilters(String hints) {
        if (hints == null || hints.isBlank()) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String part : stripNoise(hints).split("\\s+")) {
            String lower = part.toLowerCase(Locale.ROOT);
            if (!lower.isBlank() && seen.add(lower) && out.size() < 10) out.add(lower);
        }
        return out;
    }

    private static List<String> splitSearchTokens(String term) {
        if (term == null || term.isBlank()) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String part : term.strip().split("\\s+")) {
            String clean = part.replace("\"", "").replace("'", "").strip();
            if (!clean.isEmpty() && seen.add(clean.toLowerCase(Locale.ROOT)) && out.size() < 6) {
                out.add(clean);
            }
        }
        return out;
    }

    private static String quoteFtsQuery(String term) {
        List<String> tokens = splitSearchTokens(term);
        if (tokens.isEmpty()) return null;
        List<String> valid = new ArrayList<>();
        for (String tk : tokens) {
            if (tk.codePointCount(0, tk.length()) >= 3) valid.add("\"" + tk + "\"");
        }
        if (valid.isEmpty()) return null;
        return String.join(" AND ", valid);
    }

    private static String escapeLike(String term) {
        return term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) return text == null ? "" : text;
        return text.substring(0, maxChars - 1) + "…";
    }

    private static Map<String, String> buildBuiltinModAliases() {
        Map<String, String> m = new HashMap<>();
        m.put("丰饶盛宴", "bountifulfares");
        m.put("展示乐事", "displaydelight");
        m.put("农夫乐事", "farmersdelight");
        m.put("暮色森林", "twilightforest");
        m.put("灾变", "cataclysm");
        m.put("新生魔艺", "ars_nouveau");
        m.put("机械动力", "create");
        m.put("帕斯特之梦", "pasterdream");
        m.put("莱特曼货币", "lightmanscurrency");
        m.put("莱特曼", "lightmanscurrency");
        m.put("车万女仆", "touhou_little_maid");
        m.put("妖怪归家", "youkaishomecoming");
        m.put("亚历克斯的洞穴", "alexscaves");
        m.put("亚历克斯的生物", "alexsmobs");
        m.put("深暗之园", "undergarden");
        m.put("深暗乐事", "undergardendelight");
        m.put("深园乐事", "undergardendelight");
        m.put("天境", "aether");
        m.put("铁魔法", "irons_spellbooks");
        m.put("铁的法术书", "irons_spellbooks");
        m.put("泰拉米蒂", "terramity");
        m.put("异界终末", "enlightened_end");
        m.put("启迪末地", "enlightened_end");
        m.put("异变末地", "unusualend");
        m.put("野猎", "untamedwilds");
        m.put("水产升级", "upgrade_aquatic");
        m.put("幽匿深渊", "deeperdarker");
        m.put("蔚蓝浩空", "blue_skies");
        m.put("精妙背包", "sophisticatedbackpacks");
        m.put("精妙存储", "sophisticatedstorage");
        m.put("应用能源", "ae2");
        m.put("夸克", "quark");
        m.put("沉浸工程", "immersiveengineering");
        m.put("植物魔法", "botania");
        m.put("冰与火", "iceandfire");
        m.put("自然灵气", "naturesaura");
        m.put("自然之灵", "natures_spirit");
        m.put("诡厄巫法", "goety");
        m.put("巫术学", "hexerei");
        m.put("烘焙乐事", "bakery");
        m.put("葡园酒香", "vinery");
        m.put("烛光晚餐", "candlelight");
        m.put("草甸", "meadow");
        m.put("酿酒厂", "brewery");
        m.put("草本茶饮", "herbalbrews");
        m.put("海滩派对", "beachparty");
        m.put("收藏家的丰收", "collectorsreap");
        m.put("传奇怪物", "legendary_monsters");
        m.put("蔚蓝深海", "aquamirae");
        m.put("水色幻境", "aquamirae");
        m.put("群系丰饶", "biomeswevegone");
        m.put("森罗物语", "kaleidoscope_cookery");
        m.put("森罗厨房", "kaleidoscope_cookery");
        m.put("森罗烹饪", "kaleidoscope_cookery");
        return Map.copyOf(m);
    }

    private record CachedCatalog(ModCatalog catalog, Path path, long mtime, long aliasVersion) {}

    private record ModCatalog(
            Set<String> modIds,
            Map<String, String> modNames,
            Map<String, Set<String>> aliasToMods) {
        String uniqueModForAlias(String normalizedKey) {
            Set<String> hits = aliasToMods.get(normalizedKey);
            if (hits == null || hits.size() != 1) return null;
            return hits.iterator().next();
        }
    }

    private record ParsedQuery(
            String cleanTerm,
            List<String> tokens,
            List<String> subjectTokens,
            String modScope,
            List<String> filters,
            List<String> latinSpans,
            List<String> cjkSpans) {}

    private record NodeLookup(List<NodeRow> nodes, boolean anchored) {}

    private record FallbackResult(List<EdgeRow> edges, String kind) {}

    private record StemSet(Set<String> prefixStems, Set<String> wordStems) {}

    private record RelatedNode(String nodeId, String nameZh, String nameEn, int mechanicCount) {}

    private record NodeRow(
            String nodeId,
            String nodeType,
            String modId,
            String nameZh,
            String nameEn,
            String aliases) {}

    private record EdgeRow(
            long edgeId,
            String srcId,
            String dstId,
            String relType,
            String summary,
            String detailJson,
            String confidence,
            String sourceRef,
            String scope) {}
}
