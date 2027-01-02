package xyz.zcraft.seira.agent.memory;

import xyz.zcraft.seira.config.AgentConfig.Memory;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

final class MemoryStore implements AutoCloseable {
    private static final String FILTER = "g=? AND (? IS NULL OR sender=?) AND ts BETWEEN ? AND ?";
    private final Connection db;
    private final String url;
    private final Memory config;
    private final Set<String> disabled = new HashSet<>();
    MemoryStore(Memory config) throws Exception {
        this.config = config;
        Path file = Path.of(config.database()).toAbsolutePath();
        Files.createDirectories(file.getParent());
        url = "jdbc:sqlite:" + file;
        db = DriverManager.getConnection(url);
        try (var s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=1000");
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            for (String ddl : List.of(
                    "CREATE TABLE IF NOT EXISTS disabled_groups(g TEXT PRIMARY KEY)",
                    "CREATE TABLE IF NOT EXISTS facts(id INTEGER PRIMARY KEY AUTOINCREMENT,g TEXT,owner TEXT,body TEXT,source TEXT,created INTEGER,updated INTEGER,model TEXT,vec BLOB,UNIQUE(g,owner,body))",
                    "CREATE TABLE IF NOT EXISTS messages(id INTEGER PRIMARY KEY AUTOINCREMENT,g TEXT,mid TEXT,sender TEXT,name TEXT,kind TEXT,body TEXT,reply TEXT,ts INTEGER,UNIQUE(g,mid))",
                    "CREATE INDEX IF NOT EXISTS msg_time ON messages(g,ts)",
                    "CREATE INDEX IF NOT EXISTS msg_sender ON messages(g,sender,ts)",
                    "CREATE INDEX IF NOT EXISTS msg_group ON messages(g,id)",
                    "CREATE TABLE IF NOT EXISTS chunks(id INTEGER PRIMARY KEY AUTOINCREMENT,g TEXT,first_id INTEGER,last_id INTEGER,model TEXT,vec BLOB,UNIQUE(g,last_id))",
                    "CREATE TABLE IF NOT EXISTS token_usage(g TEXT,day TEXT,kind TEXT,tokens INTEGER,requests INTEGER,PRIMARY KEY(g,day,kind))",
                    "CREATE VIRTUAL TABLE IF NOT EXISTS history_fts USING fts5(body,tokenize='trigram')",
                    "CREATE TRIGGER IF NOT EXISTS msg_add AFTER INSERT ON messages BEGIN INSERT INTO history_fts(rowid,body) VALUES(new.id,new.body); END",
                    "CREATE TRIGGER IF NOT EXISTS msg_del AFTER DELETE ON messages BEGIN DELETE FROM history_fts WHERE rowid=old.id; END"))
                s.execute(ddl);
            try (var rows = s.executeQuery("SELECT g FROM disabled_groups")) {
                while (rows.next()) disabled.add(rows.getString(1));
            }
        } catch (Exception e) {
            db.close();
            throw e;
        }
    }

    private static PreparedStatement query(Connection connection, String sql, Object... args) throws SQLException {
        var stmt = connection.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) stmt.setObject(i + 1, args[i]);
        return stmt;
    }

    private static String join(List<Message> rows) {
        return String.join("\n", rows.stream().map(Message::line).toList());
    }

    private PreparedStatement query(String sql, Object... args) throws SQLException {
        return query(db, sql, args);
    }

    private int update(String sql, Object... args) throws SQLException {
        try (var s = query(sql, args)) {
            return s.executeUpdate();
        }
    }

    private long number(String sql, Object... args) throws SQLException {
        try (var s = query(sql, args); var r = s.executeQuery()) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    synchronized boolean enabled(String group) {
        return !disabled.contains(group);
    }

    synchronized void enable(String group, boolean on) throws SQLException {
        if (on) {
            update("DELETE FROM disabled_groups WHERE g=?", group);
            disabled.remove(group);
        } else {
            update("INSERT OR IGNORE INTO disabled_groups VALUES(?)", group);
            disabled.add(group);
        }
    }

    synchronized int record(String g, String mid, String sender, String name, String kind, String body, String reply,
                            long ts) throws SQLException {
        if (!enabled(g) || !config.historyEnabled()) return 0;
        return update("INSERT OR IGNORE INTO messages(g,mid,sender,name,kind,body,reply,ts) VALUES(?,?,?,?,?,?,?,?)", g,
                mid == null || mid.isBlank() ? null : mid, sender, name, kind, body, reply, ts);
    }

    synchronized boolean started(String g) throws SQLException {
        return number("SELECT EXISTS(SELECT 1 FROM messages WHERE g=? AND ts>0)", g) > 0;
    }

    synchronized long save(String g, String owner, String text, String source) throws SQLException {
        if (!enabled(g)) return 0;
        long now = System.currentTimeMillis();
        update("INSERT OR IGNORE INTO facts(g,owner,body,source,created,updated) VALUES(?,?,?,?,?,?)", g, owner, text,
                source, now, now);
        return number("SELECT id FROM facts WHERE g=? AND owner=? AND body=?", g, owner, text);
    }

    synchronized int change(String g, String owner, long id, String text, String source) throws SQLException {
        if (!enabled(g)) return 0;
        if (text == null) return update("DELETE FROM facts WHERE g=? AND owner=? AND id=?", g, owner, id);
        return update(
                "UPDATE OR IGNORE facts SET body=?,source=?,updated=?,model=NULL,vec=NULL WHERE g=? AND owner=? AND id=?",
                text, source, System.currentTimeMillis(), g, owner, id);
    }

    synchronized int clearUser(String g, String owner) throws SQLException {
        return update("DELETE FROM facts WHERE g=? AND owner=?", g, owner);
    }

    synchronized void reset(String group) throws SQLException {
        db.setAutoCommit(false);
        try {
            for (String table : List.of("messages", "chunks", "facts", "token_usage"))
                update("DELETE FROM " + table + " WHERE ? IS NULL OR g=?", group, group);
            db.commit();
        } catch (SQLException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
    }

    synchronized void expire(long before) throws SQLException {
        update("DELETE FROM chunks WHERE first_id IN (SELECT id FROM messages WHERE ts<?)", before);
        update("DELETE FROM messages WHERE ts<?", before);
    }

    synchronized List<Hit> facts(String g, String owner, boolean includeGroup, int limit) throws SQLException {
        var out = new ArrayList<Hit>();
        try (var s = query(
                "SELECT id,owner,body FROM facts WHERE g=? AND (? IS NULL OR owner=? OR (? AND owner='')) ORDER BY updated DESC,id DESC LIMIT ?",
                g, owner, owner, includeGroup, limit);
             var r = s.executeQuery()) {
            while (r.next()) out.add(new Hit(r.getLong(1), r.getString(2), r.getString(3), 0, 0));
        }
        return out;
    }

    private List<Message> messages(String sql, Object... args) throws SQLException {
        var out = new ArrayList<Message>();
        try (var s = query("SELECT id,sender,name,body,ts FROM messages WHERE " + sql, args);
             var r = s.executeQuery()) {
            while (r.next())
                out.add(new Message(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)));
        }
        return out;
    }

    synchronized List<Message> around(String g, long id, int before, int after) throws SQLException {
        var rows = messages("g=? AND id<=? ORDER BY id DESC LIMIT ?", g, id, before + 1);
        if (rows.isEmpty() || rows.getFirst().id() != id) return List.of();
        Collections.reverse(rows);
        rows.addAll(messages("g=? AND id>? ORDER BY id LIMIT ?", g, id, after));
        return rows;
    }

    synchronized List<Hit> lexical(Filter f, String term, int limit) throws SQLException {
        boolean fts = term.codePointCount(0, term.length()) >= 3;
        String match = fts ? "id IN (SELECT rowid FROM history_fts WHERE history_fts MATCH ?)"
                : "instr(lower(body),lower(?))>0";
        String q = fts ? "\"" + term.replace("\"", "\"\"") + "\"" : term;
        return messages(FILTER + " AND " + match + " ORDER BY id DESC LIMIT ?", f.group, f.sender, f.sender, f.start,
                f.end, q, limit)
                .stream()
                .map(x -> new Hit(x.id, null, x.line(), x.id, 0))
                .toList();
    }

    private synchronized List<Message> range(Filter f, long start, long end) throws SQLException {
        return messages(FILTER + " AND id BETWEEN ? AND ? ORDER BY id", f.group, f.sender, f.sender, f.start, f.end,
                start, end);
    }

    List<Hit> vector(Filter f, boolean history, boolean includeGroup, float[] v, String model, int limit)
            throws SQLException {
        record Scored(Hit hit, double score) {
        }
        var best = new PriorityQueue<Scored>(Comparator.comparingDouble(Scored::score));
        String sql = history
                ? "SELECT first_id,NULL,NULL,last_id,vec FROM chunks WHERE g=? AND model=? AND EXISTS (SELECT 1 FROM messages WHERE "
                + FILTER + " AND id BETWEEN chunks.first_id AND chunks.last_id)"
                : "SELECT id,owner,body,0,vec FROM facts WHERE g=? AND model=? AND (? IS NULL OR owner=? OR (? AND owner=''))";
        try (var read = DriverManager.getConnection(url);
             var s = history ? query(read, sql, f.group, model, f.group, f.sender, f.sender, f.start, f.end)
                     : query(read, sql, f.group, model, f.sender, f.sender, includeGroup);
             var r = s.executeQuery()) {
            while (r.next()) {
                if (Thread.currentThread().isInterrupted()) return List.of();
                byte[] data = r.getBytes(5);
                if (data == null || data.length != v.length * 4) continue;
                var bytes = ByteBuffer.wrap(data);
                double score = 0;
                for (float x : v) score += x * bytes.getFloat();
                if (best.size() == limit && score <= best.element().score) continue;
                best.add(new Scored(new Hit(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), score), score));
                if (best.size() > limit) best.remove();
            }
        }
        var result = new ArrayList<Hit>();
        while (!best.isEmpty()) {
            Hit hit = best.remove().hit;
            if (history) {
                var rows = range(f, hit.id, hit.end);
                if (rows.isEmpty()) continue;
                hit = new Hit(rows.getFirst().id, null, excerpt(rows), rows.getLast().id, hit.similarity);
            }
            result.addFirst(hit);
        }
        return result;
    }

    private String excerpt(List<Message> rows) {
        String text = join(rows);
        int end = config.chunkMaxChars();
        if (text.length() <= end) return text;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    synchronized Set<String> groups() throws SQLException {
        var groups = new LinkedHashSet<String>();
        try (var s = query("SELECT DISTINCT g FROM facts UNION SELECT DISTINCT g FROM messages");
             var r = s.executeQuery()) {
            while (r.next()) groups.add(r.getString(1));
        }
        groups.removeAll(disabled);
        return groups;
    }

    synchronized boolean chunk(String g, long now) throws SQLException {
        long last = number("SELECT max(last_id) FROM chunks WHERE g=?", g);
        var fresh = messages("g=? AND id>? ORDER BY id LIMIT ?", g, last, config.chunkMessages());
        if (fresh.isEmpty()) return false;
        var rows = messages("g=? AND id<=? ORDER BY id DESC LIMIT ?", g, last, config.chunkOverlap());
        Collections.reverse(rows);
        long gap = config.chunkIdleSeconds() * 1000L;
        var first = fresh.getFirst();
        rows.removeIf(x -> first.time - x.time >= gap);
        while (!rows.isEmpty() && join(rows).length() + first.line().length() >= config.chunkMaxChars())
            rows.removeFirst();
        int chars = join(rows).length();
        boolean full = false;
        for (var row : fresh) {
            if (!rows.isEmpty() && row.time - rows.getLast().time >= gap) {
                full = true;
                break;
            }
            if (row != first && chars + 1 + row.line().length() > config.chunkMaxChars()) {
                full = true;
                break;
            }
            rows.add(row);
            chars += 1 + row.line().length();
            if (rows.size() >= config.chunkMessages() || chars >= config.chunkMaxChars()) {
                full = true;
                break;
            }
        }
        if (!full && now - rows.getLast().time < gap) return false;
        return update("INSERT OR IGNORE INTO chunks(g,first_id,last_id) VALUES(?,?,?)",
                g, rows.getFirst().id, rows.getLast().id) > 0;
    }

    synchronized List<Job> pending(String g, String model, int limit) throws SQLException {
        var jobs = new ArrayList<Job>();
        try (var s = query(
                "SELECT id,body FROM facts WHERE g=? AND model IS NOT ? ORDER BY id LIMIT ?", g, model, limit);
             var r = s.executeQuery()) {
            while (r.next()) jobs.add(new Job(false, g, r.getLong(1), r.getString(2)));
        }
        if (config.historyEnabled() && config.historyEmbedding()) {
            var filter = new Filter(g, null, 0, Long.MAX_VALUE);
            try (var s = query(
                    "SELECT id,first_id,last_id FROM chunks WHERE g=? AND model IS NOT ? ORDER BY id DESC LIMIT ?",
                    g, model, limit - jobs.size());
                 var r = s.executeQuery()) {
                while (r.next())
                    jobs.add(new Job(true, g, r.getLong(1), excerpt(range(filter, r.getLong(2), r.getLong(3)))));
            }
        }
        return jobs;
    }

    synchronized void index(Job job, String model, float[] vector) throws SQLException {
        if (!enabled(job.group)) return;
        var buffer = ByteBuffer.allocate(vector.length * 4);
        for (float x : vector) buffer.putFloat(x);
        if (job.history)
            update("UPDATE chunks SET model=?,vec=? WHERE g=? AND id=?", model, buffer.array(), job.group, job.id);
        else
            update("UPDATE facts SET model=?,vec=? WHERE g=? AND id=? AND body=?", model, buffer.array(), job.group,
                    job.id, job.text);
    }

    synchronized void usage(String g, String kind, int tokens) throws SQLException {
        update("INSERT INTO token_usage VALUES(?,?,?,?,1) ON CONFLICT(g,day,kind) DO UPDATE SET tokens=tokens+excluded.tokens,requests=requests+1",
                g, LocalDate.now().toString(), kind, tokens);
    }

    synchronized String status(String g, String model) throws SQLException {
        String monday = LocalDate.now().with(DayOfWeek.MONDAY).toString();
        return """
                本群长期记忆与历史记录：%s
                长期记忆 %,d 条，已索引 %,d 条
                历史消息 %,d 条，分块 %,d 个，已索引 %,d 个
                本周已报告用量：Embedding %,d tokens，Rerank %,d tokens（%,d 次）""".formatted(enabled(g) ? "开启" : "关闭", number("SELECT count(*) FROM facts WHERE g=?", g),
                number("SELECT count(*) FROM facts WHERE g=? AND model=?", g, model),
                number("SELECT count(*) FROM messages WHERE g=?", g),
                number("SELECT count(*) FROM chunks WHERE g=?", g),
                number("SELECT count(*) FROM chunks WHERE g=? AND model=?", g, model),
                number("SELECT sum(tokens) FROM token_usage WHERE g=? AND day>=? AND kind='embedding'", g, monday),
                number("SELECT sum(tokens) FROM token_usage WHERE g=? AND day>=? AND kind='rerank'", g, monday),
                number("SELECT sum(requests) FROM token_usage WHERE g=? AND day>=? AND kind='rerank'", g, monday));
    }

    public synchronized void close() throws SQLException {
        db.close();
    }

    record Hit(long id, String owner, String text, long end, double similarity) {
    }

    record Job(boolean history, String group, long id, String text) {
    }

    record Message(long id, String sender, String name, String text, long time) {
        String line() {
            String date = time == 0 ? "[旧归档，日期未知]"
                    : Instant.ofEpochMilli(time)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .withNano(0)
                    .toString();
            return "#" + id + " " + date + " " + name + "：" + text;
        }
    }

    record Filter(String group, String sender, long start, long end) {
    }
}
