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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
    private static final int QUERY_TIMEOUT_SECONDS = 5;
    private static final Object LOCK = new Object();

    private static volatile ThreadPoolExecutor executor;
    private static URLClassLoader driverLoader;
    private static Driver sqliteDriver;
    private static Path loadedDriverPath;
    private static long loadedDriverMtime = -1L;

    private WzKnowledgeGraph() {}

    /**
     * Fast, bounded Top-5 knowledge graph preview attached to unique {@code find_item} / {@code
     * find_entity} hits so models immediately see server KubeJS overrides and core mechanics
     * without extra tool rounds. Returns {@code null} if the external DB is absent or empty.
     */
    static JsonObject preview(String targetId) {
        String term = sanitize(targetId);
        if (term.isEmpty() || term.length() > 240) return null;
        try {
            JsonObject full = runQuery(term, 1, List.of(), PREVIEW_SIZE);
            if (!"live".equals(WzData.string(full, "status"))) return null;
            JsonArray edges = full.getAsJsonArray("edges");
            if (edges == null || edges.isEmpty()) return null;
            JsonObject compact = new JsonObject();
            compact.addProperty("total_edges", WzData.number(full, "total"));
            compact.addProperty("more", WzData.flag(full, "more"));
            compact.addProperty(
                    "note",
                    "博物星图已直接附带该词条最核心的本服魔改与源码/图鉴机制，够答可直接采用，勿再反编译复核；如需更多条目可调"
                            + " query_knowledge_graph。");
            compact.add("edges", edges);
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
        // file:///E:/path/knowledge.db ->
        // jdbc:sqlite:file:/E:/path/knowledge.db?mode=ro&immutable=1
        String rawPath = fileUri.getRawPath();
        String url = "jdbc:sqlite:file:" + rawPath + "?mode=ro&immutable=1";
        Properties props = new Properties();
        props.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
        Connection conn = driver.connect(url, props);
        if (conn == null) throw new SQLException("SQLite driver refused read-only URI");
        return conn;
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
            List<NodeRow> matchedNodes = findNodes(conn, term);
            List<EdgeRow> collected = new ArrayList<>();
            Set<Long> seenEdgeIds = new LinkedHashSet<>();

            if (!matchedNodes.isEmpty()) {
                for (EdgeRow edge : findOneHopEdges(conn, matchedNodes)) {
                    if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                }
            }
            if (matchedNodes.size() < 2 || collected.size() < pageSize) {
                for (EdgeRow edge : findTextEdges(conn, term)) {
                    if (seenEdgeIds.add(edge.edgeId)) collected.add(edge);
                }
            }

            // Auto-attach authoritative workstation operation guides for any special non-vanilla
            // recipe_types referenced by the returned CRAFT_PROCESS edges (e.g.
            // bakery:baking_station -> mechanic:bakery:rt_baking_station).
            List<EdgeRow> workstationGuides = findWorkstationGuides(conn, collected, seenEdgeIds);
            if (!workstationGuides.isEmpty()) {
                List<EdgeRow> merged = new ArrayList<>(workstationGuides.size() + collected.size());
                merged.addAll(workstationGuides);
                merged.addAll(collected);
                collected = merged;
            }

            // Deduplicate repeated multi-ingredient summaries for the same recipe/mechanic.
            List<EdgeRow> deduped = deduplicateEdges(collected);
            boolean filterApplied = false;
            boolean filterFallback = false;
            List<EdgeRow> active = deduped;
            if (!filters.isEmpty()) {
                List<EdgeRow> narrowed = new ArrayList<>();
                for (EdgeRow edge : deduped) {
                    if (matchesFilters(edge, filters)) narrowed.add(edge);
                }
                if (!narrowed.isEmpty()) {
                    active = narrowed;
                    filterApplied = true;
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

            JsonObject result = new JsonObject();
            result.addProperty(
                    "status", matchedNodes.isEmpty() && total == 0 ? "not_found" : "live");
            result.addProperty("query", term);
            result.addProperty("page", page);
            result.addProperty("total", total);
            result.addProperty("node_count", matchedNodes.size());
            result.addProperty("more", end < total);
            result.addProperty("elapsed_ms", (System.nanoTime() - started) / 1_000_000L);
            if (filterApplied) result.addProperty("filtered", true);
            if (filterFallback) {
                result.addProperty("filter_fallback", true);
                result.addProperty("message", "关键词筛选无精确命中，已回退展示该主题最核心的图谱关系；可换关键词或翻页查看。");
            } else if (matchedNodes.isEmpty() && total == 0) {
                result.addProperty("message", "知识图谱中未找到与该词匹配的节点或机制边，请尝试更短的核心词或使用实时工具。");
            } else {
                result.addProperty(
                        "message",
                        "已按优先级返回整合包知识图谱（本服 KubeJS 魔改 > 代码深度机制/官方图鉴 > 任务/商店 > 掉落生成 > 普通合成）。"
                                + "机制、交互、Boss 技能与魔改说明可直接采信；需展示配方卡或查实时余额/进度时请补调实时工具。");
            }

            JsonArray nodesArr = new JsonArray();
            for (NodeRow n : matchedNodes) {
                JsonObject obj = new JsonObject();
                obj.addProperty("id", n.nodeId);
                obj.addProperty("type", n.nodeType);
                if (!n.nameZh.isEmpty()) obj.addProperty("name_zh", n.nameZh);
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
                edgesArr.add(obj);
            }
            result.add("edges", edgesArr);
            return result;
        } catch (SQLException failed) {
            return message("unavailable", "知识图谱读取异常，请改用本服实时工具核查。");
        }
    }

    private static JsonObject message(String status, String text) {
        JsonObject result = new JsonObject();
        result.addProperty("status", status);
        result.addProperty("message", text);
        return result;
    }

    private static List<NodeRow> findNodes(Connection conn, String term) throws SQLException {
        Map<String, NodeRow> found = new LinkedHashMap<>();

        // 1. Exact ID / resource path / exact Chinese or English name
        String exactSql =
                "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                    + " COALESCE(name_en,'') FROM nodes WHERE node_id = ?    OR node_id IN ('item:'"
                    + " || ?, 'entity:' || ?, 'mechanic:' || ?, 'loot:' || ?)    OR name_zh = ?   "
                    + " OR LOWER(name_en) = LOWER(?) ORDER BY CASE node_type WHEN 'entity' THEN 0"
                    + " WHEN 'item' THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END LIMIT ?";
        try (PreparedStatement ps = prepare(conn, exactSql)) {
            ps.setString(1, term);
            ps.setString(2, term);
            ps.setString(3, term);
            ps.setString(4, term);
            ps.setString(5, term);
            ps.setString(6, term);
            ps.setString(7, term);
            ps.setInt(8, MAX_NODES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) addNode(found, rs);
            }
        }

        // 2. Multi-token AND match when query has whitespace (e.g. "bountifulfares candle" or "丰饶盛宴
        // 蜡烛")
        List<String> tokens = splitSearchTokens(term);
        if (found.size() < MAX_NODES && tokens.size() >= 2) {
            StringBuilder where = new StringBuilder();
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) where.append(" AND ");
                where.append(
                        "(n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                                + " n.node_id LIKE ? ESCAPE '\\' OR n.mod_id LIKE ? ESCAPE '\\' OR"
                                + " COALESCE(m.mod_name,'') LIKE ? ESCAPE '\\')");
            }
            String multiSql =
                    "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                            + " COALESCE(n.name_en,'') FROM nodes n LEFT JOIN mods m ON m.mod_id ="
                            + " n.mod_id WHERE "
                            + where
                            + " ORDER BY CASE n.node_type WHEN 'entity' THEN 0 WHEN 'item' THEN 1"
                            + " WHEN 'mechanic' THEN 2 ELSE 3 END, LENGTH(COALESCE(n.name_zh,"
                            + " n.node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, multiSql)) {
                int p = 1;
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    for (int k = 0; k < 5; k++) ps.setString(p++, pat);
                }
                ps.setInt(p, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            }
        }

        // 3. Trigram FTS5 for 3+ character queries
        String ftsTerm = quoteFtsQuery(term);
        if (found.size() < MAX_NODES
                && ftsTerm != null
                && term.codePointCount(0, term.length()) >= 3) {
            String ftsSql =
                    "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                        + " COALESCE(n.name_en,'') FROM nodes_fts f JOIN nodes n ON n.node_id ="
                        + " f.node_id WHERE nodes_fts MATCH ? ORDER BY CASE WHEN n.name_zh = ? THEN"
                        + " 0 WHEN n.node_id LIKE ? THEN 1 ELSE 2 END, CASE n.node_type WHEN"
                        + " 'entity' THEN 0 WHEN 'item' THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END,"
                        + " LENGTH(COALESCE(n.name_zh, n.node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, ftsSql)) {
                ps.setString(1, ftsTerm);
                ps.setString(2, term);
                ps.setString(3, "%:" + escapeLike(term));
                ps.setInt(4, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            } catch (SQLException ignored) {
                // Fall back to LIKE search below if FTS syntax is rejected.
            }
        }

        // 4. LIKE fallback (essential for 1-2 char Chinese terms like "女仆", "森蚺", "焰魔")
        if (found.size() < MAX_NODES && tokens.size() <= 1) {
            String pat = "%" + escapeLike(term) + "%";
            String likeSql =
                    "SELECT node_id, node_type, COALESCE(mod_id,''), COALESCE(name_zh,''),"
                        + " COALESCE(name_en,'') FROM nodes WHERE name_zh LIKE ? ESCAPE '\\'    OR"
                        + " name_en LIKE ? ESCAPE '\\'    OR node_id LIKE ? ESCAPE '\\' ORDER BY"
                        + " CASE WHEN name_zh = ? THEN 0 WHEN name_zh LIKE ? ESCAPE '\\' THEN 1"
                        + " ELSE 2 END,          CASE node_type WHEN 'entity' THEN 0 WHEN 'item'"
                        + " THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END,         "
                        + " LENGTH(COALESCE(name_zh, node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, likeSql)) {
                ps.setString(1, pat);
                ps.setString(2, pat);
                ps.setString(3, pat);
                ps.setString(4, term);
                ps.setString(5, escapeLike(term) + "%");
                ps.setInt(6, MAX_NODES * 2);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            }
        }

        // 5. Relaxed multi-token scoring fallback when synonyms/bilingual words made AND miss
        //    (e.g. "bakery 烘焙台 烘焙站 baking station" -> still hits bakery:baker_station "烘焙台").
        if (found.isEmpty() && tokens.size() >= 2) {
            StringBuilder scoreExpr = new StringBuilder();
            StringBuilder nameHitExpr = new StringBuilder();
            StringBuilder anyOr = new StringBuilder();
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) {
                    scoreExpr.append(" + ");
                    nameHitExpr.append(" + ");
                    anyOr.append(" OR ");
                }
                scoreExpr.append(
                        "(CASE WHEN n.name_zh = ? OR LOWER(n.name_en) = LOWER(?) THEN 6 WHEN"
                            + " n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                            + " n.node_id LIKE ? ESCAPE '\\' THEN 3 WHEN n.mod_id LIKE ? ESCAPE"
                            + " '\\' OR COALESCE(m.mod_name,'') LIKE ? ESCAPE '\\' THEN 1 ELSE 0"
                            + " END)");
                nameHitExpr.append(
                        "(CASE WHEN n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\'"
                                + " OR n.node_id LIKE ? ESCAPE '\\' THEN 1 ELSE 0 END)");
                anyOr.append(
                        "(n.name_zh LIKE ? ESCAPE '\\' OR n.name_en LIKE ? ESCAPE '\\' OR"
                                + " n.node_id LIKE ? ESCAPE '\\')");
            }
            String relaxedSql =
                    "SELECT n.node_id, n.node_type, COALESCE(n.mod_id,''), COALESCE(n.name_zh,''),"
                            + " COALESCE(n.name_en,''), ("
                            + scoreExpr
                            + ") AS score FROM nodes n LEFT JOIN mods m ON m.mod_id = n.mod_id"
                            + " WHERE ("
                            + anyOr
                            + ") AND ("
                            + nameHitExpr
                            + ") >= 1 AND ("
                            + scoreExpr
                            + ") >= 4 ORDER BY score DESC, CASE n.node_type WHEN 'entity' THEN 0"
                            + " WHEN 'item' THEN 1 WHEN 'mechanic' THEN 2 ELSE 3 END,"
                            + " LENGTH(COALESCE(n.name_zh, n.node_id)) ASC LIMIT ?";
            try (PreparedStatement ps = prepare(conn, relaxedSql)) {
                int p = 1;
                // SELECT scoreExpr
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    ps.setString(p++, tk);
                    ps.setString(p++, tk);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                }
                // WHERE anyOr
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                }
                // WHERE nameHitExpr
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                }
                // WHERE scoreExpr >= 4
                for (String tk : tokens) {
                    String pat = "%" + escapeLike(tk) + "%";
                    ps.setString(p++, tk);
                    ps.setString(p++, tk);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                    ps.setString(p++, pat);
                }
                ps.setInt(p, MAX_NODES);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && found.size() < MAX_NODES) addNode(found, rs);
                }
            }
        }

        return new ArrayList<>(found.values());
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
                    EdgeRow row = readEdge(rs);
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
                        + ") "
                        + "ORDER BY "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC "
                        + "LIMIT ?";
        List<EdgeRow> rows = new ArrayList<>();
        try (PreparedStatement ps = prepare(conn, sql)) {
            int idx = 1;
            for (NodeRow n : nodes) ps.setString(idx++, n.nodeId);
            for (NodeRow n : nodes) ps.setString(idx++, n.nodeId);
            ps.setInt(idx, MAX_RAW_EDGES);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(readEdge(rs));
            }
        }
        return rows;
    }

    private static List<EdgeRow> findTextEdges(Connection conn, String term) throws SQLException {
        List<EdgeRow> rows = new ArrayList<>();
        String ftsTerm = quoteFtsQuery(term);
        if (ftsTerm != null && term.codePointCount(0, term.length()) >= 3) {
            String sql =
                    "SELECT e.edge_id, e.src_id, e.dst_id, e.rel_type, e.summary,"
                        + " COALESCE(e.detail_json,''), e.confidence, COALESCE(e.source_ref,'')"
                        + " FROM edges_fts f JOIN edges e ON e.edge_id = f.edge_id WHERE edges_fts"
                        + " MATCH ? ORDER BY "
                            + priorityOrderSql("e.source_ref", "e.confidence", "e.rel_type")
                            + ", e.edge_id ASC "
                            + "LIMIT 120";
            try (PreparedStatement ps = prepare(conn, sql)) {
                ps.setString(1, ftsTerm);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(readEdge(rs));
                }
                if (!rows.isEmpty()) return rows;
            } catch (SQLException ignored) {
                // Fall back to LIKE below.
            }
        }
        List<String> tokens = splitSearchTokens(term);
        if (tokens.isEmpty()) return rows;
        StringBuilder where = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) where.append(" AND ");
            where.append(
                    "(summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR dst_id LIKE ?"
                            + " ESCAPE '\\')");
        }
        String likeSql =
                "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                        + " confidence, COALESCE(source_ref,'') FROM edges WHERE "
                        + where
                        + " ORDER BY "
                        + priorityOrderSql("source_ref", "confidence", "rel_type")
                        + ", edge_id ASC "
                        + "LIMIT 80";
        try (PreparedStatement ps = prepare(conn, likeSql)) {
            int p = 1;
            for (String tk : tokens) {
                String pat = "%" + escapeLike(tk) + "%";
                ps.setString(p++, pat);
                ps.setString(p++, pat);
                ps.setString(p++, pat);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(readEdge(rs));
            }
        }
        // Relaxed multi-token edge fallback: require at least 2 distinct token hits so synonyms do
        // not zero out the search while avoiding single-mod-name noise.
        if (rows.isEmpty() && tokens.size() >= 2) {
            StringBuilder hitScore = new StringBuilder();
            StringBuilder anyOr = new StringBuilder();
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) {
                    hitScore.append(" + ");
                    anyOr.append(" OR ");
                }
                hitScore.append(
                        "(CASE WHEN summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR"
                                + " dst_id LIKE ? ESCAPE '\\' THEN 1 ELSE 0 END)");
                anyOr.append(
                        "(summary LIKE ? ESCAPE '\\' OR src_id LIKE ? ESCAPE '\\' OR dst_id LIKE ?"
                                + " ESCAPE '\\')");
            }
            String relaxedSql =
                    "SELECT edge_id, src_id, dst_id, rel_type, summary, COALESCE(detail_json,''),"
                            + " confidence, COALESCE(source_ref,''), ("
                            + hitScore
                            + ") AS hit_count FROM edges WHERE ("
                            + anyOr
                            + ") AND ("
                            + hitScore
                            + ") >= 2 ORDER BY hit_count DESC, "
                            + priorityOrderSql("source_ref", "confidence", "rel_type")
                            + ", edge_id ASC LIMIT 40";
            try (PreparedStatement ps = prepare(conn, relaxedSql)) {
                int p = 1;
                for (int pass = 0; pass < 3; pass++) {
                    for (String tk : tokens) {
                        String pat = "%" + escapeLike(tk) + "%";
                        ps.setString(p++, pat);
                        ps.setString(p++, pat);
                        ps.setString(p++, pat);
                    }
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(readEdge(rs));
                }
            }
        }
        return rows;
    }

    private static String priorityOrderSql(String sourceRefCol, String confCol, String relCol) {
        return "CASE "
                + "WHEN "
                + sourceRefCol
                + " LIKE 'server:kubejs/%' THEN 0 "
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
            if (!n.nameZh.isEmpty()) map.put(n.nodeId, n.nameZh);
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
                    String zh = rs.getString(2);
                    if (zh != null && !zh.isEmpty()) map.put(rs.getString(1), zh);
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
                            rs.getString(5)));
        }
    }

    private static EdgeRow readEdge(ResultSet rs) throws SQLException {
        return new EdgeRow(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8));
    }

    private static String sanitize(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("[\\p{Cc}\\p{Cf}]+", " ").strip();
        return cleaned;
    }

    private static List<String> parseFilters(String hints) {
        if (hints == null || hints.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : hints.strip().split("\\s+")) {
            if (!part.isBlank() && out.size() < 6) out.add(part.toLowerCase(Locale.ROOT));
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

    private record NodeRow(
            String nodeId, String nodeType, String modId, String nameZh, String nameEn) {}

    private record EdgeRow(
            long edgeId,
            String srcId,
            String dstId,
            String relType,
            String summary,
            String detailJson,
            String confidence,
            String sourceRef) {}
}
