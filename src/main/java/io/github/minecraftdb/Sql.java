package io.github.minecraftdb;

import com.google.gson.*;
import java.math.*;
import java.util.*;

/**
 * Small read-only SQL dialect over one MinecraftDB table.
 *
 * <p>Every table has the columns {@code key}, {@code value} and {@code version}. Any other identifier is a field
 * inside the JSON value: {@code name}, {@code address.city}, {@code "odd-name"}; {@code value.key} reaches a JSON
 * field that is itself called key. Pure Java, no Bukkit: the caller supplies the rows.</p>
 */
public final class Sql {
    public static final int MAX_SQL = 10_000;
    public static final int MAX_ROWS = 1000;

    public static final int MAX_WRITES = 1000;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    /** Parse error or runtime error. Reported as 400 invalid_sql unless a status is given. */
    public static final class SqlException extends RuntimeException {
        public final int status; public final String code;
        public SqlException(String message) { this(400, "invalid_sql", message); }
        public SqlException(int status, String code, String message) { super(message); this.status = status; this.code = code; }
    }

    public enum Kind { SELECT, SHOW, INSERT, UPDATE, DELETE }

    /** One planned write. value == null deletes. ifMatch is the ETag read while planning (null for inserts). */
    public record Write(String key, String value, String ifMatch, boolean ifNoneMatch, boolean skipIfExists) {}

    private Sql() {}

    // ------------------------------------------------------------------ public API

    /** A parsed statement. table() is null for SELECT without FROM and for SHOW TABLES. */
    public static final class Statement {
        final boolean showTables;
        final Select select;
        final Mutation mutation;
        Statement(boolean showTables, Select select) { this(showTables, select, null); }
        Statement(boolean showTables, Select select, Mutation mutation) { this.showTables = showTables; this.select = select; this.mutation = mutation; }
        public boolean showTables() { return showTables; }
        public Kind kind() { return mutation != null ? mutation.kind : showTables ? Kind.SHOW : Kind.SELECT; }
        public boolean isWrite() { return mutation != null; }
        public String table() { return mutation != null ? mutation.table : select == null ? null : select.table; }
        /** Writes for INSERT/UPDATE/DELETE, computed from all current rows of table(). Nothing is written here. */
        public List<Write> plan(List<RestApi.Record> rows) { return mutation.plan(rows); }
        /** True when the statement needs record values, false when key/version are enough. */
        public boolean needsValues() { return select != null && select.needsValues; }

        /** Runs the statement over the given rows (all rows of table()). */
        public Map<String, Object> execute(List<RestApi.Record> rows) { return select.run(rows); }

        public Map<String, Object> tables(List<String> names) {
            List<List<Object>> out = new ArrayList<>();
            List<String> sorted = new ArrayList<>(names); Collections.sort(sorted);
            for (String n : sorted) out.add(List.of(n));
            return result(List.of("table"), out, false);
        }
    }

    public static Statement parse(String sql) {
        if (sql == null || sql.isBlank()) throw new SqlException("Empty statement.");
        if (sql.length() > MAX_SQL) throw new SqlException("Statement longer than " + MAX_SQL + " characters.");
        Parser p = new Parser(new Lexer(sql).tokens());
        Statement s = p.statement();
        return s;
    }

    static Map<String, Object> result(List<String> columns, List<List<Object>> rows, boolean truncated) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        List<List<Object>> json = new ArrayList<>(rows.size());
        for (List<Object> r : rows) {
            List<Object> o = new ArrayList<>(r.size());
            for (Object v : r) o.add(v instanceof BigDecimal d ? jsonNumber(d) : v);
            json.add(o);
        }
        out.put("rows", json);
        out.put("row_count", rows.size());
        out.put("truncated", truncated);
        return out;
    }

    static Number jsonNumber(BigDecimal d) {
        BigDecimal s = d.stripTrailingZeros();
        if (s.scale() <= 0 && s.precision() - s.scale() <= 18) return s.longValueExact();
        return s;
    }

    // ------------------------------------------------------------------ lexer

    enum T { IDENT, QIDENT, STRING, NUMBER, SYMBOL, EOF }
    record Tok(T type, String text, int pos) {
        boolean is(String kw) { return type == T.IDENT && text.equalsIgnoreCase(kw); }
        boolean sym(String s) { return type == T.SYMBOL && text.equals(s); }
    }

    static final class Lexer {
        private final String s; private int i;
        Lexer(String s) { this.s = s; }
        List<Tok> tokens() {
            List<Tok> out = new ArrayList<>();
            while (true) {
                skip();
                if (i >= s.length()) { out.add(new Tok(T.EOF, "", i)); return out; }
                int start = i; char c = s.charAt(i);
                if (Character.isLetter(c) || c == '_') {
                    while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                    out.add(new Tok(T.IDENT, s.substring(start, i), start));
                } else if (Character.isDigit(c) || (c == '.' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
                    while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                    if (i < s.length() && s.charAt(i) == '.' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) { i++; while (i < s.length() && Character.isDigit(s.charAt(i))) i++; }
                    if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                        int j = i + 1;
                        if (j < s.length() && (s.charAt(j) == '+' || s.charAt(j) == '-')) j++;
                        if (j < s.length() && Character.isDigit(s.charAt(j))) { i = j; while (i < s.length() && Character.isDigit(s.charAt(i))) i++; }
                    }
                    out.add(new Tok(T.NUMBER, s.substring(start, i), start));
                } else if (c == '\'' || c == '"') {
                    StringBuilder b = new StringBuilder(); i++;
                    while (true) {
                        if (i >= s.length()) throw new SqlException("Unterminated " + (c == '\'' ? "string" : "quoted identifier") + " at position " + (start + 1) + ".");
                        char d = s.charAt(i++);
                        if (d == c) { if (i < s.length() && s.charAt(i) == c) { b.append(c); i++; } else break; }
                        else b.append(d);
                    }
                    out.add(new Tok(c == '\'' ? T.STRING : T.QIDENT, b.toString(), start));
                } else {
                    String two = i + 1 < s.length() ? s.substring(i, i + 2) : "";
                    if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=") || two.equals("||")) { i += 2; out.add(new Tok(T.SYMBOL, two, start)); }
                    else if ("=<>(),.*+-/%;".indexOf(c) >= 0) { i++; out.add(new Tok(T.SYMBOL, String.valueOf(c), start)); }
                    else throw new SqlException("Unexpected character '" + c + "' at position " + (start + 1) + ".");
                }
            }
        }
        private void skip() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c)) i++;
                else if (s.startsWith("--", i)) { while (i < s.length() && s.charAt(i) != '\n') i++; }
                else if (s.startsWith("/*", i)) { int e = s.indexOf("*/", i + 2); if (e < 0) throw new SqlException("Unterminated comment."); i = e + 2; }
                else return;
            }
        }
    }

    // ------------------------------------------------------------------ AST

    static final class Row {
        final RestApi.Record r; private JsonElement json; private boolean parsed;
        Row(RestApi.Record r) { this.r = r; }
        JsonElement json() {
            if (!parsed) { parsed = true; try { json = JsonParser.parseString(r.value()); } catch (RuntimeException e) { json = null; } }
            return json;
        }
    }
    /** Evaluation context: one row, or one group of rows when aggregating. */
    record Ctx(Row row, List<Row> group) {}

    interface Expr {
        Object eval(Ctx c);
        default boolean aggregate() { return false; }
        default boolean containsAggregate() { return aggregate(); }
        default boolean usesValue() { return false; }
    }

    record Lit(Object v) implements Expr { public Object eval(Ctx c) { return v; } }

    enum Col { KEY, VALUE, VERSION }
    record Column(Col col) implements Expr {
        public Object eval(Ctx c) {
            Row r = c.row(); if (r == null) return null;
            return switch (col) { case KEY -> r.r.key(); case VALUE -> r.r.value(); case VERSION -> BigDecimal.valueOf(r.r.version()); };
        }
        public boolean usesValue() { return col == Col.VALUE; }
    }

    record Field(List<String> path) implements Expr {
        public Object eval(Ctx c) {
            Row r = c.row(); if (r == null) return null;
            JsonElement cur = r.json();
            for (String part : path) {
                if (cur == null || !cur.isJsonObject()) return null;
                cur = cur.getAsJsonObject().get(part);
            }
            return fromJson(cur);
        }
        public boolean usesValue() { return true; }
    }

    static Object fromJson(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        if (e.isJsonPrimitive()) {
            JsonPrimitive p = e.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) { try { return new BigDecimal(p.getAsString()); } catch (NumberFormatException ex) { return p.getAsString(); } }
            return p.getAsString();
        }
        return e.toString();
    }

    record Unary(String op, Expr e) implements Expr {
        public Object eval(Ctx c) {
            Object v = e.eval(c);
            if (op.equals("NOT")) { Boolean b = bool(v); return b == null ? null : !b; }
            if (v == null) return null;
            return num(v, "-").negate();
        }
        public boolean containsAggregate() { return e.containsAggregate(); }
        public boolean usesValue() { return e.usesValue(); }
    }

    record Binary(String op, Expr l, Expr r) implements Expr {
        public Object eval(Ctx c) {
            switch (op) {
                case "AND" -> {
                    Boolean a = bool(l.eval(c)); if (Boolean.FALSE.equals(a)) return false;
                    Boolean b = bool(r.eval(c)); if (Boolean.FALSE.equals(b)) return false;
                    return a == null || b == null ? null : true;
                }
                case "OR" -> {
                    Boolean a = bool(l.eval(c)); if (Boolean.TRUE.equals(a)) return true;
                    Boolean b = bool(r.eval(c)); if (Boolean.TRUE.equals(b)) return true;
                    return a == null || b == null ? null : false;
                }
                default -> {}
            }
            Object a = l.eval(c), b = r.eval(c);
            if (a == null || b == null) return null;
            switch (op) {
                case "||": return text(a) + text(b);
                case "=": return compare(a, b) == 0;
                case "<>": return compare(a, b) != 0;
                case "<": return compare(a, b) < 0;
                case "<=": return compare(a, b) <= 0;
                case ">": return compare(a, b) > 0;
                case ">=": return compare(a, b) >= 0;
                default: break;
            }
            BigDecimal x = num(a, op), y = num(b, op);
            return switch (op) {
                case "+" -> x.add(y);
                case "-" -> x.subtract(y);
                case "*" -> x.multiply(y);
                case "/" -> { if (y.signum() == 0) throw new SqlException("Division by zero."); yield x.divide(y, MathContext.DECIMAL64); }
                case "%" -> { if (y.signum() == 0) throw new SqlException("Division by zero."); yield x.remainder(y); }
                default -> throw new SqlException("Unknown operator " + op + ".");
            };
        }
        public boolean containsAggregate() { return l.containsAggregate() || r.containsAggregate(); }
        public boolean usesValue() { return l.usesValue() || r.usesValue(); }
    }

    record Like(Expr e, Expr pattern, boolean ci, boolean not) implements Expr {
        public Object eval(Ctx c) {
            Object v = e.eval(c), p = pattern.eval(c);
            if (v == null || p == null) return null;
            boolean m = like(text(v), text(p), ci);
            return not != m;
        }
        public boolean containsAggregate() { return e.containsAggregate() || pattern.containsAggregate(); }
        public boolean usesValue() { return e.usesValue() || pattern.usesValue(); }
    }

    record In(Expr e, List<Expr> list, boolean not) implements Expr {
        public Object eval(Ctx c) {
            Object v = e.eval(c); if (v == null) return null;
            boolean sawNull = false;
            for (Expr x : list) { Object o = x.eval(c); if (o == null) sawNull = true; else if (compare(v, o) == 0) return !not; }
            return sawNull ? null : not;
        }
        public boolean containsAggregate() { return e.containsAggregate() || list.stream().anyMatch(Expr::containsAggregate); }
        public boolean usesValue() { return e.usesValue() || list.stream().anyMatch(Expr::usesValue); }
    }

    record IsNull(Expr e, boolean not) implements Expr {
        public Object eval(Ctx c) { return (e.eval(c) == null) != not; }
        public boolean containsAggregate() { return e.containsAggregate(); }
        public boolean usesValue() { return e.usesValue(); }
    }

    record Between(Expr e, Expr lo, Expr hi, boolean not) implements Expr {
        public Object eval(Ctx c) {
            Object v = e.eval(c), a = lo.eval(c), b = hi.eval(c);
            if (v == null || a == null || b == null) return null;
            boolean in = compare(v, a) >= 0 && compare(v, b) <= 0;
            return in != not;
        }
        public boolean containsAggregate() { return e.containsAggregate() || lo.containsAggregate() || hi.containsAggregate(); }
        public boolean usesValue() { return e.usesValue() || lo.usesValue() || hi.usesValue(); }
    }

    record Func(String name, List<Expr> args) implements Expr {
        public Object eval(Ctx c) {
            List<Object> v = new ArrayList<>(args.size());
            for (Expr a : args) v.add(a.eval(c));
            switch (name) {
                case "COALESCE": for (Object o : v) if (o != null) return o; return null;
                default: break;
            }
            Object a = v.get(0);
            if (a == null) return null;
            return switch (name) {
                case "LOWER" -> text(a).toLowerCase(Locale.ROOT);
                case "UPPER" -> text(a).toUpperCase(Locale.ROOT);
                case "LENGTH" -> BigDecimal.valueOf(text(a).codePointCount(0, text(a).length()));
                case "TRIM" -> text(a).strip();
                case "ABS" -> num(a, name).abs();
                case "ROUND" -> {
                    int digits = v.size() > 1 && v.get(1) != null ? num(v.get(1), name).intValue() : 0;
                    yield num(a, name).setScale(digits, RoundingMode.HALF_UP);
                }
                case "SUBSTR" -> {
                    String s = text(a);
                    int[] cps = s.codePoints().toArray();
                    int from = Math.max(1, num(v.get(1), name).intValue());
                    int len = v.size() > 2 && v.get(2) != null ? Math.max(0, num(v.get(2), name).intValue()) : cps.length;
                    int start = Math.min(cps.length, from - 1), end = Math.min(cps.length, start + len);
                    yield new String(cps, start, end - start);
                }
                default -> throw new SqlException("Unknown function " + name + ".");
            };
        }
        public boolean containsAggregate() { return args.stream().anyMatch(Expr::containsAggregate); }
        public boolean usesValue() { return args.stream().anyMatch(Expr::usesValue); }
    }

    record Agg(String name, Expr arg, boolean distinct) implements Expr {
        public Object eval(Ctx c) {
            if (c.group() == null) throw new SqlException(name + "() is not allowed here.");
            if (arg == null) return BigDecimal.valueOf(c.group().size());
            List<Object> vals = new ArrayList<>();
            for (Row r : c.group()) { Object o = arg.eval(new Ctx(r, null)); if (o != null) vals.add(o); }
            if (distinct) { List<Object> d = new ArrayList<>(); for (Object o : vals) if (d.stream().noneMatch(x -> compare(x, o) == 0)) d.add(o); vals = d; }
            switch (name) {
                case "COUNT": return BigDecimal.valueOf(vals.size());
                case "MIN": case "MAX": {
                    Object best = null;
                    for (Object o : vals) if (best == null || (name.equals("MIN") ? compare(o, best) < 0 : compare(o, best) > 0)) best = o;
                    return best;
                }
                default: break;
            }
            if (vals.isEmpty()) return null;
            BigDecimal sum = BigDecimal.ZERO;
            for (Object o : vals) sum = sum.add(num(o, name));
            return name.equals("SUM") ? sum : sum.divide(BigDecimal.valueOf(vals.size()), MathContext.DECIMAL64);
        }
        public boolean aggregate() { return true; }
        public boolean usesValue() { return arg != null && arg.usesValue(); }
    }

    // ------------------------------------------------------------------ value helpers

    static Boolean bool(Object o) {
        if (o == null) return null;
        if (o instanceof Boolean b) return b;
        if (o instanceof BigDecimal d) return d.signum() != 0;
        throw new SqlException("Expected a boolean condition, got text '" + abbreviate(text(o)) + "'.");
    }
    static BigDecimal num(Object o, String op) {
        if (o instanceof BigDecimal d) return d;
        if (o instanceof String s) { try { return new BigDecimal(s.trim()); } catch (NumberFormatException e) { /* fall through */ } }
        throw new SqlException("Operator " + op + " needs numbers, got " + (o instanceof Boolean ? "a boolean" : "text '" + abbreviate(text(o)) + "'") + ".");
    }
    static String text(Object o) {
        if (o instanceof BigDecimal d) return jsonNumber(d).toString();
        return String.valueOf(o);
    }
    static String abbreviate(String s) { return s.length() > 40 ? s.substring(0, 37) + "..." : s; }

    /** Total order used by comparisons and ORDER BY: numbers numerically (numeric text too), else text. */
    static int compare(Object a, Object b) {
        if (a instanceof BigDecimal x && b instanceof BigDecimal y) return x.compareTo(y);
        if (a instanceof Boolean x && b instanceof Boolean y) return Boolean.compare(x, y);
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            BigDecimal x = asNumber(a), y = asNumber(b);
            if (x != null && y != null) return x.compareTo(y);
        }
        return text(a).compareTo(text(b));
    }
    private static BigDecimal asNumber(Object o) {
        if (o instanceof BigDecimal d) return d;
        if (o instanceof String s) { try { return new BigDecimal(s.trim()); } catch (NumberFormatException e) { return null; } }
        return null;
    }

    static boolean like(String s, String p, boolean ci) {
        if (ci) { s = s.toLowerCase(Locale.ROOT); p = p.toLowerCase(Locale.ROOT); }
        int[] a = s.codePoints().toArray(), q = p.codePoints().toArray();
        // iterative wildcard match: % any sequence, _ one character
        int i = 0, j = 0, star = -1, mark = 0;
        while (i < a.length) {
            if (j < q.length && (q[j] == '_' || q[j] == a[i])) { i++; j++; }
            else if (j < q.length && q[j] == '%') { star = j++; mark = i; }
            else if (star >= 0) { j = star + 1; i = ++mark; }
            else return false;
        }
        while (j < q.length && q[j] == '%') j++;
        return j == q.length;
    }

    // ------------------------------------------------------------------ SELECT

    record Item(Expr expr, String name) {}
    record Order(Expr expr, Integer position, String alias, boolean desc) {}

    static final class Select {
        boolean distinct, star, needsValues;
        List<Item> items = new ArrayList<>();
        String table;
        Expr where, having;
        List<Expr> groupBy = new ArrayList<>();
        List<Order> orderBy = new ArrayList<>();
        Long limit; long offset;

        boolean grouped() { return !groupBy.isEmpty() || having != null || items.stream().anyMatch(i -> i.expr.containsAggregate()); }

        Map<String, Object> run(List<RestApi.Record> records) {
            List<Row> rows = new ArrayList<>();
            if (table == null) rows.add(new Row(new RestApi.Record("", "", 0)));
            else {
                List<RestApi.Record> sorted = new ArrayList<>(records);
                sorted.sort(Comparator.comparing(RestApi.Record::key));
                for (RestApi.Record r : sorted) {
                    Row row = new Row(r);
                    if (where == null || Boolean.TRUE.equals(bool(where.eval(new Ctx(row, null))))) rows.add(row);
                }
            }
            List<String> columns = new ArrayList<>();
            List<Item> out = new ArrayList<>(items);
            if (star) { out = List.of(new Item(new Column(Col.KEY), "key"), new Item(new Column(Col.VALUE), "value"), new Item(new Column(Col.VERSION), "version")); }
            for (Item i : out) columns.add(i.name);

            List<Ctx> units = new ArrayList<>();
            if (table != null && grouped()) {
                Map<List<Object>, List<Row>> groups = new LinkedHashMap<>();
                for (Row r : rows) {
                    List<Object> k = new ArrayList<>();
                    for (Expr g : groupBy) k.add(normalize(g.eval(new Ctx(r, null))));
                    groups.computeIfAbsent(k, x -> new ArrayList<>()).add(r);
                }
                if (groups.isEmpty() && groupBy.isEmpty()) groups.put(List.of(), List.of());
                for (List<Row> g : groups.values()) {
                    Ctx c = new Ctx(g.isEmpty() ? null : g.get(0), g);
                    if (having == null || Boolean.TRUE.equals(bool(having.eval(c)))) units.add(c);
                }
            } else {
                for (Row r : rows) units.add(new Ctx(r, table == null ? List.of() : null));
            }

            record Out(List<Object> values, List<Object> sort) {}
            List<Out> result = new ArrayList<>(units.size());
            for (Ctx c : units) {
                List<Object> vals = new ArrayList<>(out.size());
                for (Item i : out) vals.add(i.expr.eval(c));
                List<Object> sort = new ArrayList<>(orderBy.size());
                for (Order o : orderBy) {
                    if (o.position != null) {
                        if (o.position < 1 || o.position > vals.size()) throw new SqlException("ORDER BY position " + o.position + " is out of range.");
                        sort.add(vals.get(o.position - 1));
                    } else if (o.alias != null && columns.contains(o.alias)) sort.add(vals.get(columns.indexOf(o.alias)));
                    else sort.add(o.expr.eval(c));
                }
                result.add(new Out(vals, sort));
            }
            if (!orderBy.isEmpty()) {
                result.sort((x, y) -> {
                    for (int k = 0; k < orderBy.size(); k++) {
                        Object a = x.sort.get(k), b = y.sort.get(k);
                        boolean desc = orderBy.get(k).desc;
                        int r;
                        if (a == null || b == null) r = a == b ? 0 : (a == null ? 1 : -1); // NULLS LAST ascending, FIRST descending
                        else r = compare(a, b);
                        if (r != 0) return desc ? -r : r;
                    }
                    return 0;
                });
            }
            List<List<Object>> rowsOut = new ArrayList<>();
            Set<List<Object>> seen = new HashSet<>();
            long skipped = 0; boolean truncated = false;
            long cap = limit == null ? Long.MAX_VALUE : limit;
            for (Out o : result) {
                if (distinct && !seen.add(normalizeAll(o.values))) continue;
                if (skipped < offset) { skipped++; continue; }
                if (rowsOut.size() >= cap) break;
                if (rowsOut.size() >= MAX_ROWS) { truncated = true; break; }
                rowsOut.add(o.values);
            }
            return result(columns, rowsOut, truncated);
        }
    }

    // ------------------------------------------------------------------ writes

    record Target(Col col, List<String> path) {}
    record Assignment(Target target, Expr expr) {}

    static final class Mutation {
        final Kind kind; final String table;
        final List<Target> columns = new ArrayList<>();
        final List<List<Expr>> values = new ArrayList<>();
        final List<Assignment> sets = new ArrayList<>();
        boolean doNothing;
        Expr where;
        Mutation(Kind kind, String table) { this.kind = kind; this.table = table; }

        List<Write> plan(List<RestApi.Record> records) {
            List<Write> out = new ArrayList<>();
            if (kind == Kind.INSERT) {
                Set<String> existing = new HashSet<>();
                for (RestApi.Record r : records) existing.add(r.key());
                Set<String> mine = new HashSet<>();
                Ctx none = new Ctx(null, null);
                int n = 0;
                for (List<Expr> row : values) {
                    n++;
                    String key = null; String raw = null; JsonObject obj = new JsonObject();
                    for (int c = 0; c < columns.size(); c++) {
                        Target t = columns.get(c); Object v = row.get(c).eval(none);
                        if (t.col == Col.KEY) {
                            if (v == null) throw new SqlException("Row " + n + ": key cannot be NULL.");
                            key = text(v);
                        } else if (t.col == Col.VALUE) {
                            if (v == null) throw new SqlException("Row " + n + ": value cannot be NULL.");
                            raw = text(v);
                        } else setPath(obj, t.path, toJson(v), n);
                    }
                    key = validKey(key, n);
                    String value = raw != null ? raw : GSON.toJson(obj);
                    validValue(value, key);
                    if (!mine.add(key)) throw new SqlException("Key '" + key + "' appears twice in this INSERT.");
                    if (existing.contains(key)) {
                        if (doNothing) continue;
                        throw new SqlException(409, "duplicate_key", "Key '" + key + "' already exists in " + table + ". Nothing was written. Use ON CONFLICT DO NOTHING to skip existing keys, or UPDATE.");
                    }
                    out.add(new Write(key, value, null, true, doNothing));
                }
            } else {
                List<RestApi.Record> sorted = new ArrayList<>(records);
                sorted.sort(Comparator.comparing(RestApi.Record::key));
                for (RestApi.Record r : sorted) {
                    Row row = new Row(r);
                    if (!Boolean.TRUE.equals(bool(where.eval(new Ctx(row, null))))) continue;
                    if (kind == Kind.DELETE) { out.add(new Write(r.key(), null, r.etag(), false, false)); continue; }
                    String value;
                    if (sets.get(0).target.col == Col.VALUE) {
                        Object v = sets.get(0).expr.eval(new Ctx(row, null));
                        if (v == null) throw new SqlException("value cannot be set to NULL (record " + r.key() + "). Use DELETE.");
                        value = text(v);
                    } else {
                        JsonElement cur = row.json();
                        if (cur == null || !cur.isJsonObject()) throw new SqlException("Record '" + r.key() + "' is not a JSON object, so its fields cannot be set. Nothing was written. Use SET value = '...' or narrow the WHERE.");
                        List<JsonElement> computed = new ArrayList<>();
                        for (Assignment a : sets) computed.add(toJson(a.expr.eval(new Ctx(row, null))));
                        JsonObject copy = cur.getAsJsonObject().deepCopy();
                        for (int k = 0; k < sets.size(); k++) setPath(copy, sets.get(k).target.path, computed.get(k), 0);
                        value = GSON.toJson(copy);
                    }
                    validValue(value, r.key());
                    if (!value.equals(r.value())) out.add(new Write(r.key(), value, r.etag(), false, false));
                    else out.add(new Write(r.key(), null, null, false, true)); // unchanged: counted, not written
                }
            }
            if (out.size() > MAX_WRITES) throw new SqlException("This statement would change " + out.size() + " records; the limit is " + MAX_WRITES + " per statement. Nothing was written.");
            return out;
        }
    }

    /** A Write with value == null and skipIfExists == true is an UPDATE that changes nothing. */
    public static boolean unchanged(Write w) { return w.value() == null && w.ifMatch() == null && w.skipIfExists(); }

    static String validKey(String key, int row) {
        try { return BookCodec.name(key); }
        catch (IllegalArgumentException e) { throw new SqlException("Row " + row + ": invalid key '" + abbreviate(String.valueOf(key)) + "'. Keys use 1-24 letters, numbers, _ or -."); }
    }
    static void validValue(String value, String key) {
        try { BookCodec.encode(value); }
        catch (IllegalArgumentException e) { throw new SqlException(413, "value_too_large", "Value for '" + key + "' does not fit into 100 book pages. Nothing was written."); }
    }
    static JsonElement toJson(Object v) {
        if (v == null) return JsonNull.INSTANCE;
        if (v instanceof Boolean b) return new JsonPrimitive(b);
        if (v instanceof BigDecimal d) return new JsonPrimitive(jsonNumber(d));
        return new JsonPrimitive(String.valueOf(v));
    }
    static void setPath(JsonObject root, List<String> path, JsonElement v, int row) {
        JsonObject cur = root;
        for (int k = 0; k < path.size() - 1; k++) {
            JsonElement next = cur.get(path.get(k));
            if (next == null || next.isJsonNull()) { JsonObject o = new JsonObject(); cur.add(path.get(k), o); cur = o; }
            else if (next.isJsonObject()) cur = next.getAsJsonObject();
            else throw new SqlException("Field '" + String.join(".", path.subList(0, k + 1)) + "' is not an object" + (row > 0 ? " (row " + row + ")" : "") + ".");
        }
        cur.add(path.get(path.size() - 1), v);
    }

    private static Object normalize(Object o) { return o instanceof BigDecimal d ? d.stripTrailingZeros() : o; }
    private static List<Object> normalizeAll(List<Object> l) { List<Object> o = new ArrayList<>(l.size()); for (Object x : l) o.add(normalize(x)); return o; }

    // ------------------------------------------------------------------ parser

    static final Set<String> RESERVED = Set.of("SELECT", "FROM", "WHERE", "GROUP", "BY", "ORDER", "LIMIT", "OFFSET", "AND", "OR", "NOT",
            "LIKE", "ILIKE", "IN", "IS", "NULL", "TRUE", "FALSE", "AS", "ASC", "DESC", "DISTINCT", "BETWEEN", "HAVING", "SHOW", "TABLES");
    static final Set<String> AGGS = Set.of("COUNT", "SUM", "AVG", "MIN", "MAX");
    static final Map<String, int[]> FUNCS = Map.of("LOWER", new int[] {1, 1}, "UPPER", new int[] {1, 1}, "LENGTH", new int[] {1, 1},
            "TRIM", new int[] {1, 1}, "ABS", new int[] {1, 1}, "ROUND", new int[] {1, 2}, "SUBSTR", new int[] {2, 3}, "COALESCE", new int[] {1, 16});

    static final class Parser {
        private final List<Tok> t; private int i;
        Parser(List<Tok> t) { this.t = t; }
        Tok peek() { return t.get(i); }
        Tok next() { return t.get(i++); }
        boolean accept(String kw) { if (peek().is(kw)) { i++; return true; } return false; }
        boolean acceptSym(String s) { if (peek().sym(s)) { i++; return true; } return false; }
        void expect(String kw) { if (!accept(kw)) throw error("Expected " + kw); }
        void expectSym(String s) { if (!acceptSym(s)) throw error("Expected '" + s + "'"); }
        SqlException error(String what) {
            Tok k = peek();
            return new SqlException(what + (k.type == T.EOF ? " at end of statement." : " near '" + abbreviate(k.text) + "' (position " + (k.pos + 1) + ")."));
        }

        Statement statement() {
            Statement s;
            if (accept("SHOW")) { expect("TABLES"); s = new Statement(true, null); }
            else if (peek().is("SELECT")) s = new Statement(false, select());
            else if (accept("INSERT")) s = new Statement(false, null, insert());
            else if (accept("UPDATE")) s = new Statement(false, null, update());
            else if (accept("DELETE")) s = new Statement(false, null, delete());
            else {
                Tok k = peek();
                if (k.type == T.IDENT && Set.of("CREATE", "DROP", "ALTER", "REPLACE", "TRUNCATE").contains(k.text.toUpperCase(Locale.ROOT)))
                    throw new SqlException(k.text.toUpperCase(Locale.ROOT) + " is not supported. Tables are created and dropped with the REST API or /mcdb.");
                throw error("Expected SELECT, INSERT, UPDATE, DELETE or SHOW TABLES");
            }
            acceptSym(";");
            if (peek().type != T.EOF) throw error("Only one statement is allowed; unexpected input");
            return s;
        }

        Select select() {
            expect("SELECT");
            Select s = new Select();
            s.distinct = accept("DISTINCT");
            if (acceptSym("*")) s.star = true;
            else do s.items.add(item()); while (acceptSym(","));
            if (accept("FROM")) {
                Tok k = next();
                if (k.type != T.IDENT && k.type != T.QIDENT || k.type == T.IDENT && RESERVED.contains(k.text.toUpperCase(Locale.ROOT))) { i--; throw error("Expected a table name"); }
                try { s.table = BookCodec.name(k.text); } catch (IllegalArgumentException e) { throw new SqlException("Invalid table name '" + abbreviate(k.text) + "'. Names use 1-24 letters, numbers, _ or -."); }
            } else if (s.star) throw error("SELECT * needs FROM");
            if (accept("WHERE")) { s.where = expr(); if (s.where.containsAggregate()) throw new SqlException("Aggregates are not allowed in WHERE. Use HAVING."); }
            if (accept("GROUP")) { expect("BY"); do s.groupBy.add(expr()); while (acceptSym(",")); }
            if (accept("HAVING")) s.having = expr();
            if (accept("ORDER")) {
                expect("BY");
                do {
                    int at = i;
                    Expr e = expr();
                    Integer pos = null; String alias = null;
                    if (e instanceof Lit l && l.v instanceof BigDecimal d) pos = d.intValue();
                    Tok first = t.get(at);
                    if (i == at + 1 && (first.type == T.IDENT || first.type == T.QIDENT)) alias = first.text;
                    boolean desc = false;
                    if (accept("DESC")) desc = true; else accept("ASC");
                    s.orderBy.add(new Order(e, pos, alias, desc));
                } while (acceptSym(","));
            }
            if (accept("LIMIT")) s.limit = count("LIMIT");
            if (accept("OFFSET")) s.offset = count("OFFSET");
            if (s.table == null && (s.where != null || !s.groupBy.isEmpty() || s.having != null)) throw new SqlException("WHERE, GROUP BY and HAVING need FROM.");
            for (Item it : s.items) if (it.expr.containsAggregate() && s.table == null) throw new SqlException("Aggregates need FROM.");
            s.needsValues = s.star || (s.where != null && s.where.usesValue()) || (s.having != null && s.having.usesValue())
                    || s.items.stream().anyMatch(x -> x.expr.usesValue()) || s.groupBy.stream().anyMatch(Expr::usesValue)
                    || s.orderBy.stream().anyMatch(o -> o.expr.usesValue());
            return s;
        }

        String tableName() {
            Tok k = next();
            if (k.type != T.IDENT && k.type != T.QIDENT || k.type == T.IDENT && RESERVED.contains(k.text.toUpperCase(Locale.ROOT))) { i--; throw error("Expected a table name"); }
            try { return BookCodec.name(k.text); } catch (IllegalArgumentException e) { throw new SqlException("Invalid table name '" + abbreviate(k.text) + "'. Names use 1-24 letters, numbers, _ or -."); }
        }

        /** Write target: key, value, version, or a JSON field path. */
        Target target() {
            Tok k = next();
            if (k.type != T.IDENT && k.type != T.QIDENT || k.type == T.IDENT && RESERVED.contains(k.text.toUpperCase(Locale.ROOT))) { i--; throw error("Expected a column name"); }
            List<String> path = new ArrayList<>(List.of(k.text)); boolean firstQuoted = k.type == T.QIDENT;
            while (acceptSym(".")) {
                Tok p = next();
                if (p.type != T.IDENT && p.type != T.QIDENT) { i--; throw error("Expected a field name after '.'"); }
                path.add(p.text);
            }
            if (path.size() == 1 && !firstQuoted) {
                switch (path.get(0).toLowerCase(Locale.ROOT)) {
                    case "key": return new Target(Col.KEY, null);
                    case "value": return new Target(Col.VALUE, null);
                    case "version": return new Target(Col.VERSION, null);
                    default: break;
                }
            }
            if (path.size() > 1 && !firstQuoted && path.get(0).equalsIgnoreCase("value")) path = path.subList(1, path.size());
            return new Target(null, List.copyOf(path));
        }

        Mutation insert() {
            expect("INTO");
            Mutation m = new Mutation(Kind.INSERT, tableName());
            if (acceptSym("(")) { do m.columns.add(target()); while (acceptSym(",")); expectSym(")"); }
            else { m.columns.add(new Target(Col.KEY, null)); m.columns.add(new Target(Col.VALUE, null)); }
            long keys = m.columns.stream().filter(c -> c.col == Col.KEY).count();
            boolean raw = m.columns.stream().anyMatch(c -> c.col == Col.VALUE), fields = m.columns.stream().anyMatch(c -> c.col == null);
            if (keys != 1) throw new SqlException("INSERT needs exactly one key column.");
            if (m.columns.stream().anyMatch(c -> c.col == Col.VERSION)) throw new SqlException("version is managed by MinecraftDB and cannot be inserted.");
            if (raw && fields) throw new SqlException("Insert either value or JSON fields, not both.");
            if (!raw && !fields) throw new SqlException("INSERT needs a value column or at least one JSON field.");
            Set<String> seen = new HashSet<>();
            for (Target c : m.columns) if (!seen.add(c.col != null ? c.col.name() : "f:" + String.join("\u0000", c.path))) throw new SqlException("Column listed twice in INSERT.");
            expect("VALUES");
            do {
                expectSym("(");
                List<Expr> row = new ArrayList<>();
                do row.add(expr()); while (acceptSym(","));
                expectSym(")");
                if (row.size() != m.columns.size()) throw new SqlException("VALUES row " + (m.values.size() + 1) + " has " + row.size() + " values for " + m.columns.size() + " columns.");
                for (Expr e : row) if (e.usesValue() || e.containsAggregate() || e instanceof Column) throw new SqlException("VALUES may only contain constants and functions of constants.");
                m.values.add(row);
            } while (acceptSym(","));
            if (accept("ON")) {
                expect("CONFLICT");
                if (acceptSym("(")) { expect("KEY"); expectSym(")"); }
                expect("DO"); expect("NOTHING");
                m.doNothing = true;
            }
            return m;
        }

        Mutation update() {
            Mutation m = new Mutation(Kind.UPDATE, tableName());
            expect("SET");
            do {
                Target t = target();
                expectSym("=");
                Expr e = expr();
                if (e.containsAggregate()) throw new SqlException("Aggregates are not allowed in SET.");
                if (t.col == Col.KEY) throw new SqlException("Keys cannot be changed. Insert a new record and delete the old one.");
                if (t.col == Col.VERSION) throw new SqlException("version is managed by MinecraftDB and cannot be set.");
                m.sets.add(new Assignment(t, e));
            } while (acceptSym(","));
            boolean raw = m.sets.stream().anyMatch(a -> a.target.col == Col.VALUE);
            if (raw && m.sets.size() > 1) throw new SqlException("SET value replaces the whole record; do not combine it with JSON fields.");
            m.where = requiredWhere("UPDATE");
            return m;
        }

        Mutation delete() {
            expect("FROM");
            Mutation m = new Mutation(Kind.DELETE, tableName());
            m.where = requiredWhere("DELETE");
            return m;
        }

        Expr requiredWhere(String what) {
            if (!accept("WHERE")) throw new SqlException(what + " needs a WHERE clause. Write WHERE true to affect every record on purpose.");
            Expr e = expr();
            if (e.containsAggregate()) throw new SqlException("Aggregates are not allowed in WHERE.");
            return e;
        }

        long count(String what) {
            Tok k = next();
            if (k.type != T.NUMBER || !k.text.matches("\\d{1,9}")) { i--; throw error(what + " needs a whole number"); }
            return Long.parseLong(k.text);
        }

        Item item() {
            int start = i;
            Expr e = expr();
            String name;
            if (accept("AS")) {
                Tok k = next();
                if (k.type != T.IDENT && k.type != T.QIDENT && k.type != T.STRING) { i--; throw error("Expected a column alias"); }
                name = k.text;
            } else if ((peek().type == T.IDENT && !RESERVED.contains(peek().text.toUpperCase(Locale.ROOT))) || peek().type == T.QIDENT) name = next().text;
            else name = label(start, i);
            return new Item(e, name);
        }

        /** Column label from the source tokens, e.g. count(*) or address.city. */
        String label(int from, int to) {
            if (to - from == 1 || allPath(from, to)) {
                StringBuilder b = new StringBuilder();
                for (int k = from; k < to; k++) b.append(t.get(k).text);
                return b.toString();
            }
            StringBuilder b = new StringBuilder();
            for (int k = from; k < to; k++) {
                Tok x = t.get(k);
                String s = x.type == T.STRING ? "'" + x.text.replace("'", "''") + "'" : x.type == T.IDENT && (AGGS.contains(x.text.toUpperCase(Locale.ROOT)) || FUNCS.containsKey(x.text.toUpperCase(Locale.ROOT))) ? x.text.toLowerCase(Locale.ROOT) : x.text;
                if (b.length() > 0 && !x.sym(")") && !x.sym(",") && !x.sym(".") && !t.get(k - 1).sym("(") && !t.get(k - 1).sym(".") && !(x.sym("(") && t.get(k - 1).type == T.IDENT)) b.append(' ');
                b.append(s);
            }
            return b.toString();
        }
        private boolean allPath(int from, int to) {
            for (int k = from; k < to; k++) { Tok x = t.get(k); if (!(x.type == T.IDENT || x.type == T.QIDENT || x.sym("."))) return false; }
            return true;
        }

        Expr expr() { return or(); }
        Expr or() { Expr e = and(); while (accept("OR")) e = new Binary("OR", e, and()); return e; }
        Expr and() { Expr e = not(); while (accept("AND")) e = new Binary("AND", e, not()); return e; }
        Expr not() { if (accept("NOT")) return new Unary("NOT", not()); return cmp(); }
        Expr cmp() {
            Expr e = add();
            Tok k = peek();
            if (k.type == T.SYMBOL && Set.of("=", "<>", "!=", "<", "<=", ">", ">=").contains(k.text)) {
                i++; String op = k.text.equals("!=") ? "<>" : k.text;
                return new Binary(op, e, add());
            }
            if (accept("IS")) { boolean not = accept("NOT"); expect("NULL"); return new IsNull(e, not); }
            boolean not = accept("NOT");
            if (accept("LIKE")) return new Like(e, add(), false, not);
            if (accept("ILIKE")) return new Like(e, add(), true, not);
            if (accept("IN")) {
                expectSym("(");
                List<Expr> list = new ArrayList<>();
                do list.add(expr()); while (acceptSym(","));
                expectSym(")");
                return new In(e, list, not);
            }
            if (accept("BETWEEN")) { Expr lo = add(); expect("AND"); Expr hi = add(); return new Between(e, lo, hi, not); }
            if (not) throw error("Expected LIKE, ILIKE, IN or BETWEEN after NOT");
            return e;
        }
        Expr add() {
            Expr e = mul();
            while (true) {
                if (acceptSym("+")) e = new Binary("+", e, mul());
                else if (acceptSym("-")) e = new Binary("-", e, mul());
                else if (acceptSym("||")) e = new Binary("||", e, mul());
                else return e;
            }
        }
        Expr mul() {
            Expr e = unary();
            while (true) {
                if (acceptSym("*")) e = new Binary("*", e, unary());
                else if (acceptSym("/")) e = new Binary("/", e, unary());
                else if (acceptSym("%")) e = new Binary("%", e, unary());
                else return e;
            }
        }
        Expr unary() {
            if (acceptSym("-")) return new Unary("-", unary());
            if (acceptSym("+")) return unary();
            return primary();
        }
        Expr primary() {
            Tok k = next();
            switch (k.type) {
                case NUMBER: return new Lit(new BigDecimal(k.text));
                case STRING: return new Lit(k.text);
                case SYMBOL:
                    if (k.text.equals("(")) { Expr e = expr(); expectSym(")"); return e; }
                    i--; throw error("Unexpected '" + k.text + "'");
                case EOF: i--; throw error("Expected an expression");
                default: break;
            }
            if (k.type == T.IDENT) {
                String u = k.text.toUpperCase(Locale.ROOT);
                if (u.equals("NULL")) return new Lit(null);
                if (u.equals("TRUE")) return new Lit(true);
                if (u.equals("FALSE")) return new Lit(false);
                if (peek().sym("(")) {
                    i++;
                    if (AGGS.contains(u)) {
                        if (u.equals("COUNT") && acceptSym("*")) { expectSym(")"); return new Agg(u, null, false); }
                        boolean distinct = accept("DISTINCT");
                        Expr arg = expr();
                        if (arg.containsAggregate()) throw new SqlException("Aggregates cannot be nested.");
                        expectSym(")");
                        return new Agg(u, arg, distinct);
                    }
                    int[] arity = FUNCS.get(u);
                    if (arity == null) { i -= 2; throw error("Unknown function " + k.text); }
                    List<Expr> args = new ArrayList<>();
                    if (!peek().sym(")")) do args.add(expr()); while (acceptSym(","));
                    expectSym(")");
                    if (args.size() < arity[0] || args.size() > arity[1]) throw new SqlException(u + "() takes " + (arity[0] == arity[1] ? arity[0] : arity[0] + "-" + arity[1]) + " argument(s).");
                    return new Func(u, args);
                }
                if (RESERVED.contains(u)) { i--; throw error("Unexpected keyword " + u); }
            }
            // column or JSON path
            List<String> path = new ArrayList<>(); List<Boolean> quoted = new ArrayList<>();
            path.add(k.text); quoted.add(k.type == T.QIDENT);
            while (acceptSym(".")) {
                Tok p = next();
                if (p.type != T.IDENT && p.type != T.QIDENT) { i--; throw error("Expected a field name after '.'"); }
                path.add(p.text); quoted.add(p.type == T.QIDENT);
            }
            if (path.size() == 1 && !quoted.get(0)) {
                switch (path.get(0).toLowerCase(Locale.ROOT)) {
                    case "key": return new Column(Col.KEY);
                    case "value": return new Column(Col.VALUE);
                    case "version": return new Column(Col.VERSION);
                    default: break;
                }
            }
            if (path.size() > 1 && !quoted.get(0) && path.get(0).equalsIgnoreCase("value")) path = path.subList(1, path.size());
            return new Field(List.copyOf(path));
        }
    }
}
