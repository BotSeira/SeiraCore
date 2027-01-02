package xyz.zcraft.seira.agent.memory;

import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.agent.ToolRegistry;
import xyz.zcraft.seira.command.Context;
import xyz.zcraft.seira.config.AgentConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static xyz.zcraft.seira.agent.memory.MemoryStore.*;

public final class MemoryService implements AutoCloseable {
    private static final Logger LOG = LogManager.getLogger(MemoryService.class);
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?:\\bmcrcon\\b|\\bbearer\\s+\\S+|\\bsk-[\\w-]{12,}|(?:password|api[_-]?key|access_token|密码|验证码)\\s*[:：=]\\s*\\S+)");
    final MemoryStore store;
    final RetrievalClient client;
    private final AgentConfig.Memory config;
    private final Predicate<String> active;
    private final ScheduledExecutorService worker =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("agent-indexer").factory());
    private final ExecutorService recalls = Executors.newVirtualThreadPerTaskExecutor();
    private LocalDate lastCleanup;

    public MemoryService(AgentConfig settings, Predicate<String> active) throws Exception {
        config = settings.memory();
        this.active = active;
        store = new MemoryStore(config);
        client = new RetrievalClient(settings, store);
    }

    public static boolean sensitive(String text) {
        return text != null && SECRET.matcher(text).find();
    }

    static String clean(String text) {
        return text.replaceAll("<@[^>]+>", "@群成员")
                .replaceAll("(?i)<qqbot-at-user\\b[^>]*>", "@群成员")
                .replaceAll("(?i)(https?://[^\\s?]+)\\?[^\\s)]+", "$1")
                .strip();
    }

    static String describe(Hit hit, Map<String, String> aliases) {
        if (hit.owner() == null) return hit.text();
        return "#" + hit.id() + " " + (hit.owner().isEmpty() ? "本群" : aliases.getOrDefault(hit.owner(), "群成员"))
                + "：" + hit.text();
    }

    public void start(ToolRegistry tools) {
        MemoryTools.register(tools, this, config.historyEnabled());
        worker.scheduleWithFixedDelay(() -> {
            try {
                indexPending();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOG.warn("Agent indexing failed", e);
            }
        }, 3, 10, TimeUnit.SECONDS);
    }

    void indexPending() throws Exception {
        if (config.historyRetentionDays() > 0 && !LocalDate.now().equals(lastCleanup)) {
            store.expire(Instant.now().minus(Duration.ofDays(config.historyRetentionDays())).toEpochMilli());
            lastCleanup = LocalDate.now();
        }
        if (!client.available()) return;
        for (String g : store.groups()) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (!enabled(g)) continue;
            if (config.historyEnabled() && config.historyEmbedding()) {
                for (int i = 0; i < config.embeddingBatchSize(); i++)
                    if (!store.chunk(g, System.currentTimeMillis())) break;
            }
            var jobs = store.pending(g, client.model(), config.embeddingBatchSize());
            if (jobs.isEmpty() || !enabled(g)) continue;
            var vectors = client.embed(g, jobs.stream().map(Job::text).toList());
            if (vectors != null && enabled(g))
                for (int i = 0; i < jobs.size(); i++) store.index(jobs.get(i), client.model(), vectors[i]);
        }
    }

    boolean historyEnabled() {
        return config.historyEnabled();
    }

    public boolean enabled(String g) {
        return active.test(g) && store.enabled(g);
    }

    public void record(String group, String mid, String sender, String name, String kind, String body, String reply) {
        if (!config.historyEnabled() || !enabled(group) || body == null || body.isBlank() || sensitive(body)) return;
        try {
            store.record(group, mid, sender, name == null || name.isBlank() || sensitive(name) ? "群成员" : clean(name),
                    kind, clean(body), reply, System.currentTimeMillis());
        } catch (SQLException e) {
            LOG.warn("Cannot save chat message", e);
        }
    }

    public int importJournal(String group, Path journal, Map<String, String> participants) throws Exception {
        if (!enabled(group) || !config.historyEnabled() || config.historyRetentionDays() > 0)
            throw new IllegalStateException(
                    "Import requires enabled history and unlimited retention (unknown legacy dates)");
        if (store.started(group))
            throw new IllegalStateException("Import before recording new messages to avoid duplicates");
        var senders = new HashMap<String, String>();
        participants.forEach((id, alias) -> senders.put(alias, id));
        int inserted = 0, lineNumber = 0;
        try (var reader = Files.newBufferedReader(journal)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                String name = "Seira", sender = null, text;
                try {
                    var entry = JsonParser.parseString(line).getAsJsonObject();
                    if (entry.has("tool_calls") || !entry.has("content") || !entry.get("content").isJsonPrimitive())
                        continue;
                    text = entry.get("content").getAsString();
                    String role = entry.get("role").getAsString();
                    if (role.equals("user")) {
                        var meta = JsonParser.parseString(text).getAsJsonObject();
                        if (!meta.has("id") || !meta.has("text")) continue;
                        String alias = meta.get("id").getAsString();
                        sender = senders.get(alias);
                        name = meta.has("nick") && meta.get("nick").isJsonPrimitive() ? meta.get("nick").getAsString()
                                : alias;
                        text = meta.get("text").getAsString();
                    } else if (!role.equals("assistant"))
                        continue;
                } catch (RuntimeException invalid) {
                    continue;
                }
                if (sensitive(text) || sensitive(name) || text.isBlank() || text.startsWith("/ai ")) continue;
                if (!enabled(group)) throw new IllegalStateException("Group disabled during import");
                inserted += store.record(
                        group, "legacy:" + lineNumber, sender, clean(name), "legacy", clean(text), null, 0);
            }
        }
        return inserted;
    }

    public void reset(String group) throws java.io.IOException {
        try {
            store.reset(group);
        } catch (SQLException e) {
            throw new java.io.IOException(e);
        }
    }

    public String command(Context c, boolean admin) throws SQLException {
        String group = c.groupId(), owner = c.senderUserId();
        String op = c.argumentCount() > 1 ? c.argument(1) : "list";
        if (op.equals("on") || op.equals("off")) {
            if (!admin) return "需要群管理员权限。";
            store.enable(group, op.equals("on"));
            return op.equals("on") ? "已恢复本群记忆和历史记录。" : "已暂停本群记忆和历史记录，已有数据保留。";
        }
        if (op.equals("status")) return store.status(group, client.model())
                + "\n向量模型：" + (client.available() ? client.model() : "未配置")
                + "，自动召回：" + (config.autoRecall() ? "开启" : "关闭");
        if (op.equals("clear") && c.argumentCount() == 2)
            return "已清除本群个人记忆 " + store.clearUser(group, owner) + " 条，不影响聊天记录。";
        if (op.equals("delete") && c.argumentCount() == 3 && c.argument(2).matches("[0-9]{1,18}"))
            return store.change(group, owner, Long.parseLong(c.argument(2)), null, null) > 0 ? "已删除。"
                    : "未找到自己的记忆。";
        if (!enabled(group)) return "本群记忆已关闭。";
        if (op.equals("list")) {
            var list = store.facts(group, owner, false, 20);
            if (list.isEmpty()) return "还没有你的个人记忆。";
            StringBuilder out = new StringBuilder("你在本群的个人记忆（最近 20 条）");
            for (var h : list) out.append("\n#").append(h.id()).append(" ").append(h.text());
            return out.toString();
        }
        return "用法：/ai memory [list|delete 编号|clear|status|on|off]";
    }

    List<Hit> search(Filter f, boolean history, boolean includeGroup, String query, String mode, int limit)
            throws SQLException, InterruptedException {
        if (!enabled(f.group()) || history && !config.historyEnabled()) return List.of();
        int candidates = Math.max(limit, config.rerankCandidates());
        if (mode.equals("time") || query.isBlank())
            return history ? store.lexical(f, "", limit) : store.facts(f.group(), f.sender(), includeGroup, limit);
        var hits = new LinkedHashMap<Long, Hit>();
        if (!mode.equals("keyword") && (!history || config.historyEmbedding()) && client.available()) {
            var vector = client.embed(f.group(), List.of(query));
            if (vector != null)
                for (var h : store.vector(f, history, includeGroup, vector[0], client.model(), candidates))
                    hits.put(h.id(), h);
        }
        if (!mode.equals("semantic") || hits.isEmpty()) {
            var lexical = history
                    ? store.lexical(f, query, candidates)
                    : store.facts(f.group(), f.sender(), includeGroup, -1)
                    .stream()
                    .filter(h -> h.text().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT)))
                    .limit(candidates)
                    .toList();
            if (!lexical.isEmpty()) {
                var ordered = new ArrayList<>(hits.values());
                hits.clear();
                for (int i = 0; i < Math.max(lexical.size(), ordered.size()); i++) {
                    if (i < lexical.size()) hits.putIfAbsent(lexical.get(i).id(), lexical.get(i));
                    if (i < ordered.size()) hits.putIfAbsent(ordered.get(i).id(), ordered.get(i));
                }
            }
        }
        var rows = hits.values().stream().limit(candidates).toList();
        if (!enabled(f.group())) return List.of();
        if (mode.equals("keyword")) return rows.stream().limit(limit).toList();
        var ranked = client.rank(f.group(), query, rows, limit, mode.equals("auto"));
        return enabled(f.group()) ? ranked : List.of();
    }

    public String recall(String group, String owner, String query, Map<String, String> aliases)
            throws InterruptedException {
        if (!config.autoRecall() || !enabled(group) || query == null || query.isBlank() || sensitive(query)) return "";
        if (clean(query).replace("@Seira", "").strip().length() < 2) return "";
        var task = recalls.submit(() -> {
            if (store.facts(group, owner, true, 1).isEmpty()) return "";
            var result = search(new Filter(group, owner, 0, Long.MAX_VALUE), false, true, clean(query), "auto",
                    config.recallLimit());
            var out = new StringBuilder();
            int budget = config.recallMaxTokens() * 3;
            for (var h : result) {
                String line = describe(h, aliases) + "\n";
                int cost = line.chars().map(ch -> ch < 128 ? 1 : 4).sum();
                if (cost > budget) continue;
                budget -= cost;
                out.append(line);
            }
            return out.toString();
        });
        try {
            var text = task.get(config.recallTimeoutSeconds(), TimeUnit.SECONDS);
            return enabled(group) ? text : "";
        } catch (TimeoutException | ExecutionException e) {
            LOG.debug("Skipping automatic memory recall: {}", e.getClass().getSimpleName());
            return "";
        } finally {
            task.cancel(true);
        }
    }

    public void close() {
        worker.shutdownNow();
        recalls.shutdownNow();
        client.close();
        try {
            store.close();
        } catch (SQLException e) {
            LOG.warn("Cannot close agent database", e);
        }
    }
}
