package io.github.minecraftdb;

import com.google.gson.*;
import io.github.minecraftdb.MyAst.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Relational layer over MinecraftDB. A MySQL table is a MinecraftDB table (a room), every row is one written book whose
 * value is a JSON object of the columns. Table definitions are books in their own rooms under {@value #SCHEMA_KEY}.
 * Tables without a definition (plain key-value tables) appear as (key, value, version).
 */
final class MyEngine {
    static final String SCHEMA_KEY = "-mcdb-schema";
    static final String VERSION = "8.0.36-MinecraftDB";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    /** Storage seen by the engine. Implementations must be thread-safe; apply() runs all writes in one world tick. */
    interface Store {
        List<String> tables();
        default String validateName(String table) { return BookCodec.name(table); }
        void createTable(String table);
        void dropTable(String table);
        List<RestApi.Record> rows(String table);
        void apply(String table, List<Sql.Write> writes);
    }

    // Apply the scope at the storage boundary, including metadata, joins and subqueries.
    static Store scoped(Store backing, List<String> tables) {
        Set<String> allowed = Set.copyOf(tables);
        if (allowed.isEmpty()) throw new IllegalArgumentException("mysql.tables must list allowed tables");
        allowed.forEach(BookCodec::name);
        return new Store() {
            private void require(String table) {
                if (!allowed.contains(table)) throw new MyError(1044, "42000", "Table outside MySQL scope");
            }
            public List<String> tables() { return backing.tables().stream().filter(allowed::contains).toList(); }
            public void createTable(String table) { require(table); backing.createTable(table); }
            public void dropTable(String table) { throw new MyError(1235, "42000", "DROP TABLE disabled"); }
            public List<RestApi.Record> rows(String table) { require(table); return backing.rows(table); }
            public void apply(String table, List<Sql.Write> writes) { require(table); backing.apply(table, writes); }
        };
    }

    final Store store;
    final String database;
    private final Map<String, AtomicLong> autoInc;
    private final Object writeLock = new Object();

    MyEngine(Store store, String database) { this(store, database, new ConcurrentHashMap<>()); }
    private MyEngine(Store store, String database, Map<String,AtomicLong> counters) {
        this.store = store; this.database = database; this.autoInc = counters;
    }

    // ------------------------------------------------------------------ results

    record Column(String name, String table, String orgTable, String orgName, String type) {}
    static final class Result {
        final List<Column> columns; final List<Object[]> rows;
        final long affected, insertId; final String info; final int warnings;
        Result(List<Column> c, List<Object[]> r) { columns = c; rows = r; affected = 0; insertId = 0; info = null; warnings = 0; }
        Result(long affected, long insertId, String info) { columns = null; rows = null; this.affected = affected; this.insertId = insertId; this.info = info; warnings = 0; }
        boolean isQuery() { return columns != null; }
    }

    static final class Session {
        String db;
        Tx tx;
        long lastInsertId, foundRows = -1, rowCount = -1;
        final Map<String, Object> userVars = new HashMap<>();
        final Map<String, Object> sysVars = new HashMap<>();
        final long id;
        Session(long id, String db) { this.id = id; this.db = db; }
    }

    // ------------------------------------------------------------------ schema

    static final class ColumnInfo {
        String name, type, comment = "";
        boolean notNull, hasDefault, defaultNow, autoInc, onUpdateNow, unsigned;
        Object def;
        String base() { int p = type.indexOf('('); String b = (p < 0 ? type : type.substring(0, p)).trim(); int s = b.indexOf(' '); return (s < 0 ? b : b.substring(0, s)).toLowerCase(Locale.ROOT); }
        boolean integer() { return Set.of("tinyint", "smallint", "mediumint", "int", "integer", "bigint", "bit", "year", "bool", "boolean", "serial").contains(base()); }
        boolean decimal() { return Set.of("decimal", "numeric", "float", "double", "real").contains(base()); }
        boolean numeric() { return integer() || decimal(); }
        boolean temporal() { return Set.of("datetime", "timestamp", "date", "time").contains(base()); }
        Object implicitDefault() {
            if (numeric()) return 0L;
            return switch (base()) {
                case "datetime", "timestamp" -> "0000-00-00 00:00:00";
                case "date" -> "0000-00-00";
                case "time" -> "00:00:00";
                default -> "";
            };
        }
        JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("name", name); o.addProperty("type", type);
            if (notNull) o.addProperty("not_null", true);
            if (hasDefault) { o.addProperty("has_default", true); o.add("default", Schema.toJson(def)); }
            if (defaultNow) o.addProperty("default_now", true);
            if (autoInc) o.addProperty("auto_increment", true);
            if (onUpdateNow) o.addProperty("on_update_now", true);
            if (!comment.isEmpty()) o.addProperty("comment", comment);
            return o;
        }
        static ColumnInfo of(JsonObject o) {
            ColumnInfo c = new ColumnInfo();
            c.name = o.get("name").getAsString(); c.type = o.get("type").getAsString();
            c.notNull = o.has("not_null"); c.hasDefault = o.has("has_default"); c.def = c.hasDefault ? Schema.fromJson(o.get("default")) : null;
            c.defaultNow = o.has("default_now"); c.autoInc = o.has("auto_increment"); c.onUpdateNow = o.has("on_update_now");
            c.comment = o.has("comment") ? o.get("comment").getAsString() : "";
            c.unsigned = c.type.toLowerCase(Locale.ROOT).contains("unsigned");
            return c;
        }
        static ColumnInfo of(ColumnDef d) {
            ColumnInfo c = new ColumnInfo();
            c.name = d.name(); c.type = d.type() + (d.unsigned() ? " unsigned" : ""); c.unsigned = d.unsigned();
            c.notNull = d.notNull() || d.autoInc(); c.hasDefault = d.hasDefault(); c.def = d.def(); c.defaultNow = d.defaultNow();
            c.autoInc = d.autoInc(); c.onUpdateNow = d.onUpdateNow(); c.comment = d.comment() == null ? "" : d.comment();
            if (c.hasDefault && c.def != null && !c.defaultNow) c.def = coerceStatic(c, c.def);
            return c;
        }
    }
    record IndexInfo(String kind, String name, List<String> columns, List<Integer> lengths) {}

    static final class Schema {
        final String table; final boolean kv; String etag;
        final List<ColumnInfo> columns = new ArrayList<>();
        final List<IndexInfo> indexes = new ArrayList<>();
        String comment = "";
        Schema(String table, boolean kv) { this.table = table; this.kv = kv; }
        int index(String col) { for (int i = 0; i < columns.size(); i++) if (columns.get(i).name.equalsIgnoreCase(col)) return i; return -1; }
        IndexInfo primary() { for (IndexInfo i : indexes) if (i.kind.equals("PRIMARY")) return i; return null; }
        ColumnInfo autoColumn() { for (ColumnInfo c : columns) if (c.autoInc) return c; return null; }
        List<IndexInfo> uniques() { List<IndexInfo> l = new ArrayList<>(); for (IndexInfo i : indexes) if (i.kind.equals("PRIMARY") || i.kind.equals("UNIQUE")) l.add(i); return l; }
        String json() {
            JsonObject o = new JsonObject();
            o.addProperty("table", table);
            JsonArray cols = new JsonArray(); for (ColumnInfo c : columns) cols.add(c.json()); o.add("columns", cols);
            JsonArray idx = new JsonArray();
            for (IndexInfo i : indexes) {
                JsonObject x = new JsonObject(); x.addProperty("kind", i.kind); x.addProperty("name", i.name);
                JsonArray c = new JsonArray(); for (String s : i.columns) c.add(s); x.add("columns", c);
                JsonArray l = new JsonArray(); for (Integer n : i.lengths) l.add(n == null ? JsonNull.INSTANCE : new JsonPrimitive(n)); x.add("lengths", l);
                idx.add(x);
            }
            o.add("indexes", idx);
            if (!comment.isEmpty()) o.addProperty("comment", comment);
            return GSON.toJson(o);
        }
        static Schema parse(String json) {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            Schema s = new Schema(o.get("table").getAsString(), false);
            for (JsonElement e : o.getAsJsonArray("columns")) s.columns.add(ColumnInfo.of(e.getAsJsonObject()));
            for (JsonElement e : o.getAsJsonArray("indexes")) {
                JsonObject x = e.getAsJsonObject();
                List<String> cols = new ArrayList<>(); for (JsonElement c : x.getAsJsonArray("columns")) cols.add(c.getAsString());
                List<Integer> lens = new ArrayList<>(); for (JsonElement c : x.getAsJsonArray("lengths")) lens.add(c.isJsonNull() ? null : c.getAsInt());
                s.indexes.add(new IndexInfo(x.get("kind").getAsString(), x.get("name").getAsString(), cols, lens));
            }
            if (o.has("comment")) s.comment = o.get("comment").getAsString();
            return s;
        }
        static Schema keyValue(String table) {
            Schema s = new Schema(table, true);
            ColumnInfo k = new ColumnInfo(); k.name = "key"; k.type = "varchar(24)"; k.notNull = true; s.columns.add(k);
            ColumnInfo v = new ColumnInfo(); v.name = "value"; v.type = "longtext"; v.notNull = true; s.columns.add(v);
            ColumnInfo n = new ColumnInfo(); n.name = "version"; n.type = "bigint"; n.notNull = true; s.columns.add(n);
            s.indexes.add(new IndexInfo("PRIMARY", "PRIMARY", List.of("key"), Arrays.asList((Integer) null)));
            return s;
        }
        static JsonElement toJson(Object v) {
            if (v == null) return JsonNull.INSTANCE;
            if (v instanceof Long l) return new JsonPrimitive(l);
            if (v instanceof BigDecimal d) return new JsonPrimitive(d);
            if (v instanceof Double d) return new JsonPrimitive(d);
            return new JsonPrimitive(MyValues.str(v));
        }
        static Object fromJson(JsonElement e) {
            if (e == null || e.isJsonNull()) return null;
            if (e.isJsonPrimitive()) {
                JsonPrimitive p = e.getAsJsonPrimitive();
                if (p.isNumber()) { BigDecimal d = new BigDecimal(p.getAsString()); return MyValues.number(d); }
                if (p.isBoolean()) return p.getAsBoolean() ? 1L : 0L;
                return p.getAsString();
            }
            return e.toString();
        }
    }

    /** Coerces a value into the column type (MySQL non-strict mode). */
    static Object coerceStatic(ColumnInfo c, Object v) {
        if (v == null) return null;
        if (c.integer()) {
            if (v instanceof String s && s.isBlank()) return 0L;
            return MyValues.lng(v);
        }
        if (c.decimal()) return MyValues.number(MyValues.num(v));
        return MyValues.str(v);
    }

    List<String> userTables() {
        List<String> out = new ArrayList<>(store.tables());
        Collections.sort(out);
        return out;
    }

    Schema schema(String table) {
        String real = realTable(table);
        if (real == null) throw new MyError(1146, "42S02", "Unknown table " + table);
        for (RestApi.Record r : store.rows(real)) if (r.key().equals(SCHEMA_KEY)) {
            Schema s = Schema.parse(r.value());
            if (!real.equals(s.table)) throw new MyError(1105, "HY000", "Schema does not match room");
            s.etag = r.etag();
            return s;
        }
        return Schema.keyValue(real);
    }
    String realTable(String table) {
        for (String t : store.tables()) if (t.equals(table)) return t;
        return null;
    }
    boolean exists(String table) { return realTable(table) != null; }

    private void saveSchema(Schema s, boolean create) {
        String json = s.json();
        try { BookCodec.encode(json); } catch (IllegalArgumentException e) { throw new MyError(1118, "42000", "Definition exceeds one book"); }
        if (create) store.createTable(s.table);
        store.apply(s.table, List.of(new Sql.Write(SCHEMA_KEY, json, s.etag, create, false)));
    }

    // ------------------------------------------------------------------ rows

    /** One stored row: values in schema column order, plus the book it came from. */
    static final class Row {
        final Object[] v; final String key, etag; final String raw; final int parts;
        Row(Object[] v, String key, String etag, String raw) { this(v, key, etag, raw, 0); }
        Row(Object[] v, String key, String etag, String raw, int parts) { this.v = v; this.key = key; this.etag = etag; this.raw = raw; this.parts = parts; }
    }

    /** A row whose JSON does not fit into one book continues in part books "-1-…", "-2-…" in the same room. */
    static final int BOOK_CHARS = 15_000;
    static final int MAX_PARTS = 64;
    private static final String PARTS_PREFIX = "{\"$mcdb_parts\":";

    static String partKey(String key, int i) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "-" + i + "-" + HexFormat.of().formatHex(h).substring(0, 24 - 2 - String.valueOf(i).length());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static boolean isPart(String key) { return !key.equals(SCHEMA_KEY) && key.startsWith("-"); }

    List<Row> rows(Schema s) {
        List<RestApi.Record> recs = store.rows(s.table);
        String def = s.kv ? "kv" : s.json();
        Object[] hit = decoded.get(s.table);
        if (hit != null && hit[0] == recs && hit[1].equals(def)) { @SuppressWarnings("unchecked") List<Row> l = (List<Row>) hit[2]; return l; }
        List<Row> out = decodeAll(s, recs);
        decoded.put(s.table, new Object[] {recs, def, out});
        return out;
    }
    /** Decoded rows per table, valid while the store returns the same snapshot. Rows are never mutated in place. */
    private final Map<String, Object[]> decoded = new ConcurrentHashMap<>();

    private List<Row> decodeAll(Schema s, List<RestApi.Record> recs) {
        List<Row> out = new ArrayList<>(recs.size());
        if (s.kv) { for (RestApi.Record r : recs) out.add(decode(s, r, r.value(), 0)); return out; }
        Map<String, String> partValues = null;
        for (RestApi.Record r : recs) {
            if (SCHEMA_KEY.equals(r.key()) || isPart(r.key())) continue;
            String value = r.value(); int parts = 0;
            if (value.startsWith(PARTS_PREFIX)) {
                if (partValues == null) { partValues = new HashMap<>(); for (RestApi.Record p : recs) if (isPart(p.key())) partValues.put(p.key(), p.value()); }
                try { parts = JsonParser.parseString(value).getAsJsonObject().get("$mcdb_parts").getAsInt(); }
                catch (RuntimeException e) { throw new MyAst.MyError(1105, "HY000", "Row book " + r.key() + " in " + s.table + " has a broken part list"); }
                StringBuilder b = new StringBuilder();
                for (int i = 1; i <= parts; i++) {
                    String p = partValues.get(partKey(r.key(), i));
                    if (p == null) throw new MyAst.MyError(1105, "HY000", "Row " + r.key() + " in " + s.table + " is missing book part " + i + " of " + parts);
                    b.append(p);
                }
                value = b.toString();
            }
            out.add(decode(s, r, value, parts));
        }
        return out;
    }

    /** Writes that store a row (create when old is null), including part books. */
    static List<Sql.Write> putRow(Schema s, String key, Object[] v, Row old) {
        String json = encode(s, v);
        List<Sql.Write> w = new ArrayList<>();
        if (s.kv || json.length() <= BOOK_CHARS) {
            w.add(new Sql.Write(key, json, old == null ? null : old.etag, old == null, false));
            if (old != null) for (int i = 1; i <= old.parts; i++) w.add(new Sql.Write(partKey(key, i), null, null, false, false));
            return w;
        }
        List<String> chunks = new ArrayList<>();
        for (int start = 0; start < json.length();) {
            int end = Math.min(json.length(), start + BOOK_CHARS);
            if (end < json.length() && Character.isHighSurrogate(json.charAt(end - 1))) end--;
            chunks.add(json.substring(start, end)); start = end;
        }
        if (chunks.size() > MAX_PARTS) throw new MyAst.MyError(1406, "22001", "Data too long: a row may use at most " + MAX_PARTS + " books (" + (MAX_PARTS * BOOK_CHARS / 1000) + "k characters)");
        w.add(new Sql.Write(key, PARTS_PREFIX + chunks.size() + "}", old == null ? null : old.etag, old == null, false));
        for (int i = 1; i <= chunks.size(); i++) w.add(new Sql.Write(partKey(key, i), chunks.get(i - 1), null, false, false));
        if (old != null) for (int i = chunks.size() + 1; i <= old.parts; i++) w.add(new Sql.Write(partKey(key, i), null, null, false, false));
        return w;
    }
    static List<Sql.Write> deleteRow(Row old) {
        List<Sql.Write> w = new ArrayList<>();
        w.add(new Sql.Write(old.key, null, old.etag, false, false));
        for (int i = 1; i <= old.parts; i++) w.add(new Sql.Write(partKey(old.key, i), null, null, false, false));
        return w;
    }

    static Row decode(Schema s, RestApi.Record r, String value, int parts) {
        Object[] v = new Object[s.columns.size()];
        if (s.kv) { v[0] = r.key(); v[1] = r.value(); v[2] = r.version(); return new Row(v, r.key(), r.etag(), r.value()); }
        JsonObject o = null;
        try { JsonElement e = JsonParser.parseString(value); if (e.isJsonObject()) o = e.getAsJsonObject(); } catch (RuntimeException ignored) {}
        for (int i = 0; i < v.length; i++) {
            ColumnInfo c = s.columns.get(i);
            if (o != null && o.has(c.name)) v[i] = Schema.fromJson(o.get(c.name));
            else v[i] = c.hasDefault ? c.def : c.notNull ? c.implicitDefault() : null;
            if (v[i] != null && !c.numeric() && !(v[i] instanceof String)) v[i] = MyValues.str(v[i]);
        }
        return new Row(v, r.key(), r.etag(), value, parts);
    }
    static String encode(Schema s, Object[] v) {
        if (s.kv) return MyValues.str(v[1]);
        JsonObject o = new JsonObject();
        for (int i = 0; i < v.length; i++) o.add(s.columns.get(i).name, Schema.toJson(v[i]));
        return GSON.toJson(o);
    }

    /** Book key for a new row: readable when derived from the primary key, otherwise a stable hash or random id. */
    static String keyFor(Schema s, Object[] v) {
        if (s.kv) return MyValues.str(v[0]);
        IndexInfo pk = s.primary();
        if (pk != null) {
            List<String> parts = new ArrayList<>();
            for (String c : pk.columns()) parts.add(MyValues.str(v[s.index(c)]));
            String joined = String.join("_", parts);
            if (parts.size() > 1) joined = "c" + joined;
            if (joined.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]{0,23}") && !(parts.size() == 1 && !s.columns.get(s.index(pk.columns().get(0))).integer() && !joined.equals(joined.toLowerCase(Locale.ROOT))))
                return joined;
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                for (String p : parts) { md.update(String.valueOf(MyValues.groupKey(p)).getBytes(StandardCharsets.UTF_8)); md.update((byte) 0); }
                return "h" + HexFormat.of().formatHex(md.digest()).substring(0, 23);
            } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
        byte[] b = new byte[10]; RANDOM.nextBytes(b);
        return "r" + HexFormat.of().formatHex(b);
    }
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    // ------------------------------------------------------------------ entry point

    Result execute(Session ses, String sql) {
        Stmt st = MyAst.parse(sql);
        if (st instanceof NoopStmt n && Set.of("BEGIN", "COMMIT", "ROLLBACK").contains(n.what())) {
            if (n.what().equals("ROLLBACK")) ses.tx = null;
            else {
                commit(ses);
                if (n.what().equals("BEGIN")) ses.tx = new Tx(this);
            }
            ses.rowCount = 0;
            return new Result(0, 0, null);
        }
        if (st instanceof CreateStmt || st instanceof AlterStmt || st instanceof DropStmt || st instanceof TruncateStmt)
            commit(ses); // MySQL DDL ends the current transaction before execution.
        return (ses.tx == null ? this : ses.tx.engine).executeParsed(ses, st);
    }

    private void commit(Session ses) {
        Tx tx = ses.tx;
        if (tx == null) return;
        ses.tx = null;
        synchronized (writeLock) {
            for (var entry : tx.original.entrySet()) {
                if (!store.rows(entry.getKey()).equals(entry.getValue()))
                    throw new MyError(1213, "40001", "Books changed during transaction. Retry.");
            }
            for (var entry : tx.pending.entrySet()) {
                Map<String,RestApi.Record> old = new LinkedHashMap<>();
                for (var r : tx.original.get(entry.getKey())) old.put(r.key(),r);
                var writes = new ArrayList<Sql.Write>();
                for (var r : entry.getValue()) {
                    var prev = old.remove(r.key());
                    if (prev == null || !prev.value().equals(r.value()))
                        writes.add(new Sql.Write(r.key(), r.value(), prev == null ? null : prev.etag(), prev == null, false));
                }
                var plan = new ArrayList<Sql.Write>();
                for (var r : old.values()) plan.add(new Sql.Write(r.key(), null, r.etag(), false, false));
                plan.addAll(writes);
                applyAll(entry.getKey(), plan);
            }
        }
    }

    // Per-session copy-on-write. Disconnect discards this object. World writes at commit are not crash-atomic.
    private static final class Tx implements Store {
        final MyEngine parent, engine;
        final Map<String,List<RestApi.Record>> original = new LinkedHashMap<>(), pending = new LinkedHashMap<>();
        int changes;
        Tx(MyEngine parent) {
            this.parent = parent;
            engine = new MyEngine(this, parent.database, parent.autoInc);
        }
        public List<String> tables() { return parent.store.tables(); }
        public void createTable(String t) { throw new IllegalStateException(); }
        public void dropTable(String t) { throw new IllegalStateException(); }
        public List<RestApi.Record> rows(String t) {
            if (pending.containsKey(t)) return pending.get(t);
            return original.computeIfAbsent(t, parent.store::rows);
        }
        public void apply(String t, List<Sql.Write> writes) {
            if (changes + writes.size() > 4000) throw new MyError(1105, "HY000", "Transaction exceeds 4000 book changes");
            Map<String,RestApi.Record> map = new LinkedHashMap<>();
            for (var r : rows(t)) map.put(r.key(),r);
            for (var w : writes) {
                var prev = map.get(w.key());
                if (w.ifNoneMatch() && prev != null || w.ifMatch() != null && (prev == null || !prev.etag().equals(w.ifMatch())))
                    throw new MyError(1213, "40001", "Book conflict");
                if (w.value() == null) map.remove(w.key());
                else {
                    BookCodec.encode(w.value());
                    map.put(w.key(), new RestApi.Record(w.key(), w.value(), prev == null ? 1 : prev.version()+1, UUID.randomUUID().toString()));
                }
            }
            pending.put(t,List.copyOf(map.values())); changes += writes.size();
        }
    }

    private Result executeParsed(Session ses, Stmt st) {
        if (st instanceof SelectStmt s) {
            QueryResult q = select(ses, s.s(), null);
            if (s.s().calcFound) ses.foundRows = q.found; else ses.foundRows = q.rows.size();
            ses.rowCount = -1;
            return new Result(q.columns, q.rows);
        }
        if (st instanceof ShowStmt s) return show(ses, s);
        if (st instanceof SetStmt s) { set(ses, s); return new Result(0, 0, null); }
        if (st instanceof UseStmt u) { if (!database.equals(u.db())) throw new MyError(1049, "42000", "Unknown database"); ses.db = u.db(); return new Result(0, 0, null); }
        if (st instanceof NoopStmt n) {
            if (n.what().equals("SET NAMES")) return new Result(0, 0, null);
            throw new MyError(1235, "42000", n.what() + " is not supported");
        }
        synchronized (writeLock) { // one writer at a time: plans are computed against the rows they replace
            Result r;
            if (st instanceof InsertStmt s) r = insert(ses, s);
            else if (st instanceof UpdateStmt s) r = update(ses, s);
            else if (st instanceof DeleteStmt s) r = delete(ses, s);
            else if (st instanceof CreateStmt s) r = create(s);
            else if (st instanceof DropStmt s) r = drop(s);
            else if (st instanceof TruncateStmt s) r = truncate(s);
            else if (st instanceof AlterStmt s) r = alter(s);
            else throw new MyAst.MyError(1235, "42000", "statement not supported");
            ses.rowCount = r.affected; ses.foundRows = -1;
            return r;
        }
    }

    // ------------------------------------------------------------------ DDL

    Result create(CreateStmt c) {
        String name;
        try { name = store.validateName(c.table()); }
        catch (IllegalArgumentException e) { throw new MyAst.MyError(1103, "42000", "Incorrect table name '" + c.table() + "': invalid name or length for this listener"); }
        if (exists(name)) {
            if (c.ifNotExists()) return new Result(0, 0, null);
            throw new MyAst.MyError(1050, "42S01", "Table '" + name + "' already exists");
        }
        Schema s = new Schema(name, false);
        if (c.like() != null) {
            Schema src = schema(c.like());
            Schema copy = Schema.parse(src.kv ? Schema.keyValue(name).json() : src.json());
            s.columns.addAll(copy.columns); s.indexes.addAll(copy.indexes);
        } else {
            Set<String> seen = new HashSet<>();
            for (ColumnDef d : c.columns()) {
                if (!seen.add(d.name().toLowerCase(Locale.ROOT))) throw new MyAst.MyError(1060, "42S21", "Duplicate column name '" + d.name() + "'");
                s.columns.add(ColumnInfo.of(d));
                if (d.primary()) s.indexes.add(new IndexInfo("PRIMARY", "PRIMARY", List.of(d.name()), Arrays.asList((Integer) null)));
                else if (d.unique()) s.indexes.add(new IndexInfo("UNIQUE", d.name(), List.of(d.name()), Arrays.asList((Integer) null)));
            }
            for (IndexDef d : c.indexes()) addIndex(s, d);
        }
        if (s.columns.isEmpty()) throw new MyAst.MyError(1113, "42000", "A table must have at least 1 column");
        saveSchema(s, true);
        autoInc.remove(name);
        return new Result(0, 0, null);
    }
    private static void addIndex(Schema s, IndexDef d) {
        for (String col : d.columns()) if (s.index(col) < 0) throw new MyAst.MyError(1072, "42000", "Key column '" + col + "' doesn't exist in table");
        if (d.kind().equals("PRIMARY")) {
            if (s.primary() != null) throw new MyAst.MyError(1068, "42000", "Multiple primary key defined");
            for (String col : d.columns()) s.columns.get(s.index(col)).notNull = true;
        }
        String name = d.name() != null ? d.name() : d.columns().get(0);
        if (!d.kind().equals("PRIMARY")) { String base = name; int k = 2; while (indexNamed(s, name) != null) name = base + "_" + k++; }
        s.indexes.add(new IndexInfo(d.kind(), name, List.copyOf(d.columns()), new ArrayList<>(d.lengths())));
    }
    private static IndexInfo indexNamed(Schema s, String n) { for (IndexInfo i : s.indexes) if (i.name.equalsIgnoreCase(n)) return i; return null; }

    Result drop(DropStmt d) {
        List<String> missing = new ArrayList<>();
        for (String t : d.tables()) if (!exists(t)) missing.add(t);
        if (!missing.isEmpty() && !d.ifExists()) throw new MyAst.MyError(1051, "42S02", "Unknown table '" + database + "." + missing.get(0) + "'");
        for (String t : d.tables()) {
            if (!exists(t)) continue;
            String real = realTable(t);
            store.dropTable(real);
            autoInc.remove(real);
        }
        return new Result(0, 0, null);
    }

    Result truncate(TruncateStmt t) {
        Schema s = schema(t.table());
        List<Sql.Write> w = new ArrayList<>();
        for (Row r : rows(s)) w.addAll(deleteRow(r));
        applyAll(s.table, w);
        autoInc.remove(s.table);
        return new Result(0, 0, null);
    }

    Result alter(AlterStmt a) {
        Schema s = schema(a.table());
        if (s.kv) throw new MyAst.MyError(1235, "42000", "ALTER TABLE on a plain key-value table is not supported");
        List<Row> existing = rows(s);
        List<String> oldNames = new ArrayList<>(); for (ColumnInfo c : s.columns) oldNames.add(c.name);
        boolean rewrite = false;
        for (Object[] act : a.actions()) {
            switch ((String) act[0]) {
                case "ADD_COLUMN" -> {
                    ColumnDef d = (ColumnDef) act[1];
                    if (s.index(d.name()) >= 0) throw new MyAst.MyError(1060, "42S21", "Duplicate column name '" + d.name() + "'");
                    ColumnInfo c = ColumnInfo.of(d);
                    String after = (String) act[2];
                    int pos = after == null ? s.columns.size() : after.isEmpty() ? 0 : s.index(after) + 1;
                    s.columns.add(pos, c);
                    if (d.primary()) s.indexes.add(new IndexInfo("PRIMARY", "PRIMARY", List.of(d.name()), Arrays.asList((Integer) null)));
                    rewrite = true;
                }
                case "DROP_COLUMN" -> {
                    int i = s.index((String) act[1]);
                    if (i < 0) throw new MyAst.MyError(1091, "42000", "Can't DROP '" + act[1] + "'; check that column/key exists");
                    String n = s.columns.remove(i).name;
                    s.indexes.removeIf(ix -> ix.columns.stream().anyMatch(c -> c.equalsIgnoreCase(n)));
                    rewrite = true;
                }
                case "CHANGE" -> {
                    String old = (String) act[1]; ColumnDef d = (ColumnDef) act[2];
                    int i = s.index(old);
                    if (i < 0) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + old + "' in '" + s.table + "'");
                    ColumnInfo c = ColumnInfo.of(d);
                    s.columns.set(i, c);
                    if (!old.equals(d.name())) {
                        oldNames.set(oldNames.indexOf(old), d.name());
                        for (int k = 0; k < s.indexes.size(); k++) {
                            IndexInfo ix = s.indexes.get(k); List<String> cols = new ArrayList<>();
                            for (String x : ix.columns) cols.add(x.equalsIgnoreCase(old) ? d.name() : x);
                            s.indexes.set(k, new IndexInfo(ix.kind, ix.name, cols, ix.lengths));
                        }
                    }
                    String after = (String) act[3];
                    if (after != null) { s.columns.remove(c); s.columns.add(after.isEmpty() ? 0 : s.index(after) + 1, c); }
                    rewrite = true;
                }
                case "RENAME_COLUMN" -> {
                    int i = s.index((String) act[1]);
                    if (i < 0) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + act[1] + "'");
                    String old = s.columns.get(i).name; oldNames.set(oldNames.indexOf(old), (String) act[2]); s.columns.get(i).name = (String) act[2];
                    for (int k = 0; k < s.indexes.size(); k++) {
                        IndexInfo ix = s.indexes.get(k); List<String> cols = new ArrayList<>();
                        for (String x : ix.columns) cols.add(x.equalsIgnoreCase(old) ? (String) act[2] : x);
                        s.indexes.set(k, new IndexInfo(ix.kind, ix.name, cols, ix.lengths));
                    }
                    rewrite = true;
                }
                case "ADD_INDEX" -> addIndex(s, (IndexDef) act[1]);
                case "DROP_INDEX" -> {
                    IndexInfo ix = indexNamed(s, (String) act[1]);
                    if (ix == null) throw new MyAst.MyError(1091, "42000", "Can't DROP '" + act[1] + "'; check that column/key exists");
                    s.indexes.remove(ix);
                }
                case "RENAME_INDEX" -> {
                    IndexInfo ix = indexNamed(s, (String) act[1]);
                    if (ix == null) throw new MyAst.MyError(1176, "42000", "Key '" + act[1] + "' doesn't exist");
                    s.indexes.set(s.indexes.indexOf(ix), new IndexInfo(ix.kind, (String) act[2], ix.columns, ix.lengths));
                }
                default -> {}
            }
        }
        if (rewrite && !existing.isEmpty()) {
            List<Sql.Write> w = new ArrayList<>();
            for (Row r : existing) {
                Object[] v = new Object[s.columns.size()];
                for (int i = 0; i < v.length; i++) {
                    ColumnInfo c = s.columns.get(i);
                    int old = -1; for (int k = 0; k < oldNames.size(); k++) if (oldNames.get(k).equalsIgnoreCase(c.name)) old = k;
                    v[i] = old >= 0 ? coerceStatic(c, r.v[old]) : c.hasDefault ? c.def : c.notNull ? c.implicitDefault() : null;
                }
                w.addAll(putRow(s, r.key, v, r));
            }
            applyAll(s.table, w);
        }
        saveSchema(s, false);
        return new Result(0, 0, null);
    }

    // ------------------------------------------------------------------ query evaluation

    /** A FROM source: alias, column names, rows. */
    static final class Source {
        final String alias, table; final Schema schema; final List<String> cols; final List<Object[]> rows; final List<Row> stored;
        Source(String alias, String table, Schema schema, List<String> cols, List<Object[]> rows, List<Row> stored) {
            this.alias = alias; this.table = table; this.schema = schema; this.cols = cols; this.rows = rows; this.stored = stored;
        }
        int col(String name) { for (int i = 0; i < cols.size(); i++) if (cols.get(i).equalsIgnoreCase(name)) return i; return -1; }
    }

    /** Evaluation environment: one tuple (row per source) or a group of tuples. */
    final class Env {
        final List<Source> sources; final Object[][] tuple; final List<Object[][]> group; final Env outer; final Session ses;
        Map<String, Object> aliases; // select-list aliases for HAVING / ORDER BY
        Object[] insertRow; Schema insertSchema; // VALUES(col) in ON DUPLICATE KEY UPDATE
        Env(List<Source> s, Object[][] t, List<Object[][]> g, Env outer, Session ses) { sources = s; tuple = t; group = g; this.outer = outer; this.ses = ses; }
        Env withTuple(Object[][] t) { Env e = new Env(sources, t, null, outer, ses); e.insertRow = insertRow; e.insertSchema = insertSchema; return e; }
    }

    record QueryResult(List<Column> columns, List<Object[]> rows, long found) {}

    Source source(Session ses, TableRef ref, Env outer) {
        if (ref.derived() != null) {
            QueryResult q = select(ses, ref.derived(), outer);
            List<String> cols = new ArrayList<>(); for (Column c : q.columns) cols.add(c.name);
            return new Source(ref.alias(), ref.alias(), null, cols, q.rows, null);
        }
        if (ref.db() != null && ref.db().equalsIgnoreCase("information_schema")) return infoSchema(ref);
        if (ref.db() != null && ref.db().equalsIgnoreCase("mysql") || ref.db() != null && ref.db().equalsIgnoreCase("performance_schema") || ref.db() != null && ref.db().equalsIgnoreCase("sys"))
            throw new MyAst.MyError(1146, "42S02", "Table '" + ref.db() + "." + ref.name() + "' doesn't exist");
        Schema s = schema(ref.name());
        List<Row> stored = rows(s);
        List<Object[]> rows = new ArrayList<>(stored.size());
        for (Row r : stored) rows.add(r.v);
        List<String> cols = new ArrayList<>(); for (ColumnInfo c : s.columns) cols.add(c.name);
        return new Source(ref.label(), s.table, s, cols, rows, stored);
    }

    QueryResult select(Session ses, Select sel, Env outer) {
        QueryResult first = selectOne(ses, sel, outer, sel.unions.isEmpty());
        if (sel.unions.isEmpty()) return first;
        List<Object[]> all = new ArrayList<>(first.rows);
        boolean distinct = false;
        for (int u = 0; u < sel.unions.size(); u++) {
            QueryResult q = selectOne(ses, sel.unions.get(u), outer, true);
            if (q.columns.size() != first.columns.size()) throw new MyAst.MyError(1222, "21000", "The used SELECT statements have a different number of columns");
            all.addAll(q.rows);
            if (!sel.unionAll.get(u)) distinct = true;
        }
        if (distinct) all = distinctRows(all);
        if (!sel.orderBy.isEmpty()) {
            List<Object[]> sorted = new ArrayList<>(all);
            List<int[]> keys = new ArrayList<>();
            for (Order o : sel.orderBy) {
                int idx = -1;
                if (o.e() instanceof Lit l && l.v() instanceof Long n) idx = (int) (n - 1);
                else if (o.e() instanceof Col c) for (int k = 0; k < first.columns.size(); k++) if (first.columns.get(k).name.equalsIgnoreCase(c.name())) idx = k;
                if (idx < 0 || idx >= first.columns.size()) throw new MyAst.MyError(1054, "42S22", "Unknown column in 'order clause'");
                keys.add(new int[] {idx, o.desc() ? 1 : 0});
            }
            sorted.sort((a, b) -> { for (int[] k : keys) { int r = MyValues.order(a[k[0]], b[k[0]]); if (r != 0) return k[1] == 1 ? -r : r; } return 0; });
            all = sorted;
        }
        long found = all.size();
        return new QueryResult(first.columns, limit(ses, sel, all, outer), found);
    }

    private List<Object[]> limit(Session ses, Select sel, List<Object[]> rows, Env outer) {
        long off = sel.offset == null ? 0 : MyValues.lng(eval(sel.offset, new Env(List.of(), new Object[0][], null, outer, ses)));
        long lim = sel.limit == null ? Long.MAX_VALUE : MyValues.lng(eval(sel.limit, new Env(List.of(), new Object[0][], null, outer, ses)));
        if (off <= 0 && lim >= rows.size()) return rows;
        int from = (int) Math.min(rows.size(), Math.max(0, off));
        int to = (int) Math.min(rows.size(), from + Math.max(0, Math.min(lim, Integer.MAX_VALUE)));
        return new ArrayList<>(rows.subList(from, to));
    }

    private static List<Object[]> distinctRows(List<Object[]> rows) {
        Set<List<Object>> seen = new HashSet<>(); List<Object[]> out = new ArrayList<>();
        for (Object[] r : rows) { List<Object> k = new ArrayList<>(); for (Object v : r) k.add(MyValues.groupKey(v)); if (seen.add(k)) out.add(r); }
        return out;
    }

    /** FROM + joins + WHERE: the matching tuples. */
    List<Object[][]> tuples(Session ses, List<Join> from, Expr where, Env outer, List<Source> sources) {
        List<Object[][]> cur = new ArrayList<>();
        if (from.isEmpty()) { cur.add(new Object[0][]); return filter(cur, where, sources, outer, ses); }
        for (Join j : from) sources.add(source(ses, j.ref(), outer));
        // first source
        int n = sources.size();
        for (Object[] r : sources.get(0).rows) { Object[][] t = new Object[n][]; t[0] = r; cur.add(t); }
        for (int k = 1; k < n; k++) {
            Join j = from.get(k); Source s = sources.get(k);
            List<Source> visible = sources.subList(0, k + 1);
            Expr on = j.on();
            if (j.using() != null) {
                Expr e = null;
                for (String c : j.using()) {
                    Expr eq = new Bin("=", new Col(sources.get(k - 1).alias, c), new Col(s.alias, c));
                    e = e == null ? eq : new Bin("AND", e, eq);
                }
                on = e;
            }
            // pure single-column equality join: hash it
            int[] eq = on == null ? null : equiJoin(on, visible, k);
            List<Object[][]> next = new ArrayList<>();
            if (j.type().equals("RIGHT")) {
                for (Object[] r : s.rows) {
                    boolean matched = false;
                    for (Object[][] t : cur) {
                        Object[][] u = t.clone(); u[k] = r;
                        if (on == null || Boolean.TRUE.equals(MyValues.truth(eval(on, new Env(visible, u, null, outer, ses))))) { next.add(u); matched = true; }
                    }
                    if (!matched) { Object[][] u = new Object[n][]; for (int q = 0; q < k; q++) u[q] = nulls(sources.get(q)); u[k] = r; next.add(u); }
                }
            } else {
                Map<Object, List<Object[]>> hash = null;
                if (eq != null) { hash = new HashMap<>(); for (Object[] r : s.rows) { Object key = MyValues.groupKey(r[eq[1]]); if (key != null) hash.computeIfAbsent(key, x -> new ArrayList<>()).add(r); } }
                for (Object[][] t : cur) {
                    boolean matched = false;
                    List<Object[]> candidates = s.rows;
                    if (hash != null) { Object lv = t[eq[0]] == null ? null : t[eq[0]][eq[2]]; Object key = MyValues.groupKey(lv); candidates = key == null ? List.of() : hash.getOrDefault(key, List.of()); }
                    for (Object[] r : candidates) {
                        Object[][] u = t.clone(); u[k] = r;
                        if (on == null || Boolean.TRUE.equals(MyValues.truth(eval(on, new Env(visible, u, null, outer, ses))))) { next.add(u); matched = true; }
                    }
                    if (!matched && j.type().equals("LEFT")) { Object[][] u = t.clone(); u[k] = nulls(s); next.add(u); }
                }
            }
            cur = next;
        }
        return filter(cur, where, sources, outer, ses);
    }
    /** For ON a.x = b.y where b is the source being joined: {sourceIndexOfOtherSide, columnInJoined, columnInOther}. */
    private int[] equiJoin(Expr on, List<Source> visible, int k) {
        if (!(on instanceof Bin b) || !b.op().equals("=") || !(b.l() instanceof Col l) || !(b.r() instanceof Col r)) return null;
        int[] a = resolveIn(l, visible), c = resolveIn(r, visible);
        if (a == null || c == null) return null;
        if (a[0] == k && c[0] < k) return new int[] {c[0], a[1], c[1]};
        if (c[0] == k && a[0] < k) return new int[] {a[0], c[1], a[1]};
        return null;
    }
    private static Object[] nulls(Source s) { return new Object[s.cols.size()]; }

    private List<Object[][]> filter(List<Object[][]> tuples, Expr where, List<Source> sources, Env outer, Session ses) {
        if (where == null) return tuples;
        List<Object[][]> out = new ArrayList<>();
        for (Object[][] t : tuples) if (Boolean.TRUE.equals(MyValues.truth(eval(where, new Env(sources, t, null, outer, ses))))) out.add(t);
        return out;
    }

    QueryResult selectOne(Session ses, Select sel, Env outer, boolean applyLimit) {
        List<Source> sources = new ArrayList<>();
        List<Object[][]> tuples = tuples(ses, sel.from, sel.where, outer, sources);
        // expand select list
        List<Expr> exprs = new ArrayList<>(); List<Column> columns = new ArrayList<>();
        for (Item it : sel.items) {
            if (it.e() instanceof Star st) {
                boolean any = false;
                for (int si = 0; si < sources.size(); si++) {
                    Source s = sources.get(si);
                    if (st.table() != null && !s.alias.equalsIgnoreCase(st.table())) continue;
                    any = true;
                    for (int c = 0; c < s.cols.size(); c++) {
                        exprs.add(new Col(s.alias, s.cols.get(c)));
                        columns.add(new Column(s.cols.get(c), s.alias, s.table, s.cols.get(c), s.schema == null ? null : s.schema.columns.get(c).type));
                    }
                }
                if (!any) throw st.table() == null ? new MyAst.MyError(1096, "HY000", "No tables used") : new MyAst.MyError(1051, "42S02", "Unknown table '" + st.table() + "'");
            } else {
                exprs.add(it.e());
                String name = it.alias() != null ? it.alias() : it.label();
                Column col = new Column(name, "", "", name, null);
                if (it.e() instanceof Col c) {
                    int[] at = resolveIn(c, sources);
                    if (at != null) { Source s = sources.get(at[0]); col = new Column(name, s.alias, s.table, s.cols.get(at[1]), s.schema == null ? null : s.schema.columns.get(at[1]).type); }
                }
                columns.add(col);
            }
        }
        boolean agg = !sel.groupBy.isEmpty() || sel.having != null || exprs.stream().anyMatch(MyEngine::hasAgg) || sel.orderBy.stream().anyMatch(o -> hasAgg(o.e()));
        List<Env> units = new ArrayList<>();
        if (agg) {
            Map<List<Object>, List<Object[][]>> groups = new LinkedHashMap<>();
            for (Object[][] t : tuples) {
                List<Object> k = new ArrayList<>();
                Env e = new Env(sources, t, null, outer, ses);
                for (Expr g : sel.groupBy) k.add(MyValues.groupKey(groupExpr(g, sel, e)));
                groups.computeIfAbsent(k, x -> new ArrayList<>()).add(t);
            }
            if (groups.isEmpty() && sel.groupBy.isEmpty()) groups.put(List.of(), List.of());
            for (List<Object[][]> g : groups.values()) {
                Object[][] firstTuple = g.isEmpty() ? emptyTuple(sources) : g.get(0);
                units.add(new Env(sources, firstTuple, g, outer, ses));
            }
        } else for (Object[][] t : tuples) units.add(new Env(sources, t, null, outer, ses));

        record Out(Object[] values, Object[] sort) {}
        List<Out> out = new ArrayList<>(units.size());
        for (Env e : units) {
            Object[] vals = new Object[exprs.size()];
            Map<String, Object> aliases = new HashMap<>();
            for (int i = 0; i < vals.length; i++) { vals[i] = eval(exprs.get(i), e); aliases.putIfAbsent(columns.get(i).name.toLowerCase(Locale.ROOT), vals[i]); }
            e.aliases = aliases;
            if (sel.having != null && !Boolean.TRUE.equals(MyValues.truth(eval(sel.having, e)))) continue;
            Object[] sort = new Object[sel.orderBy.size()];
            for (int k = 0; k < sort.length; k++) {
                Expr o = sel.orderBy.get(k).e();
                if (o instanceof Lit l && l.v() instanceof Long n && n >= 1 && n <= vals.length) sort[k] = vals[(int) (n - 1)];
                else if (o instanceof Col c && c.table() == null && aliases.containsKey(c.name().toLowerCase(Locale.ROOT)) && resolveIn(c, sources) == null) sort[k] = aliases.get(c.name().toLowerCase(Locale.ROOT));
                else if (o instanceof Col c && c.table() == null && isAliasNotColumn(c.name(), sel)) sort[k] = aliases.get(c.name().toLowerCase(Locale.ROOT));
                else sort[k] = eval(o, e);
            }
            out.add(new Out(vals, sort));
        }
        if (!sel.orderBy.isEmpty()) {
            out.sort((a, b) -> {
                for (int k = 0; k < sel.orderBy.size(); k++) {
                    int r = MyValues.order(a.sort[k], b.sort[k]);
                    if (r != 0) return sel.orderBy.get(k).desc() ? -r : r;
                }
                return 0;
            });
        }
        List<Object[]> rows = new ArrayList<>(out.size());
        for (Out o : out) rows.add(o.values);
        if (sel.distinct) rows = distinctRows(rows);
        long found = rows.size();
        if (applyLimit) rows = limit(ses, sel, rows, outer);
        return new QueryResult(columns, rows, found);
    }
    private static boolean isAliasNotColumn(String name, Select sel) {
        for (Item it : sel.items) if (it.alias() != null && it.alias().equalsIgnoreCase(name)) return true;
        return false;
    }
    /** GROUP BY may name a select alias or a position. */
    private Object groupExpr(Expr g, Select sel, Env e) {
        if (g instanceof Lit l && l.v() instanceof Long n && n >= 1 && n <= sel.items.size()) return eval(sel.items.get((int) (n - 1)).e(), e);
        if (g instanceof Col c && c.table() == null && resolveIn(c, e.sources) == null)
            for (Item it : sel.items) if (it.alias() != null && it.alias().equalsIgnoreCase(c.name())) return eval(it.e(), e);
        return eval(g, e);
    }
    private static Object[][] emptyTuple(List<Source> sources) { Object[][] t = new Object[sources.size()][]; for (int i = 0; i < t.length; i++) t[i] = nulls(sources.get(i)); return t; }

    static boolean hasAgg(Expr e) {
        if (e == null) return false;
        if (e instanceof Func f) {
            if (AGG.contains(f.name())) return true;
            for (Expr a : f.args()) if (a != null && hasAgg(a)) return true;
            return false;
        }
        if (e instanceof Bin b) return hasAgg(b.l()) || hasAgg(b.r());
        if (e instanceof Unary u) return hasAgg(u.e());
        if (e instanceof Like l) return hasAgg(l.e()) || hasAgg(l.pat());
        if (e instanceof In i) { if (hasAgg(i.e())) return true; if (i.list() != null) for (Expr x : i.list()) if (hasAgg(x)) return true; return false; }
        if (e instanceof Between b) return hasAgg(b.e()) || hasAgg(b.lo()) || hasAgg(b.hi());
        if (e instanceof IsNull n) return hasAgg(n.e());
        if (e instanceof IsBool n) return hasAgg(n.e());
        if (e instanceof Cast c) return hasAgg(c.e());
        if (e instanceof Case c) { if (hasAgg(c.subject()) || hasAgg(c.otherwise())) return true; for (Expr[] w : c.whens()) if (hasAgg(w[0]) || hasAgg(w[1])) return true; }
        return false;
    }
    static final Set<String> AGG = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX", "GROUP_CONCAT", "BIT_AND", "BIT_OR", "STD", "STDDEV", "VARIANCE");

    /** {sourceIndex, columnIndex} or null. Ambiguous unqualified names raise 1052. */
    int[] resolveIn(Col c, List<Source> sources) {
        int[] found = null;
        for (int i = 0; i < sources.size(); i++) {
            Source s = sources.get(i);
            if (c.table() != null && !(s.alias != null && s.alias.equalsIgnoreCase(c.table())) && !(s.table != null && s.table.equalsIgnoreCase(c.table()) && s.alias.equals(s.table))) continue;
            int k = s.col(c.name());
            if (k >= 0) {
                if (found != null && c.table() == null) throw new MyAst.MyError(1052, "23000", "Column '" + c.name() + "' in field list is ambiguous");
                if (found == null) found = new int[] {i, k};
            }
        }
        return found;
    }

    // ------------------------------------------------------------------ expressions

    Object eval(Expr e, Env env) {
        if (e instanceof Lit l) return l.v();
        if (e instanceof Col c) return column(c, env);
        if (e instanceof Bin b) return binary(b, env);
        if (e instanceof Unary u) {
            Object v = eval(u.e(), env);
            return switch (u.op()) {
                case "NOT" -> { Boolean t = MyValues.truth(v); yield t == null ? null : (t ? 0L : 1L); }
                case "-" -> v == null ? null : v instanceof Long x ? (Object) (-x) : MyValues.number(MyValues.num(v).negate());
                case "~" -> v == null ? null : ~MyValues.lng(v);
                default -> throw new MyAst.MyError(1064, "42000", "unknown operator " + u.op());
            };
        }
        if (e instanceof IsNull n) return MyValues.bool((eval(n.e(), env) == null) != n.not());
        if (e instanceof IsBool n) { Boolean t = MyValues.truth(eval(n.e(), env)); boolean r = t != null && t == n.value(); return MyValues.bool(r != n.not()); }
        if (e instanceof Like l) {
            Object v = eval(l.e(), env), p = eval(l.pat(), env);
            if (v == null || p == null) return null;
            boolean m;
            if (l.regexp()) {
                try { m = java.util.regex.Pattern.compile(MyValues.str(p), java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE).matcher(MyValues.str(v)).find(); }
                catch (java.util.regex.PatternSyntaxException ex) { throw new MyAst.MyError(1139, "42000", "Got error from regexp: " + ex.getDescription()); }
            } else {
                char esc = '\\';
                if (l.escape() != null) { String s = MyValues.str(eval(l.escape(), env)); esc = s == null || s.isEmpty() ? '\0' : s.charAt(0); }
                m = MyValues.like(MyValues.str(v), MyValues.str(p), esc, true);
            }
            return MyValues.bool(m != l.not());
        }
        if (e instanceof In in) {
            Object v = eval(in.e(), env);
            if (v == null) return null;
            List<Object> vals = new ArrayList<>();
            if (in.sub() != null) { for (Object[] r : select(env.ses, in.sub(), env).rows) vals.add(r[0]); }
            else for (Expr x : in.list()) vals.add(eval(x, env));
            boolean sawNull = false;
            for (Object o : vals) { Integer c = MyValues.compare(v, o); if (c == null) sawNull = true; else if (c == 0) return MyValues.bool(!in.not()); }
            return sawNull ? null : MyValues.bool(in.not());
        }
        if (e instanceof Between b) {
            Object v = eval(b.e(), env), lo = eval(b.lo(), env), hi = eval(b.hi(), env);
            Integer x = MyValues.compare(v, lo), y = MyValues.compare(v, hi);
            if (x == null || y == null) return null;
            return MyValues.bool((x >= 0 && y <= 0) != b.not());
        }
        if (e instanceof Exists x) return MyValues.bool(!select(env.ses, x.sub(), env).rows.isEmpty() != x.not());
        if (e instanceof SubQ q) {
            List<Object[]> rows = select(env.ses, q.sub(), env).rows;
            if (rows.isEmpty()) return null;
            if (rows.size() > 1) throw new MyAst.MyError(1242, "21000", "Subquery returns more than 1 row");
            return rows.get(0)[0];
        }
        if (e instanceof Case c) {
            Object subject = c.subject() == null ? null : eval(c.subject(), env);
            for (Expr[] w : c.whens()) {
                if (c.subject() == null) { if (Boolean.TRUE.equals(MyValues.truth(eval(w[0], env)))) return eval(w[1], env); }
                else { Integer r = MyValues.compare(subject, eval(w[0], env)); if (r != null && r == 0) return eval(w[1], env); }
            }
            return c.otherwise() == null ? null : eval(c.otherwise(), env);
        }
        if (e instanceof Cast c) return cast(eval(c.e(), env), c.type());
        if (e instanceof Var v) return v.system() ? sysVar(env.ses, v.name()) : env.ses.userVars.get(v.name().toLowerCase(Locale.ROOT));
        if (e instanceof Func f) return MyFunctions.call(this, f, env);
        if (e instanceof ValuesRef v) {
            if (env.insertRow == null) return null;
            int i = env.insertSchema.index(v.column());
            if (i < 0) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + v.column() + "' in 'field list'");
            return env.insertRow[i];
        }
        if (e instanceof Default d) throw new MyAst.MyError(1064, "42000", "DEFAULT is only allowed in INSERT and UPDATE values");
        if (e instanceof Interval) throw new MyAst.MyError(1064, "42000", "INTERVAL is only allowed in date arithmetic");
        if (e instanceof Star) throw new MyAst.MyError(1064, "42000", "* is not allowed here");
        throw new MyAst.MyError(1064, "42000", "unsupported expression");
    }

    private Object column(Col c, Env env) {
        for (Env cur = env; cur != null; cur = cur.outer) {
            int[] at = resolveIn(c, cur.sources);
            if (at != null) { Object[] row = cur.tuple.length > at[0] ? cur.tuple[at[0]] : null; return row == null ? null : row[at[1]]; }
            if (c.table() == null && cur.aliases != null && cur.aliases.containsKey(c.name().toLowerCase(Locale.ROOT))) return cur.aliases.get(c.name().toLowerCase(Locale.ROOT));
        }
        throw new MyAst.MyError(1054, "42S22", "Unknown column '" + (c.table() == null ? "" : c.table() + ".") + c.name() + "' in 'field list'");
    }

    private Object binary(Bin b, Env env) {
        switch (b.op()) {
            case "AND": {
                Boolean x = MyValues.truth(eval(b.l(), env)); if (Boolean.FALSE.equals(x)) return 0L;
                Boolean y = MyValues.truth(eval(b.r(), env)); if (Boolean.FALSE.equals(y)) return 0L;
                return x == null || y == null ? null : 1L;
            }
            case "OR": {
                Boolean x = MyValues.truth(eval(b.l(), env)); if (Boolean.TRUE.equals(x)) return 1L;
                Boolean y = MyValues.truth(eval(b.r(), env)); if (Boolean.TRUE.equals(y)) return 1L;
                return x == null || y == null ? null : 0L;
            }
            case "XOR": {
                Boolean x = MyValues.truth(eval(b.l(), env)), y = MyValues.truth(eval(b.r(), env));
                return x == null || y == null ? null : MyValues.bool(x ^ y);
            }
            default: break;
        }
        Object l = eval(b.l(), env), r = eval(b.r(), env);
        if (b.op().equals("<=>")) { if (l == null || r == null) return MyValues.bool(l == r); return MyValues.bool(MyValues.compare(l, r) == 0); }
        if (l == null || r == null) return null;
        switch (b.op()) {
            case "=": return MyValues.bool(MyValues.compare(l, r) == 0);
            case "<>": return MyValues.bool(MyValues.compare(l, r) != 0);
            case "<": return MyValues.bool(MyValues.compare(l, r) < 0);
            case "<=": return MyValues.bool(MyValues.compare(l, r) <= 0);
            case ">": return MyValues.bool(MyValues.compare(l, r) > 0);
            case ">=": return MyValues.bool(MyValues.compare(l, r) >= 0);
            case "&": return MyValues.lng(l) & MyValues.lng(r);
            case "|": return MyValues.lng(l) | MyValues.lng(r);
            case "^": return MyValues.lng(l) ^ MyValues.lng(r);
            case "<<": return MyValues.lng(l) << MyValues.lng(r);
            case ">>": return MyValues.lng(l) >>> MyValues.lng(r);
            default: break;
        }
        if (l instanceof Long x && r instanceof Long y) {
            try {
                switch (b.op()) {
                    case "+": return Math.addExact(x, y);
                    case "-": return Math.subtractExact(x, y);
                    case "*": return Math.multiplyExact(x, y);
                    case "DIV": return y == 0 ? null : x / y;
                    case "%": return y == 0 ? null : x % y;
                    default: break;
                }
            } catch (ArithmeticException overflow) { /* fall through to decimals */ }
        }
        BigDecimal x = MyValues.num(l), y = MyValues.num(r);
        return switch (b.op()) {
            case "+" -> MyValues.number(x.add(y));
            case "-" -> MyValues.number(x.subtract(y));
            case "*" -> MyValues.number(x.multiply(y));
            case "/" -> y.signum() == 0 ? null : MyValues.div(x, y);
            case "DIV" -> y.signum() == 0 ? null : (Object) x.divideToIntegralValue(y).longValue();
            case "%" -> y.signum() == 0 ? null : MyValues.number(x.remainder(y));
            default -> throw new MyAst.MyError(1064, "42000", "unknown operator " + b.op());
        };
    }

    static Object cast(Object v, String type) {
        if (v == null) return null;
        switch (type) {
            case "SIGNED": case "INTEGER": case "INT": return MyValues.lng(v);
            case "UNSIGNED": { long l = MyValues.lng(v); return l; }
            case "DECIMAL": case "FLOAT": case "DOUBLE": case "REAL": return MyValues.number(MyValues.num(v));
            case "DATE": { LocalDateTime t = MyValues.dateTime(v); return t == null ? null : t.toLocalDate().toString(); }
            case "DATETIME": case "TIMESTAMP": return MyValues.fmt(MyValues.dateTime(v));
            case "TIME": { String s = MyValues.str(v); int sp = s.indexOf(' '); return sp >= 0 ? s.substring(sp + 1) : s; }
            case "JSON": return MyValues.str(v);
            default: return MyValues.str(v); // CHAR, BINARY, NCHAR
        }
    }

    // ------------------------------------------------------------------ variables

    Map<String, Object> variables(Session ses) {
        Map<String, Object> m = new TreeMap<>();
        m.put("version", VERSION); m.put("version_comment", "MinecraftDB: your rows are written books in barrels");
        m.put("version_compile_os", "Linux"); m.put("version_compile_machine", "x86_64");
        m.put("character_set_client", "utf8mb4"); m.put("character_set_connection", "utf8mb4"); m.put("character_set_results", "utf8mb4");
        m.put("character_set_server", "utf8mb4"); m.put("character_set_database", "utf8mb4"); m.put("character_set_system", "utf8mb3");
        m.put("collation_connection", "utf8mb4_unicode_ci"); m.put("collation_server", "utf8mb4_unicode_ci"); m.put("collation_database", "utf8mb4_unicode_ci");
        m.put("sql_mode", "NO_ENGINE_SUBSTITUTION"); m.put("max_allowed_packet", 16777216L); m.put("lower_case_table_names", 0L);
        m.put("time_zone", "SYSTEM"); m.put("system_time_zone", java.util.TimeZone.getDefault().getID()); m.put("autocommit", 1L);
        m.put("wait_timeout", 28800L); m.put("interactive_timeout", 28800L); m.put("net_write_timeout", 60L); m.put("net_read_timeout", 30L);
        m.put("transaction_isolation", "READ-COMMITTED"); m.put("tx_isolation", "READ-COMMITTED"); m.put("transaction_read_only", 0L);
        m.put("default_storage_engine", "MinecraftDB"); m.put("storage_engine", "MinecraftDB"); m.put("have_ssl", "DISABLED");
        m.put("innodb_large_prefix", "ON"); m.put("innodb_file_format", "Barracuda"); m.put("innodb_file_per_table", "ON");
        m.put("hostname", "minecraft"); m.put("port", 3306L); m.put("license", "MIT"); m.put("auto_increment_increment", 1L); m.put("auto_increment_offset", 1L);
        m.put("max_connections", 32L); m.put("query_cache_size", 0L); m.put("query_cache_type", "OFF"); m.put("performance_schema", "OFF");
        m.put("group_concat_max_len", 1024L); m.put("sql_auto_is_null", 0L); m.put("sql_select_limit", -1L); m.put("foreign_key_checks", 1L);
        m.put("unique_checks", 1L); m.put("sql_safe_updates", 0L); m.put("explicit_defaults_for_timestamp", "ON"); m.put("init_connect", "");
        m.put("protocol_version", 10L); m.put("default_authentication_plugin", "mysql_native_password"); m.put("block_encryption_mode", "aes-128-ecb");
        m.put("timestamp", System.currentTimeMillis() / 1000); m.put("last_insert_id", ses.lastInsertId); m.put("identity", ses.lastInsertId);
        m.put("pseudo_thread_id", ses.id); m.put("warning_count", 0L); m.put("error_count", 0L); m.put("datadir", "/barrels/");
        m.put("innodb_version", "8.0.36"); m.put("lc_time_names", "en_US"); m.put("div_precision_increment", 4L); m.put("max_execution_time", 0L);
        for (Map.Entry<String, Object> e : ses.sysVars.entrySet()) m.put(e.getKey(), e.getValue());
        return m;
    }
    Object sysVar(Session ses, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        Map<String, Object> m = variables(ses);
        if (!m.containsKey(n)) throw new MyAst.MyError(1193, "HY000", "Unknown system variable '" + name + "'");
        return m.get(n);
    }
    void set(Session ses, SetStmt s) {
        for (Object[] a : s.assignments()) {
            String name = ((String) a[0]).toLowerCase(Locale.ROOT);
            Object v = eval((Expr) a[2], new Env(List.of(), new Object[0][], null, null, ses));
            if ((Boolean) a[1]) {
                if (name.equals("names") || name.equals("character_set_client") || name.equals("character_set_results") || name.equals("character_set_connection")) continue;
                ses.sysVars.put(name, v);
            } else ses.userVars.put(name, v);
        }
    }

    // ------------------------------------------------------------------ SHOW

    Result show(Session ses, ShowStmt s) {
        List<Column> cols = new ArrayList<>(); List<Object[]> rows = new ArrayList<>();
        java.util.function.Predicate<String> like = s.like() == null ? x -> true : x -> MyValues.like(x, s.like(), '\\', true);
        switch (s.what()) {
            case "TABLES" -> {
                cols.add(col("Tables_in_" + database)); if (s.full()) cols.add(col("Table_type"));
                for (String t : userTables()) if (like.test(t)) rows.add(s.full() ? new Object[] {t, "BASE TABLE"} : new Object[] {t});
            }
            case "DATABASES", "SCHEMAS" -> { cols.add(col("Database")); for (String d : List.of("information_schema", database)) if (like.test(d)) rows.add(new Object[] {d}); }
            case "VARIABLES" -> { cols.add(col("Variable_name")); cols.add(col("Value")); for (Map.Entry<String, Object> e : variables(ses).entrySet()) if (like.test(e.getKey())) rows.add(new Object[] {e.getKey(), MyValues.str(e.getValue())}); }
            case "STATUS" -> {
                cols.add(col("Variable_name")); cols.add(col("Value"));
                Map<String, Object> st = new TreeMap<>(Map.of("Uptime", java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000, "Threads_connected", 1L, "Questions", 0L));
                for (Map.Entry<String, Object> e : st.entrySet()) if (like.test(e.getKey())) rows.add(new Object[] {e.getKey(), MyValues.str(e.getValue())});
            }
            case "COLUMNS" -> {
                Schema sc = schema(s.arg());
                for (String c : s.full() ? List.of("Field", "Type", "Collation", "Null", "Key", "Default", "Extra", "Privileges", "Comment") : List.of("Field", "Type", "Null", "Key", "Default", "Extra")) cols.add(col(c));
                for (ColumnInfo c : sc.columns) {
                    if (!like.test(c.name)) continue;
                    String key = "";
                    for (IndexInfo ix : sc.indexes) if (ix.columns.get(0).equalsIgnoreCase(c.name)) { String k = ix.kind.equals("PRIMARY") ? "PRI" : ix.kind.equals("UNIQUE") && ix.columns.size() == 1 ? "UNI" : "MUL"; if (key.isEmpty() || k.equals("PRI")) key = k; }
                    String def = c.defaultNow ? "CURRENT_TIMESTAMP" : c.hasDefault ? MyValues.str(c.def) : null;
                    String extra = c.autoInc ? "auto_increment" : c.defaultNow ? "DEFAULT_GENERATED" + (c.onUpdateNow ? " on update CURRENT_TIMESTAMP" : "") : c.onUpdateNow ? "on update CURRENT_TIMESTAMP" : "";
                    String coll = c.numeric() || c.temporal() ? null : "utf8mb4_unicode_ci";
                    if (s.full()) rows.add(new Object[] {c.name, c.type, coll, c.notNull ? "NO" : "YES", key, def, extra, "select,insert,update,references", c.comment});
                    else rows.add(new Object[] {c.name, c.type, c.notNull ? "NO" : "YES", key, def, extra});
                }
            }
            case "INDEX" -> {
                Schema sc = schema(s.arg());
                for (String c : List.of("Table", "Non_unique", "Key_name", "Seq_in_index", "Column_name", "Collation", "Cardinality", "Sub_part", "Packed", "Null", "Index_type", "Comment", "Index_comment", "Visible", "Expression")) cols.add(col(c));
                long card = rows(sc).size();
                for (IndexInfo ix : sc.indexes) for (int k = 0; k < ix.columns.size(); k++) {
                    ColumnInfo c = sc.columns.get(Math.max(0, sc.index(ix.columns.get(k))));
                    rows.add(new Object[] {sc.table, ix.kind.equals("PRIMARY") || ix.kind.equals("UNIQUE") ? 0L : 1L, ix.name, (long) k + 1, ix.columns.get(k), "A", card,
                            ix.lengths.size() > k && ix.lengths.get(k) != null ? (long) ix.lengths.get(k) : null, null, c.notNull ? "" : "YES", ix.kind.equals("FULLTEXT") ? "FULLTEXT" : "BTREE", "", "", "YES", null});
                }
            }
            case "CREATE TABLE" -> { Schema sc = schema(s.arg()); cols.add(col("Table")); cols.add(col("Create Table")); rows.add(new Object[] {sc.table, createSql(sc)}); }
            case "CREATE DATABASE" -> { cols.add(col("Database")); cols.add(col("Create Database")); rows.add(new Object[] {s.arg(), "CREATE DATABASE `" + s.arg() + "` /*!40100 DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci */"}); }
            case "TABLE STATUS" -> {
                for (String c : List.of("Name", "Engine", "Version", "Row_format", "Rows", "Avg_row_length", "Data_length", "Max_data_length", "Index_length", "Data_free", "Auto_increment", "Create_time", "Update_time", "Check_time", "Collation", "Checksum", "Create_options", "Comment")) cols.add(col(c));
                for (String t : userTables()) {
                    if (!like.test(t)) continue;
                    Schema sc = schema(t); List<Row> rs = rows(sc);
                    long bytes = 0; for (Row r : rs) bytes += r.raw.length();
                    ColumnInfo ai = sc.autoColumn();
                    rows.add(new Object[] {t, "MinecraftDB", 10L, "Books", (long) rs.size(), rs.isEmpty() ? 0L : bytes / rs.size(), bytes, 0L, 0L, 0L,
                            ai == null ? null : nextAuto(sc, rs, false), null, null, null, "utf8mb4_unicode_ci", null, "", sc.kv ? "key-value table" : sc.comment});
                }
            }
            case "CHARSET" -> { for (String c : List.of("Charset", "Description", "Default collation", "Maxlen")) cols.add(col(c)); if (like.test("utf8mb4")) rows.add(new Object[] {"utf8mb4", "UTF-8 Unicode", "utf8mb4_unicode_ci", 4L}); if (like.test("utf8")) rows.add(new Object[] {"utf8", "UTF-8 Unicode", "utf8_general_ci", 3L}); }
            case "COLLATION" -> { for (String c : List.of("Collation", "Charset", "Id", "Default", "Compiled", "Sortlen")) cols.add(col(c)); for (String c : List.of("utf8mb4_unicode_ci", "utf8mb4_general_ci", "utf8mb4_unicode_520_ci", "utf8mb4_0900_ai_ci")) if (like.test(c)) rows.add(new Object[] {c, "utf8mb4", 224L, c.equals("utf8mb4_unicode_ci") ? "Yes" : "", "Yes", 8L}); }
            case "ENGINES" -> { for (String c : List.of("Engine", "Support", "Comment", "Transactions", "XA", "Savepoints")) cols.add(col(c)); rows.add(new Object[] {"MinecraftDB", "DEFAULT", "Rows are written books in barrels", "NO", "NO", "NO"}); }
            case "GRANTS" -> { cols.add(col("Grants for current user")); rows.add(new Object[] {"GRANT ALL PRIVILEGES ON `" + database + "`.* TO CURRENT_USER"}); }
            case "PROCESSLIST" -> { for (String c : List.of("Id", "User", "Host", "db", "Command", "Time", "State", "Info")) cols.add(col(c)); rows.add(new Object[] {ses.id, "minecraft", "localhost", ses.db, "Query", 0L, "", "SHOW PROCESSLIST"}); }
            default -> cols.add(col("Value")); // WARNINGS, ERRORS, EMPTY, PLUGINS ... : empty result
        }
        if (s.where() != null) {
            List<String> names = new ArrayList<>(); for (Column c : cols) names.add(c.name);
            Source src = new Source("show", "show", null, names, rows, null);
            List<Object[]> filtered = new ArrayList<>();
            for (Object[] r : rows) if (Boolean.TRUE.equals(MyValues.truth(eval(s.where(), new Env(List.of(src), new Object[][] {r}, null, null, ses))))) filtered.add(r);
            rows = filtered;
        }
        return new Result(cols, rows);
    }
    private static Column col(String n) { return new Column(n, "", "", n, null); }

    String createSql(Schema s) {
        StringBuilder b = new StringBuilder("CREATE TABLE `").append(s.table).append("` (\n");
        List<String> parts = new ArrayList<>();
        for (ColumnInfo c : s.columns) {
            StringBuilder p = new StringBuilder("  `").append(c.name).append("` ").append(c.type);
            if (c.notNull) p.append(" NOT NULL");
            if (c.autoInc) p.append(" AUTO_INCREMENT");
            if (c.defaultNow) p.append(" DEFAULT CURRENT_TIMESTAMP");
            else if (c.hasDefault) p.append(" DEFAULT ").append(c.def == null ? "NULL" : MyValues.isNum(c.def) ? MyValues.str(c.def) : "'" + MyValues.str(c.def).replace("'", "''") + "'");
            else if (!c.notNull) p.append(" DEFAULT NULL");
            if (c.onUpdateNow) p.append(" ON UPDATE CURRENT_TIMESTAMP");
            if (!c.comment.isEmpty()) p.append(" COMMENT '").append(c.comment.replace("'", "''")).append("'");
            parts.add(p.toString());
        }
        for (IndexInfo ix : s.indexes) {
            StringBuilder p = new StringBuilder("  ");
            p.append(switch (ix.kind) { case "PRIMARY" -> "PRIMARY KEY "; case "UNIQUE" -> "UNIQUE KEY `" + ix.name + "` "; case "FULLTEXT" -> "FULLTEXT KEY `" + ix.name + "` "; default -> "KEY `" + ix.name + "` "; });
            List<String> cs = new ArrayList<>();
            for (int k = 0; k < ix.columns.size(); k++) cs.add("`" + ix.columns.get(k) + "`" + (ix.lengths.size() > k && ix.lengths.get(k) != null ? "(" + ix.lengths.get(k) + ")" : ""));
            p.append('(').append(String.join(",", cs)).append(')');
            parts.add(p.toString());
        }
        b.append(String.join(",\n", parts)).append("\n) ENGINE=MinecraftDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
        return b.toString();
    }

    Source infoSchema(TableRef ref) {
        String t = ref.name().toUpperCase(Locale.ROOT);
        List<String> cols; List<Object[]> rows = new ArrayList<>();
        switch (t) {
            case "SCHEMATA" -> {
                cols = List.of("CATALOG_NAME", "SCHEMA_NAME", "DEFAULT_CHARACTER_SET_NAME", "DEFAULT_COLLATION_NAME", "SQL_PATH");
                rows.add(new Object[] {"def", "information_schema", "utf8mb3", "utf8mb3_general_ci", null});
                rows.add(new Object[] {"def", database, "utf8mb4", "utf8mb4_unicode_ci", null});
            }
            case "TABLES" -> {
                cols = List.of("TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "TABLE_TYPE", "ENGINE", "VERSION", "ROW_FORMAT", "TABLE_ROWS", "AVG_ROW_LENGTH", "DATA_LENGTH",
                        "MAX_DATA_LENGTH", "INDEX_LENGTH", "DATA_FREE", "AUTO_INCREMENT", "CREATE_TIME", "UPDATE_TIME", "CHECK_TIME", "TABLE_COLLATION", "CHECKSUM", "CREATE_OPTIONS", "TABLE_COMMENT");
                for (String name : userTables()) {
                    Schema sc = schema(name); List<Row> rs = rows(sc);
                    long bytes = 0; for (Row r : rs) bytes += r.raw.length();
                    rows.add(new Object[] {"def", database, name, "BASE TABLE", "MinecraftDB", 10L, "Books", (long) rs.size(), rs.isEmpty() ? 0L : bytes / rs.size(), bytes,
                            0L, 0L, 0L, sc.autoColumn() == null ? null : nextAuto(sc, rs, false), null, null, null, "utf8mb4_unicode_ci", null, "", sc.comment});
                }
            }
            case "COLUMNS" -> {
                cols = List.of("TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME", "ORDINAL_POSITION", "COLUMN_DEFAULT", "IS_NULLABLE", "DATA_TYPE",
                        "CHARACTER_MAXIMUM_LENGTH", "CHARACTER_OCTET_LENGTH", "NUMERIC_PRECISION", "NUMERIC_SCALE", "DATETIME_PRECISION", "CHARACTER_SET_NAME", "COLLATION_NAME",
                        "COLUMN_TYPE", "COLUMN_KEY", "EXTRA", "PRIVILEGES", "COLUMN_COMMENT", "GENERATION_EXPRESSION", "SRS_ID");
                for (String name : userTables()) {
                    Schema sc = schema(name);
                    for (int i = 0; i < sc.columns.size(); i++) {
                        ColumnInfo c = sc.columns.get(i);
                        String key = ""; for (IndexInfo ix : sc.indexes) if (ix.columns.get(0).equalsIgnoreCase(c.name)) key = ix.kind.equals("PRIMARY") ? "PRI" : key.isEmpty() ? (ix.kind.equals("UNIQUE") ? "UNI" : "MUL") : key;
                        rows.add(new Object[] {"def", database, name, c.name, (long) i + 1, c.defaultNow ? "CURRENT_TIMESTAMP" : c.hasDefault ? MyValues.str(c.def) : null, c.notNull ? "NO" : "YES",
                                c.base(), c.numeric() || c.temporal() ? null : 65535L, c.numeric() || c.temporal() ? null : 262140L, c.numeric() ? 19L : null, c.numeric() ? 0L : null, null,
                                c.numeric() || c.temporal() ? null : "utf8mb4", c.numeric() || c.temporal() ? null : "utf8mb4_unicode_ci", c.type, key, c.autoInc ? "auto_increment" : "", "select,insert,update,references", c.comment, "", null});
                    }
                }
            }
            case "STATISTICS" -> {
                cols = List.of("TABLE_CATALOG", "TABLE_SCHEMA", "TABLE_NAME", "NON_UNIQUE", "INDEX_SCHEMA", "INDEX_NAME", "SEQ_IN_INDEX", "COLUMN_NAME", "COLLATION", "CARDINALITY", "SUB_PART", "PACKED", "NULLABLE", "INDEX_TYPE", "COMMENT", "INDEX_COMMENT");
                for (String name : userTables()) { Schema sc = schema(name); for (IndexInfo ix : sc.indexes) for (int k = 0; k < ix.columns.size(); k++)
                    rows.add(new Object[] {"def", database, name, ix.kind.equals("PRIMARY") || ix.kind.equals("UNIQUE") ? 0L : 1L, database, ix.name, (long) k + 1, ix.columns.get(k), "A", null, null, null, "", "BTREE", "", ""}); }
            }
            case "ENGINES" -> { cols = List.of("ENGINE", "SUPPORT", "COMMENT", "TRANSACTIONS", "XA", "SAVEPOINTS"); rows.add(new Object[] {"MinecraftDB", "DEFAULT", "Rows are written books in barrels", "NO", "NO", "NO"}); }
            case "CHARACTER_SETS" -> { cols = List.of("CHARACTER_SET_NAME", "DEFAULT_COLLATE_NAME", "DESCRIPTION", "MAXLEN"); rows.add(new Object[] {"utf8mb4", "utf8mb4_unicode_ci", "UTF-8 Unicode", 4L}); }
            case "COLLATIONS" -> { cols = List.of("COLLATION_NAME", "CHARACTER_SET_NAME", "ID", "IS_DEFAULT", "IS_COMPILED", "SORTLEN"); rows.add(new Object[] {"utf8mb4_unicode_ci", "utf8mb4", 224L, "Yes", "Yes", 8L}); }
            case "KEY_COLUMN_USAGE", "REFERENTIAL_CONSTRAINTS", "TABLE_CONSTRAINTS", "ROUTINES", "TRIGGERS", "VIEWS", "PARTITIONS", "EVENTS", "PARAMETERS", "PROCESSLIST", "USER_PRIVILEGES", "SCHEMA_PRIVILEGES", "TABLE_PRIVILEGES", "COLUMN_PRIVILEGES", "PLUGINS", "FILES", "INNODB_TABLES", "INNODB_TABLESTATS" ->
                cols = List.of("TABLE_SCHEMA", "TABLE_NAME", "CONSTRAINT_NAME", "COLUMN_NAME", "REFERENCED_TABLE_NAME", "REFERENCED_COLUMN_NAME", "ROUTINE_SCHEMA", "ROUTINE_NAME", "ROUTINE_TYPE", "TRIGGER_SCHEMA", "EVENT_OBJECT_TABLE", "CONSTRAINT_TYPE", "CONSTRAINT_SCHEMA");
            default -> throw new MyAst.MyError(1109, "42S02", "Unknown table '" + ref.name() + "' in information_schema");
        }
        return new Source(ref.label(), ref.name(), null, cols, rows, null);
    }

    // ------------------------------------------------------------------ writes

    long nextAuto(Schema s, List<Row> rows, boolean take) {
        ColumnInfo ai = s.autoColumn();
        int idx = s.columns.indexOf(ai);
        long max = 0;
        for (Row r : rows) { Object v = r.v[idx]; if (v != null) max = Math.max(max, MyValues.lng(v)); }
        AtomicLong high = autoInc.computeIfAbsent(s.table, x -> new AtomicLong());
        long next = Math.max(max, high.get()) + 1;
        if (take) high.set(next);
        return next;
    }

    private void applyAll(String table, List<Sql.Write> writes) {
        if (writes.isEmpty()) return;
        if (writes.size() > Sql.MAX_WRITES * 4) throw new MyAst.MyError(1105, "HY000", "Statement would change " + writes.size() + " rows; MinecraftDB allows 4000 per statement");
        try { store.apply(table, writes); }
        catch (RestApi.ApiException e) { throw storeError(e); }
    }
    static MyAst.MyError storeError(RestApi.ApiException e) {
        return switch (e.code) {
            case "table_full" -> new MyAst.MyError(1114, "HY000", "The table is full (all barrels of this room are full)");
            case "precondition_failed", "record_not_found" -> new MyAst.MyError(1213, "40001", "Deadlock found when trying to get lock; a book changed meanwhile, try restarting transaction");
            case "value_too_large", "invalid_value" -> new MyAst.MyError(1406, "22001", "Data too long for one book (100 pages)");
            default -> new MyAst.MyError(1105, "HY000", "MinecraftDB: " + e.getMessage());
        };
    }

    /** Values of a full row in schema order, applying defaults, auto-increment and type coercion. */
    private Object[] buildRow(Session ses, Schema s, List<String> cols, List<Expr> vals, Env env, List<Row> existing, List<Object[]> pending, long[] firstAuto) {
        Object[] v = new Object[s.columns.size()];
        boolean[] given = new boolean[v.length];
        for (int k = 0; k < cols.size(); k++) {
            int i = s.index(cols.get(k));
            if (i < 0) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + cols.get(k) + "' in 'field list'");
            Expr e = vals.get(k);
            if (e instanceof Default) continue;
            v[i] = eval(e, env); given[i] = true;
        }
        for (int i = 0; i < v.length; i++) {
            ColumnInfo c = s.columns.get(i);
            if (c.autoInc && (!given[i] || v[i] == null || (MyValues.isNum(v[i]) || v[i] instanceof String) && MyValues.lng(v[i]) == 0)) {
                List<Row> all = new ArrayList<>(existing);
                for (Object[] p : pending) all.add(new Row(p, "", "", ""));
                long n = nextAuto(s, all, true);
                v[i] = n; if (firstAuto[0] == 0) firstAuto[0] = n;
                continue;
            }
            if (!given[i]) v[i] = c.defaultNow ? MyValues.now() : c.hasDefault ? c.def : c.notNull ? c.implicitDefault() : null;
            else if (v[i] == null && c.notNull) v[i] = c.implicitDefault(); // non-strict: NULL into NOT NULL -> implicit default with warning
            v[i] = coerceStatic(c, v[i]);
            if (c.autoInc && v[i] != null) { AtomicLong high = autoInc.computeIfAbsent(s.table, x -> new AtomicLong()); high.accumulateAndGet(MyValues.lng(v[i]), Math::max); }
        }
        return v;
    }

    /** The first unique index that the row collides with among others (identity excluded), or null. */
    private Object[] conflict(Schema s, Object[] row, Collection<Object[]> others, Object[] self, String[] keyName) {
        for (IndexInfo ix : s.uniques()) {
            List<Object> k = uniqueKey(s, ix, row);
            if (k == null) continue;
            for (Object[] o : others) {
                if (o == self) continue;
                if (k.equals(uniqueKey(s, ix, o))) { keyName[0] = ix.kind.equals("PRIMARY") ? "PRIMARY" : ix.name; keyName[1] = String.join("-", k.stream().map(x -> String.valueOf(x)).toList()); keyName[1] = describeKey(s, ix, row); return o; }
            }
        }
        return null;
    }
    private static List<Object> uniqueKey(Schema s, IndexInfo ix, Object[] row) {
        List<Object> k = new ArrayList<>();
        for (int c = 0; c < ix.columns.size(); c++) {
            Object v = row[s.index(ix.columns.get(c))];
            if (v == null) return null;
            Integer len = ix.lengths.size() > c ? ix.lengths.get(c) : null;
            if (len != null && v instanceof String str && str.length() > len) v = str.substring(0, len);
            k.add(MyValues.groupKey(v));
        }
        return k;
    }
    private static String describeKey(Schema s, IndexInfo ix, Object[] row) {
        List<String> p = new ArrayList<>(); for (String c : ix.columns) p.add(MyValues.str(row[s.index(c)]));
        return String.join("-", p);
    }

    Result insert(Session ses, InsertStmt ins) {
        Schema s = schema(ins.table());
        List<Row> existing = rows(s);
        List<String> cols = ins.columns();
        if (cols == null) { cols = new ArrayList<>(); for (ColumnInfo c : s.columns) cols.add(c.name); }
        List<List<Expr>> valueRows = new ArrayList<>(ins.rows());
        if (ins.select() != null) {
            QueryResult q = select(ses, ins.select(), null);
            for (Object[] r : q.rows) { List<Expr> l = new ArrayList<>(); for (Object o : r) l.add(new Lit(o)); valueRows.add(l); }
        }
        for (List<Expr> r : valueRows) if (r.size() != cols.size()) throw new MyAst.MyError(1136, "21S01", "Column count doesn't match value count at row " + (valueRows.indexOf(r) + 1));
        if (s.kv) return insertKv(ses, s, existing, cols, valueRows, ins);

        // working set: identity map of current rows
        LinkedHashMap<Object[], Row> working = new LinkedHashMap<>();
        for (Row r : existing) working.put(r.v, r);
        Map<Object[], String> newKeys = new IdentityHashMap<>();
        Set<Object[]> touched = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Row> removed = new HashSet<>();
        long affected = 0; long[] firstAuto = {0};
        Env base = new Env(List.of(), new Object[0][], null, null, ses);
        List<Object[]> pending = new ArrayList<>();
        int warnings = 0;
        for (List<Expr> vals : valueRows) {
            Object[] row = buildRow(ses, s, cols, vals, base, existing, pending, firstAuto);
            String[] keyName = new String[2];
            Object[] hit = conflict(s, row, working.keySet(), null, keyName);
            if (hit == null) { working.put(row, null); pending.add(row); touched.add(row); affected++; continue; }
            if (ins.replace()) {
                while (hit != null) { Row old = working.remove(hit); if (old != null) removed.add(old); touched.remove(hit); affected++; hit = conflict(s, row, working.keySet(), null, keyName); }
                working.put(row, null); pending.add(row); touched.add(row); affected++;
                continue;
            }
            if (ins.onDup() != null) {
                Source src = new Source(s.table, s.table, s, names(s), List.of(), null);
                Env env = new Env(List.of(src), new Object[][] {hit}, null, null, ses);
                env.insertRow = row; env.insertSchema = s;
                Object[] updated = hit.clone();
                for (Expr[] set : ins.onDup()) {
                    int i = s.index(((Col) set[0]).name());
                    if (i < 0) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + ((Col) set[0]).name() + "' in 'field list'");
                    Object nv = set[1] instanceof Default ? defaultOf(s.columns.get(i)) : eval(set[1], env.withTuple(new Object[][] {updated}));
                    updated[i] = coerceStatic(s.columns.get(i), nv == null && s.columns.get(i).notNull ? s.columns.get(i).implicitDefault() : nv);
                }
                if (!sameRow(hit, updated)) {
                    Object[] clash = conflict(s, updated, working.keySet(), hit, keyName);
                    if (clash != null) throw new MyAst.MyError(1062, "23000", "Duplicate entry '" + keyName[1] + "' for key '" + s.table + "." + keyName[0] + "'");
                    Row old = working.remove(hit);
                    working.put(updated, old);
                    touched.remove(hit); touched.add(updated);
                    if (old != null) newKeys.put(updated, old.key);
                    affected += 2;
                    ColumnInfo ai = s.autoColumn();
                    if (ai != null && firstAuto[0] == 0) firstAuto[0] = MyValues.lng(updated[s.columns.indexOf(ai)]);
                }
                continue;
            }
            if (ins.ignore()) { warnings++; continue; }
            throw new MyAst.MyError(1062, "23000", "Duplicate entry '" + keyName[1] + "' for key '" + s.table + "." + keyName[0] + "'");
        }
        // writes: deletions first, then inserts/updates
        List<Sql.Write> w = new ArrayList<>();
        for (Row r : removed) w.addAll(deleteRow(r));
        Set<String> usedKeys = new HashSet<>(); for (Row r : existing) if (!removed.contains(r)) usedKeys.add(r.key);
        for (Object[] row : touched) {
            Row old = working.get(row);
            if (old != null) { w.addAll(putRow(s, old.key, row, old)); continue; }
            String key = keyFor(s, row);
            while (usedKeys.contains(key)) key = keyFor(new Schema(s.table, false), row); // collision with a legacy key: random id
            usedKeys.add(key);
            w.addAll(putRow(s, key, row, null));
        }
        applyAll(s.table, w);
        if (firstAuto[0] != 0) ses.lastInsertId = firstAuto[0];
        String info = valueRows.size() > 1 ? "Records: " + valueRows.size() + "  Duplicates: " + (valueRows.size() - pending.size()) + "  Warnings: " + warnings : null;
        return new Result(affected, firstAuto[0], info);
    }
    private static Object defaultOf(ColumnInfo c) { return c.defaultNow ? MyValues.now() : c.hasDefault ? c.def : c.notNull ? c.implicitDefault() : null; }
    private static boolean sameRow(Object[] a, Object[] b) {
        for (int i = 0; i < a.length; i++) { if (a[i] == null || b[i] == null) { if (a[i] != b[i]) return false; continue; } if (!MyValues.str(a[i]).equals(MyValues.str(b[i]))) return false; }
        return true;
    }
    private static List<String> names(Schema s) { List<String> l = new ArrayList<>(); for (ColumnInfo c : s.columns) l.add(c.name); return l; }

    private Result insertKv(Session ses, Schema s, List<Row> existing, List<String> cols, List<List<Expr>> rows, InsertStmt ins) {
        Map<String, Row> byKey = new HashMap<>(); for (Row r : existing) byKey.put(r.key, r);
        List<Sql.Write> w = new ArrayList<>(); long affected = 0;
        Env base = new Env(List.of(), new Object[0][], null, null, ses);
        for (List<Expr> vals : rows) {
            String key = null, value = null;
            for (int k = 0; k < cols.size(); k++) {
                Object v = vals.get(k) instanceof Default ? null : eval(vals.get(k), base);
                if (cols.get(k).equalsIgnoreCase("key")) key = MyValues.str(v);
                else if (cols.get(k).equalsIgnoreCase("value")) value = MyValues.str(v);
                else if (!cols.get(k).equalsIgnoreCase("version")) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + cols.get(k) + "' in 'field list'");
            }
            if (key == null) throw new MyAst.MyError(1364, "HY000", "Field 'key' doesn't have a default value");
            try { key = BookCodec.name(key); } catch (IllegalArgumentException e) { throw new MyAst.MyError(1406, "22001", "Keys use 1-24 letters, numbers, _ or -"); }
            if (value == null) value = "";
            Row old = byKey.get(key);
            if (old != null && !ins.replace() && ins.onDup() == null) { if (ins.ignore()) continue; throw new MyAst.MyError(1062, "23000", "Duplicate entry '" + key + "' for key '" + s.table + ".PRIMARY'"); }
            w.add(new Sql.Write(key, value, old == null ? null : old.etag, old == null, false));
            affected += old == null ? 1 : 2;
        }
        applyAll(s.table, w);
        return new Result(affected, 0, null);
    }

    /** Targets of UPDATE/DELETE: tuples of the FROM clause. */
    private record Matched(List<Source> sources, List<Object[][]> tuples) {}
    private Matched match(Session ses, List<Join> from, Expr where, List<Order> order, Expr limit) {
        List<Source> sources = new ArrayList<>();
        List<Object[][]> tuples = tuples(ses, from, where, null, sources);
        if (order != null && !order.isEmpty()) {
            List<Object[][]> sorted = new ArrayList<>(tuples);
            Map<Object[][], Object[]> keys = new IdentityHashMap<>();
            for (Object[][] t : sorted) { Object[] k = new Object[order.size()]; Env e = new Env(sources, t, null, null, ses); for (int i = 0; i < k.length; i++) k[i] = eval(order.get(i).e(), e); keys.put(t, k); }
            sorted.sort((a, b) -> { for (int i = 0; i < order.size(); i++) { int r = MyValues.order(keys.get(a)[i], keys.get(b)[i]); if (r != 0) return order.get(i).desc() ? -r : r; } return 0; });
            tuples = sorted;
        }
        if (limit != null) { long l = MyValues.lng(eval(limit, new Env(List.of(), new Object[0][], null, null, ses))); if (tuples.size() > l) tuples = new ArrayList<>(tuples.subList(0, (int) Math.max(0, l))); }
        return new Matched(sources, tuples);
    }

    Result update(Session ses, UpdateStmt u) {
        Matched m = match(ses, u.tables(), u.where(), u.order(), u.limit());
        // all SET targets must belong to one table
        int target = -1;
        for (Expr[] set : u.sets()) {
            Col c = (Col) set[0];
            int[] at = resolveIn(c, m.sources);
            if (at == null) throw new MyAst.MyError(1054, "42S22", "Unknown column '" + c.name() + "' in 'field list'");
            if (target >= 0 && at[0] != target) throw new MyAst.MyError(1235, "42000", "UPDATE of more than one table is not supported by MinecraftDB");
            target = at[0];
        }
        Source src = m.sources.get(target);
        if (src.stored == null) throw new MyAst.MyError(1288, "HY000", "The target table " + src.alias + " of the UPDATE is not updatable");
        Schema s = src.schema;
        Map<Object[], Row> byRow = new IdentityHashMap<>();
        for (Row r : src.stored) byRow.put(r.v, r);
        LinkedHashMap<Object[], Object[]> changes = new LinkedHashMap<>(); // old -> new (identity)
        Set<Object[]> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        long matched = 0;
        for (Object[][] t : m.tuples) {
            Object[] old = t[target];
            if (!byRow.containsKey(old) || !seen.add(old)) continue;
            matched++;
            Object[] nv = old.clone();
            Object[][] tt = t.clone(); tt[target] = nv;
            for (Expr[] set : u.sets()) {
                int i = s.index(((Col) set[0]).name());
                Object v = set[1] instanceof Default ? defaultOf(s.columns.get(i)) : eval(set[1], new Env(m.sources, tt, null, null, ses));
                ColumnInfo c = s.columns.get(i);
                nv[i] = s.kv ? v : coerceStatic(c, v == null && c.notNull ? c.implicitDefault() : v);
            }
            if (!s.kv) for (int i = 0; i < nv.length; i++) if (s.columns.get(i).onUpdateNow && !sameRow(old, nv)) {
                boolean explicit = false; for (Expr[] set : u.sets()) if (((Col) set[0]).name().equalsIgnoreCase(s.columns.get(i).name)) explicit = true;
                if (!explicit) nv[i] = MyValues.now();
            }
            if (!sameRow(old, nv)) changes.put(old, nv);
        }
        List<Sql.Write> w = new ArrayList<>();
        if (s.kv) {
            for (Map.Entry<Object[], Object[]> e : changes.entrySet()) {
                Row r = byRow.get(e.getKey());
                if (!MyValues.str(e.getValue()[0]).equals(r.key) || !String.valueOf(e.getValue()[2]).equals(String.valueOf(r.v[2])))
                    throw new MyAst.MyError(1235, "42000", "key and version of a key-value table cannot be changed");
                w.add(new Sql.Write(r.key, MyValues.str(e.getValue()[1]), r.etag, false, false));
            }
        } else {
            // uniqueness against the final state
            List<Object[]> finalRows = new ArrayList<>();
            for (Row r : src.stored) finalRows.add(changes.getOrDefault(r.v, r.v));
            String[] keyName = new String[2];
            for (Object[] nv : changes.values()) {
                Object[] clash = conflict(s, nv, finalRows, nv, keyName);
                if (clash != null) {
                    if (u.ignore()) throw new MyError(1235, "42000", "UPDATE IGNORE conflict");
                    throw new MyAst.MyError(1062, "23000", "Duplicate entry '" + keyName[1] + "' for key '" + s.table + "." + keyName[0] + "'");
                }
            }
            for (Map.Entry<Object[], Object[]> e : changes.entrySet()) {
                Row r = byRow.get(e.getKey());
                w.addAll(putRow(s, r.key, e.getValue(), r));
            }
        }
        applyAll(s.table, w);
        return new Result(changes.size(), 0, "Rows matched: " + matched + "  Changed: " + changes.size() + "  Warnings: 0");
    }

    Result delete(Session ses, DeleteStmt d) {
        Matched m = match(ses, d.from(), d.where(), d.order(), d.limit());
        long affected = 0;
        Map<String, Set<String>> deleted = new HashMap<>();
        for (String target : d.targets()) {
            int idx = -1;
            for (int i = 0; i < m.sources.size(); i++) { Source s = m.sources.get(i); if (s.alias.equalsIgnoreCase(target) || s.table != null && s.table.equalsIgnoreCase(target) && idx < 0) idx = i; }
            if (idx < 0) throw new MyAst.MyError(1109, "42S02", "Unknown table '" + target + "' in MULTI DELETE");
            Source src = m.sources.get(idx);
            if (src.stored == null) throw new MyAst.MyError(1288, "HY000", "The target table " + target + " of the DELETE is not updatable");
            Map<Object[], Row> byRow = new IdentityHashMap<>();
            for (Row r : src.stored) byRow.put(r.v, r);
            Set<Object[]> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Sql.Write> w = new ArrayList<>();
            for (Object[][] t : m.tuples) {
                Object[] r = t[idx];
                if (r == null || !seen.add(r)) continue;
                Row row = byRow.get(r);
                if (row != null && deleted.computeIfAbsent(src.table, x -> new HashSet<>()).add(row.key)) { w.addAll(deleteRow(row)); affected++; }
            }
            applyAll(src.table, w);
        }
        return new Result(affected, 0, null);
    }
}
