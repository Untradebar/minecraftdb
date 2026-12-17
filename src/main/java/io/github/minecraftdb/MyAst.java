package io.github.minecraftdb;

import java.math.BigDecimal;
import java.util.*;

/** MySQL dialect: lexer, AST and parser for the subset WordPress and common clients send. */
final class MyAst {
    private MyAst() {}

    static final class MyError extends RuntimeException {
        final int code; final String state;
        MyError(int code, String state, String message) { super(message); this.code = code; this.state = state; }
        static MyError syntax(String msg) { return new MyError(1064, "42000", "You have an error in your SQL syntax; " + msg); }
    }

    // ------------------------------------------------------------------ lexer

    enum T { WORD, QUOTED, STRING, NUMBER, SYM, PARAM, VAR, SYSVAR, EOF }
    record Tok(T t, String s, int pos) {
        boolean kw(String k) { return t == T.WORD && s.equalsIgnoreCase(k); }
        boolean sym(String k) { return t == T.SYM && s.equals(k); }
    }

    static List<Tok> lex(String q) {
        List<Tok> out = new ArrayList<>();
        int i = 0, n = q.length();
        while (true) {
            while (i < n) {
                char c = q.charAt(i);
                if (Character.isWhitespace(c)) i++;
                else if (c == '#' || (c == '-' && q.startsWith("-- ", i)) || (c == '-' && q.startsWith("--", i) && (i + 2 == n || Character.isWhitespace(q.charAt(i + 2))))) { while (i < n && q.charAt(i) != '\n') i++; }
                else if (q.startsWith("/*", i)) {
                    int e = q.indexOf("*/", i + 2); if (e < 0) throw MyError.syntax("unterminated comment");
                    String body = q.substring(i + 2, e);
                    if (body.startsWith("!")) { // MySQL executable comment: /*!40101 SET ... */ -> keep content
                        int k = 1; while (k < body.length() && Character.isDigit(body.charAt(k))) k++;
                        List<Tok> nested = lex(body.substring(k));
                        out.addAll(nested.subList(0, nested.size() - 1));
                    }
                    i = e + 2;
                } else break;
            }
            if (i >= n) { out.add(new Tok(T.EOF, "", i)); return out; }
            int st = i; char c = q.charAt(i);
            if (c == '\'' || c == '"') {
                StringBuilder b = new StringBuilder(); i++;
                while (true) {
                    if (i >= n) throw MyError.syntax("unterminated string near position " + st);
                    char d = q.charAt(i++);
                    if (d == '\\' && i < n) {
                        char e = q.charAt(i++);
                        switch (e) {
                            case '0' -> b.append('\0'); case 'n' -> b.append('\n'); case 'r' -> b.append('\r'); case 't' -> b.append('\t');
                            case 'b' -> b.append('\b'); case 'Z' -> b.append('\u001a');
                            case '%', '_' -> b.append('\\').append(e); // kept for LIKE
                            default -> b.append(e);
                        }
                    } else if (d == c) { if (i < n && q.charAt(i) == c) { b.append(c); i++; } else break; }
                    else b.append(d);
                }
                out.add(new Tok(T.STRING, b.toString(), st));
            } else if (c == '`') {
                StringBuilder b = new StringBuilder(); i++;
                while (true) {
                    if (i >= n) throw MyError.syntax("unterminated identifier");
                    char d = q.charAt(i++);
                    if (d == '`') { if (i < n && q.charAt(i) == '`') { b.append('`'); i++; } else break; }
                    else b.append(d);
                }
                out.add(new Tok(T.QUOTED, b.toString(), st));
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(q.charAt(i + 1)) && (out.isEmpty() || !(last(out).t == T.WORD || last(out).t == T.QUOTED)))) {
                if (c == '0' && i + 1 < n && (q.charAt(i + 1) == 'x' || q.charAt(i + 1) == 'X')) {
                    i += 2; int s = i; while (i < n && Character.digit(q.charAt(i), 16) >= 0) i++;
                    out.add(new Tok(T.NUMBER, String.valueOf(Long.parseLong(q.substring(s, i), 16)), st)); continue;
                }
                while (i < n && Character.isDigit(q.charAt(i))) i++;
                if (i < n && q.charAt(i) == '.') { i++; while (i < n && Character.isDigit(q.charAt(i))) i++; }
                if (i < n && (q.charAt(i) == 'e' || q.charAt(i) == 'E')) {
                    int j = i + 1; if (j < n && (q.charAt(j) == '+' || q.charAt(j) == '-')) j++;
                    if (j < n && Character.isDigit(q.charAt(j))) { i = j; while (i < n && Character.isDigit(q.charAt(i))) i++; }
                }
                if (i < n && (Character.isLetter(q.charAt(i)) || q.charAt(i) == '_')) { // identifier starting with digits, e.g. 1abc
                    while (i < n && (Character.isLetterOrDigit(q.charAt(i)) || q.charAt(i) == '_' || q.charAt(i) == '$')) i++;
                    out.add(new Tok(T.WORD, q.substring(st, i), st));
                } else out.add(new Tok(T.NUMBER, q.substring(st, i), st));
            } else if (Character.isLetter(c) || c == '_' || c == '$' || c > 127) {
                while (i < n && (Character.isLetterOrDigit(q.charAt(i)) || q.charAt(i) == '_' || q.charAt(i) == '$' || q.charAt(i) > 127)) i++;
                String w = q.substring(st, i);
                if ((w.equalsIgnoreCase("x") || w.equalsIgnoreCase("_utf8mb4") || w.equalsIgnoreCase("_utf8") || w.equalsIgnoreCase("_binary") || w.equalsIgnoreCase("n")) && i < n && q.charAt(i) == '\'') {
                    if (w.equalsIgnoreCase("x")) {
                        int e = q.indexOf('\'', i + 1); String hex = q.substring(i + 1, e); i = e + 1;
                        byte[] bytes = new byte[hex.length() / 2];
                        for (int k = 0; k < bytes.length; k++) bytes[k] = (byte) Integer.parseInt(hex.substring(2 * k, 2 * k + 2), 16);
                        out.add(new Tok(T.STRING, new String(bytes, java.nio.charset.StandardCharsets.UTF_8), st));
                    }
                    continue; // introducer: the string follows as its own token
                }
                out.add(new Tok(T.WORD, w, st));
            } else if (c == '@') {
                if (i + 1 < n && q.charAt(i + 1) == '@') {
                    i += 2; int s = i;
                    while (i < n && (Character.isLetterOrDigit(q.charAt(i)) || q.charAt(i) == '_' || q.charAt(i) == '.')) i++;
                    out.add(new Tok(T.SYSVAR, q.substring(s, i), st));
                } else {
                    i++; int s = i;
                    if (i < n && (q.charAt(i) == '`' || q.charAt(i) == '\'')) { char qc = q.charAt(i); int e = q.indexOf(qc, i + 1); out.add(new Tok(T.VAR, q.substring(i + 1, e), st)); i = e + 1; continue; }
                    while (i < n && (Character.isLetterOrDigit(q.charAt(i)) || q.charAt(i) == '_' || q.charAt(i) == '.' || q.charAt(i) == '$')) i++;
                    out.add(new Tok(T.VAR, q.substring(s, i), st));
                }
            } else if (c == '?') { i++; out.add(new Tok(T.PARAM, "?", st)); }
            else {
                String three = i + 3 <= n ? q.substring(i, i + 3) : "";
                String two = i + 2 <= n ? q.substring(i, i + 2) : "";
                if (three.equals("<=>")) { i += 3; out.add(new Tok(T.SYM, three, st)); }
                else if (Set.of("<=", ">=", "<>", "!=", "||", "&&", ":=", "<<", ">>").contains(two)) { i += 2; out.add(new Tok(T.SYM, two, st)); }
                else if ("=<>(),.*+-/%;!~^&|{}".indexOf(c) >= 0) { i++; out.add(new Tok(T.SYM, String.valueOf(c), st)); }
                else throw MyError.syntax("unexpected character '" + c + "' near position " + st);
            }
        }
    }
    private static Tok last(List<Tok> l) { return l.get(l.size() - 1); }

    // ------------------------------------------------------------------ AST

    interface Expr {}
    record Lit(Object v) implements Expr {}
    record Col(String table, String name) implements Expr {}           // table may be null
    record Star(String table) implements Expr {}                       // * or t.*
    record Var(String name, boolean system) implements Expr {}
    record Unary(String op, Expr e) implements Expr {}
    record Bin(String op, Expr l, Expr r) implements Expr {}
    record Like(Expr e, Expr pat, Expr escape, boolean not, boolean regexp) implements Expr {}
    record In(Expr e, List<Expr> list, Select sub, boolean not) implements Expr {}
    record Between(Expr e, Expr lo, Expr hi, boolean not) implements Expr {}
    record IsNull(Expr e, boolean not) implements Expr {}
    record IsBool(Expr e, boolean value, boolean not) implements Expr {}
    record Exists(Select sub, boolean not) implements Expr {}
    record SubQ(Select sub) implements Expr {}
    record Case(Expr subject, List<Expr[]> whens, Expr otherwise) implements Expr {}
    record Func(String name, List<Expr> args, boolean distinct, boolean star, List<Order> order, String separator) implements Expr {}
    record Cast(Expr e, String type) implements Expr {}
    record Interval(Expr amount, String unit) implements Expr {}
    record Default(String column) implements Expr {}
    record ValuesRef(String column) implements Expr {}

    record Item(Expr e, String alias, String label) {}
    record Order(Expr e, boolean desc) {}
    record TableRef(String db, String name, String alias, Select derived) {
        String label() { return alias != null ? alias : name; }
    }
    record Join(String type, TableRef ref, Expr on, List<String> using) {}
    static final class Select {
        boolean distinct, calcFound;
        List<Item> items = new ArrayList<>();
        List<Join> from = new ArrayList<>();   // first entry has type "FROM"
        Expr where, having;
        List<Expr> groupBy = new ArrayList<>();
        List<Order> orderBy = new ArrayList<>();
        Expr limit, offset;
        List<Select> unions = new ArrayList<>(); List<Boolean> unionAll = new ArrayList<>();
        boolean forUpdate;
    }

    interface Stmt {}
    record SelectStmt(Select s) implements Stmt {}
    record InsertStmt(String table, List<String> columns, List<List<Expr>> rows, Select select, boolean ignore, boolean replace,
                      List<Expr[]> onDup) implements Stmt {}
    record UpdateStmt(List<Join> tables, List<Expr[]> sets, Expr where, List<Order> order, Expr limit, boolean ignore) implements Stmt {}
    record DeleteStmt(List<String> targets, List<Join> from, Expr where, List<Order> order, Expr limit) implements Stmt {}
    record ColumnDef(String name, String type, boolean unsigned, boolean notNull, boolean hasDefault, Object def, boolean defaultNow,
                     boolean autoInc, boolean primary, boolean unique, String comment, boolean onUpdateNow) {}
    record IndexDef(String kind, String name, List<String> columns, List<Integer> lengths) {} // kind PRIMARY UNIQUE KEY FULLTEXT
    record CreateStmt(String table, boolean ifNotExists, List<ColumnDef> columns, List<IndexDef> indexes, String like) implements Stmt {}
    record DropStmt(List<String> tables, boolean ifExists) implements Stmt {}
    record TruncateStmt(String table) implements Stmt {}
    record AlterStmt(String table, List<Object[]> actions) implements Stmt {} // {kind, ...}
    record ShowStmt(String what, String arg, String like, Expr where, boolean full) implements Stmt {}
    record SetStmt(List<Object[]> assignments) implements Stmt {}  // {name(String), system(Boolean), Expr}
    record NoopStmt(String what) implements Stmt {}
    record UseStmt(String db) implements Stmt {}

    // ------------------------------------------------------------------ parser

    static Stmt parse(String sql) { return new Parser(lex(sql)).statement(); }

    static final Set<String> RESERVED = new HashSet<>(Arrays.asList(("SELECT FROM WHERE GROUP BY ORDER HAVING LIMIT OFFSET AND OR NOT XOR LIKE REGEXP RLIKE IN IS NULL "
            + "AS ASC DESC DISTINCT BETWEEN UNION ALL JOIN INNER LEFT RIGHT OUTER CROSS STRAIGHT_JOIN ON USING INTO VALUES VALUE SET UPDATE DELETE INSERT "
            + "CASE WHEN THEN ELSE END EXISTS INTERVAL DIV MOD FOR LOCK SEPARATOR ESCAPE NATURAL SQL_CALC_FOUND_ROWS DUPLICATE KEY FORCE IGNORE USE INDEX "
            + "TRUE FALSE DEFAULT BINARY COLLATE WITH PARTITION").split(" ")));

    static final class Parser {
        final List<Tok> t; int i;
        Parser(List<Tok> t) { this.t = t; }
        Tok peek() { return t.get(i); }
        Tok peek(int k) { return t.get(Math.min(i + k, t.size() - 1)); }
        Tok next() { return t.get(i++); }
        boolean kw(String k) { if (peek().kw(k)) { i++; return true; } return false; }
        boolean sym(String s) { if (peek().sym(s)) { i++; return true; } return false; }
        void expectKw(String k) { if (!kw(k)) throw err("expected " + k); }
        void expectSym(String s) { if (!sym(s)) throw err("expected '" + s + "'"); }
        MyError err(String what) {
            Tok k = peek();
            return MyError.syntax(what + (k.t == T.EOF ? " at end of statement" : " near '" + k.s + "' at position " + k.pos));
        }
        boolean atEnd() { return peek().t == T.EOF || peek().sym(";"); }

        String ident() {
            Tok k = next();
            if (k.t == T.QUOTED) return k.s;
            if (k.t == T.WORD) return k.s;
            if (k.t == T.STRING) return k.s; // 'alias' is accepted by MySQL in some places
            i--; throw err("expected identifier");
        }
        /** [db.]name */
        String[] qualified() {
            String a = ident();
            if (peek().sym(".") && (peek(1).t == T.WORD || peek(1).t == T.QUOTED)) { i++; return new String[] {a, ident()}; }
            return new String[] {null, a};
        }

        Stmt statement() {
            Stmt s = statement0();
            sym(";");
            if (peek().t != T.EOF) throw err("unexpected input after statement (one statement per query)");
            return s;
        }

        Stmt statement0() {
            Tok k = peek();
            if (k.sym("(") || k.kw("SELECT") || k.kw("WITH")) return new SelectStmt(selectWithUnion());
            String w = k.t == T.WORD ? k.s.toUpperCase(Locale.ROOT) : "";
            switch (w) {
                case "INSERT": case "REPLACE": return insert();
                case "UPDATE": return update();
                case "DELETE": return delete();
                case "CREATE": return create();
                case "DROP": return drop();
                case "TRUNCATE": next(); kw("TABLE"); return new TruncateStmt(qualified()[1]);
                case "ALTER": return alter();
                case "SHOW": return show();
                case "DESCRIBE": case "DESC": case "EXPLAIN": {
                    next();
                    if (peek().kw("SELECT") || peek().kw("UPDATE") || peek().kw("DELETE") || peek().kw("INSERT")) throw new MyError(1235, "42000", "EXPLAIN of statements is not supported by MinecraftDB");
                    String tb = qualified()[1];
                    String like = null; if (peek().t == T.STRING || peek().t == T.WORD || peek().t == T.QUOTED) like = ident();
                    return new ShowStmt("COLUMNS", tb, like, null, false);
                }
                case "SET": return set();
                case "USE": next(); return new UseStmt(ident());
                case "START": next(); expectKw("TRANSACTION"); return new NoopStmt("BEGIN");
                case "BEGIN": case "COMMIT": case "ROLLBACK": next(); kw("WORK"); return new NoopStmt(w);
                case "SAVEPOINT": case "RELEASE": case "UNLOCK": case "LOCK":
                case "ANALYZE": case "OPTIMIZE": case "FLUSH": case "CHECK": case "REPAIR": case "DO": case "XA": case "KILL": case "RESET": case "HANDLER":
                    while (!atEnd()) next();
                    return new NoopStmt(w);
                default: throw err("unsupported statement");
            }
        }

        // ---------- SELECT
        Select selectWithUnion() {
            Select first = selectPrimary();
            while (kw("UNION")) {
                boolean all = kw("ALL"); if (!all) kw("DISTINCT");
                boolean wrapped = peek().sym("(");
                Select branch = selectPrimary();
                if (!wrapped && !peek().kw("UNION")) {
                    first.orderBy = branch.orderBy; branch.orderBy = new ArrayList<>();
                    first.limit = branch.limit; first.offset = branch.offset;
                    branch.limit = branch.offset = null;
                }
                first.unions.add(branch); first.unionAll.add(all);
            }
            if (!first.unions.isEmpty()) { // trailing ORDER/LIMIT apply to the union
                if (kw("ORDER")) { expectKw("BY"); first.orderBy = orderList(); }
                limit(first);
            }
            return first;
        }
        Select selectPrimary() {
            if (sym("(")) { Select s = selectWithUnion(); expectSym(")"); return s; }
            if (kw("WITH")) throw new MyError(1235, "42000", "WITH (common table expressions) is not supported by MinecraftDB");
            expectKw("SELECT");
            Select s = new Select();
            while (true) {
                if (kw("DISTINCT") || kw("DISTINCTROW")) s.distinct = true;
                else if (kw("ALL")) {}
                else if (kw("SQL_CALC_FOUND_ROWS")) s.calcFound = true;
                else if (kw("SQL_NO_CACHE") || kw("SQL_CACHE") || kw("HIGH_PRIORITY") || kw("STRAIGHT_JOIN") || kw("SQL_SMALL_RESULT") || kw("SQL_BIG_RESULT") || kw("SQL_BUFFER_RESULT")) {}
                else break;
            }
            do s.items.add(item()); while (sym(","));
            if (kw("INTO")) throw new MyError(1235, "42000", "SELECT ... INTO is not supported by MinecraftDB");
            if (kw("FROM")) {
                if (peek().kw("DUAL")) next(); else s.from = fromList();
            }
            if (kw("WHERE")) s.where = expr();
            if (kw("GROUP")) { expectKw("BY"); do { s.groupBy.add(expr()); if (!kw("ASC")) kw("DESC"); } while (sym(",")); kw("WITH"); }
            if (kw("HAVING")) s.having = expr();
            if (kw("ORDER")) { expectKw("BY"); s.orderBy = orderList(); }
            limit(s);
            if (kw("FOR")) { expectKw("UPDATE"); s.forUpdate = true; }
            if (kw("LOCK")) { expectKw("IN"); kw("SHARE"); expectKw("MODE"); }
            return s;
        }
        void limit(Select s) {
            if (kw("LIMIT")) {
                Expr a = primaryLimit();
                if (sym(",")) { s.offset = a; s.limit = primaryLimit(); }
                else { s.limit = a; if (kw("OFFSET")) s.offset = primaryLimit(); }
            }
        }
        Expr primaryLimit() {
            Tok k = next();
            if (k.t == T.NUMBER) return new Lit(Long.parseLong(k.s));
            if (k.t == T.PARAM) throw new MyError(1235, "42000", "placeholders are not supported");
            i--; throw err("LIMIT needs a number");
        }
        List<Order> orderList() {
            List<Order> l = new ArrayList<>();
            do { Expr e = expr(); boolean desc = kw("DESC"); if (!desc) kw("ASC"); l.add(new Order(e, desc)); } while (sym(","));
            return l;
        }
        Item item() {
            int start = i;
            if (peek().sym("*")) { next(); return new Item(new Star(null), null, "*"); }
            if ((peek().t == T.WORD || peek().t == T.QUOTED) && peek(1).sym(".") && peek(2).sym("*")) { String tb = ident(); next(); next(); return new Item(new Star(tb), null, tb + ".*"); }
            Expr e = expr();
            String label = labelOf(e, start);
            String alias = null;
            if (kw("AS")) alias = ident();
            else if (peek().t == T.QUOTED || peek().t == T.STRING || (peek().t == T.WORD && !RESERVED.contains(peek().s.toUpperCase(Locale.ROOT)))) alias = ident();
            return new Item(e, alias, label);
        }
        String labelOf(Expr e, int start) {
            if (e instanceof Col c) return c.name;
            StringBuilder b = new StringBuilder();
            for (int k = start; k < i; k++) {
                Tok x = t.get(k);
                if (b.length() > 0 && !x.sym(")") && !x.sym(",") && !x.sym("(") && !t.get(k - 1).sym("(")) b.append(x.sym("(") ? "" : (t.get(k - 1).t == T.WORD && x.sym("(") ? "" : " "));
                b.append(x.t == T.STRING ? "'" + x.s + "'" : x.t == T.SYSVAR ? "@@" + x.s : x.t == T.VAR ? "@" + x.s : x.s);
            }
            return b.toString();
        }

        List<Join> fromList() {
            List<Join> l = new ArrayList<>();
            l.add(new Join("FROM", tableRef(), null, null));
            while (true) {
                if (sym(",")) { l.add(new Join("CROSS", tableRef(), null, null)); continue; }
                String type = null;
                if (kw("NATURAL")) throw new MyError(1235, "42000", "NATURAL JOIN is not supported by MinecraftDB");
                if (kw("INNER") || kw("CROSS")) { expectKw("JOIN"); type = "INNER"; }
                else if (kw("STRAIGHT_JOIN")) type = "INNER";
                else if (kw("LEFT")) { kw("OUTER"); expectKw("JOIN"); type = "LEFT"; }
                else if (kw("RIGHT")) { kw("OUTER"); expectKw("JOIN"); type = "RIGHT"; }
                else if (kw("JOIN")) type = "INNER";
                if (type == null) return l;
                TableRef r = tableRef();
                Expr on = null; List<String> using = null;
                if (kw("ON")) on = expr();
                else if (kw("USING")) { expectSym("("); using = new ArrayList<>(); do using.add(ident()); while (sym(",")); expectSym(")"); }
                l.add(new Join(type, r, on, using));
            }
        }
        TableRef tableRef() {
            if (sym("(")) {
                if (peek().kw("SELECT") || peek().sym("(")) {
                    Select sub = selectWithUnion(); expectSym(")");
                    kw("AS"); String alias = ident();
                    return new TableRef(null, null, alias, sub);
                }
                TableRef inner = tableRef(); expectSym(")"); return inner;
            }
            String[] q = qualified();
            String alias = null;
            if (kw("AS")) alias = ident();
            else if (peek().t == T.QUOTED || (peek().t == T.WORD && !RESERVED.contains(peek().s.toUpperCase(Locale.ROOT)))) alias = ident();
            while (peek().kw("USE") || peek().kw("FORCE") || peek().kw("IGNORE")) { // index hints
                next(); if (!kw("INDEX")) kw("KEY");
                if (kw("FOR")) { if (!kw("JOIN")) { if (kw("ORDER") || kw("GROUP")) expectKw("BY"); } }
                expectSym("("); while (!sym(")")) next();
            }
            return new TableRef(q[0], q[1], alias, null);
        }

        // ---------- INSERT / REPLACE
        Stmt insert() {
            boolean replace = next().kw("REPLACE");
            boolean ignore = false;
            while (true) {
                if (kw("IGNORE")) ignore = true;
                else if (kw("LOW_PRIORITY") || kw("DELAYED") || kw("HIGH_PRIORITY")) {}
                else break;
            }
            kw("INTO");
            String table = qualified()[1];
            List<String> cols = null; List<List<Expr>> rows = new ArrayList<>(); Select sel = null;
            if (peek().sym("(") && !(peek(1).kw("SELECT"))) { next(); cols = new ArrayList<>(); if (!peek().sym(")")) do cols.add(colName()); while (sym(",")); expectSym(")"); }
            if (kw("VALUES") || kw("VALUE")) {
                do {
                    expectSym("(");
                    List<Expr> r = new ArrayList<>();
                    if (!peek().sym(")")) do r.add(kw("DEFAULT") ? new Default(null) : expr()); while (sym(","));
                    expectSym(")");
                    rows.add(r);
                } while (sym(","));
            } else if (kw("SET")) {
                cols = new ArrayList<>(); List<Expr> r = new ArrayList<>();
                do { cols.add(colName()); if (!sym("=")) expectSym(":="); r.add(kw("DEFAULT") ? new Default(null) : expr()); } while (sym(","));
                rows.add(r);
            } else if (peek().kw("SELECT") || peek().sym("(")) sel = selectWithUnion();
            else throw err("expected VALUES, SET or SELECT");
            List<Expr[]> onDup = null;
            if (kw("AS")) ident(); // row alias (MySQL 8.0.19+), treat like VALUES()
            if (kw("ON")) {
                expectKw("DUPLICATE"); expectKw("KEY"); expectKw("UPDATE");
                onDup = new ArrayList<>();
                do { String c = colName(); expectSym("="); onDup.add(new Expr[] {new Col(null, c), expr()}); } while (sym(","));
            }
            return new InsertStmt(table, cols, rows, sel, ignore, replace, onDup);
        }
        String colName() { String[] q = qualified(); if (sym(".")) return ident(); return q[1]; }

        Stmt update() {
            next();
            boolean ignore = false;
            while (true) { if (kw("IGNORE")) ignore = true; else if (kw("LOW_PRIORITY")) {} else break; }
            List<Join> tables = fromList();
            expectKw("SET");
            List<Expr[]> sets = new ArrayList<>();
            do {
                String[] q = qualified(); Col c;
                if (sym(".")) c = new Col(q[1], ident()); else c = new Col(q[0], q[1]);
                expectSym("=");
                sets.add(new Expr[] {c, kw("DEFAULT") ? new Default(c.name()) : expr()});
            } while (sym(","));
            Expr where = kw("WHERE") ? expr() : null;
            List<Order> order = List.of(); if (kw("ORDER")) { expectKw("BY"); order = orderList(); }
            Expr limit = null; if (kw("LIMIT")) limit = primaryLimit();
            return new UpdateStmt(tables, sets, where, order, limit, ignore);
        }

        Stmt delete() {
            next();
            while (kw("LOW_PRIORITY") || kw("QUICK") || kw("IGNORE")) {}
            List<String> targets = new ArrayList<>();
            List<Join> from;
            if (kw("FROM")) {
                from = fromList();
                if (kw("USING")) { // DELETE FROM t1, t2 USING ...
                    for (Join j : from) targets.add(j.ref().label());
                    from = fromList();
                }
            } else {
                do { String[] q = qualified(); String name = q[1]; if (sym(".")) { expectSym("*"); } else if (sym(".")) {} if (peek().sym(".")) { next(); expectSym("*"); } targets.add(name); } while (sym(","));
                expectKw("FROM");
                from = fromList();
            }
            Expr where = kw("WHERE") ? expr() : null;
            List<Order> order = List.of(); if (kw("ORDER")) { expectKw("BY"); order = orderList(); }
            Expr limit = null; if (kw("LIMIT")) limit = primaryLimit();
            if (targets.isEmpty()) targets.add(from.get(0).ref().label());
            return new DeleteStmt(targets, from, where, order, limit);
        }

        // ---------- DDL
        Stmt create() {
            next();
            kw("TEMPORARY");
            if (kw("DATABASE") || kw("SCHEMA")) { while (!atEnd()) next(); return new NoopStmt("CREATE DATABASE"); }
            if (peek().kw("INDEX") || peek().kw("UNIQUE") || peek().kw("FULLTEXT")) { while (!atEnd()) next(); return new NoopStmt("CREATE INDEX"); }
            if (peek().kw("VIEW") || peek().kw("TRIGGER") || peek().kw("PROCEDURE") || peek().kw("FUNCTION") || peek().kw("EVENT") || peek().kw("USER"))
                throw new MyError(1235, "42000", "CREATE " + peek().s.toUpperCase(Locale.ROOT) + " is not supported by MinecraftDB");
            expectKw("TABLE");
            boolean ine = false;
            if (kw("IF")) { expectKw("NOT"); expectKw("EXISTS"); ine = true; }
            String table = qualified()[1];
            if (kw("LIKE")) return new CreateStmt(table, ine, List.of(), List.of(), qualified()[1]);
            expectSym("(");
            List<ColumnDef> cols = new ArrayList<>(); List<IndexDef> idx = new ArrayList<>();
            do {
                IndexDef d = indexDef();
                if (d != null) { if (d.kind != null) idx.add(d); }
                else cols.add(columnDef());
            } while (sym(","));
            expectSym(")");
            while (!atEnd()) { if (kw("AS") || peek().kw("SELECT")) throw new MyError(1235, "42000", "CREATE TABLE ... SELECT is not supported by MinecraftDB"); next(); }
            return new CreateStmt(table, ine, cols, idx, null);
        }
        /** Returns null when the next element is a column; an IndexDef with kind null for ignored constraints. */
        IndexDef indexDef() {
            int save = i;
            String cname = null;
            if (kw("CONSTRAINT")) { if (!(peek().kw("PRIMARY") || peek().kw("UNIQUE") || peek().kw("FOREIGN") || peek().kw("CHECK"))) cname = ident(); }
            String kind;
            if (kw("PRIMARY")) { expectKw("KEY"); kind = "PRIMARY"; }
            else if (kw("UNIQUE")) { if (!kw("KEY")) kw("INDEX"); kind = "UNIQUE"; }
            else if (kw("FULLTEXT") || kw("SPATIAL")) { if (!kw("KEY")) kw("INDEX"); kind = "FULLTEXT"; }
            else if ((peek().kw("KEY") || peek().kw("INDEX")) && !peek(1).sym(",") && !peek(1).sym(")") && !isTypeWord(peek(1))) { next(); kind = "KEY"; }
            else if (kw("FOREIGN") || kw("CHECK")) { skipBalanced(); return new IndexDef(null, null, null, null); }
            else { i = save; return null; }
            String name = cname;
            if (!peek().sym("(")) { if (kw("USING")) next(); else name = ident(); }
            if (kw("USING")) next();
            expectSym("(");
            List<String> cols = new ArrayList<>(); List<Integer> lens = new ArrayList<>();
            do {
                cols.add(ident());
                Integer len = null;
                if (sym("(")) { len = Integer.parseInt(next().s); expectSym(")"); }
                lens.add(len);
                if (!kw("ASC")) kw("DESC");
            } while (sym(","));
            expectSym(")");
            while (!peek().sym(",") && !peek().sym(")") && !atEnd()) next(); // USING BTREE, COMMENT ...
            return new IndexDef(kind, kind.equals("PRIMARY") ? "PRIMARY" : name, cols, lens);
        }
        boolean isTypeWord(Tok k) { return k.t == T.WORD && TYPES.contains(k.s.toUpperCase(Locale.ROOT)); }
        void skipBalanced() {
            int depth = 0;
            while (!atEnd()) {
                if (peek().sym("(")) depth++;
                else if (peek().sym(")")) { if (depth == 0) return; depth--; }
                else if (peek().sym(",") && depth == 0) return;
                next();
            }
        }
        ColumnDef columnDef() {
            String name = ident();
            StringBuilder type = new StringBuilder(ident().toLowerCase(Locale.ROOT));
            if (type.toString().equals("double") && peek().kw("PRECISION")) { next(); }
            if (type.toString().equals("character") && peek().kw("VARYING")) { next(); type = new StringBuilder("varchar"); }
            if (sym("(")) {
                type.append('(');
                boolean first = true;
                do { if (!first) type.append(','); first = false; Tok k = next(); type.append(k.t == T.STRING ? "'" + k.s.replace("'", "''") + "'" : k.s); } while (sym(","));
                expectSym(")"); type.append(')');
            }
            boolean unsigned = false, notNull = false, hasDef = false, defNow = false, auto = false, pri = false, uni = false, onUpd = false;
            Object def = null; String comment = null;
            while (!peek().sym(",") && !peek().sym(")") && !atEnd()) {
                if (kw("UNSIGNED")) { unsigned = true; }
                else if (kw("SIGNED") || kw("ZEROFILL") || kw("BINARY")) {}
                else if (kw("CHARACTER")) { expectKw("SET"); ident(); }
                else if (kw("CHARSET")) ident();
                else if (kw("COLLATE")) ident();
                else if (kw("NOT")) { expectKw("NULL"); notNull = true; }
                else if (kw("NULL")) notNull = false;
                else if (kw("DEFAULT")) {
                    hasDef = true;
                    if (peek().kw("CURRENT_TIMESTAMP") || peek().kw("NOW") || peek().kw("LOCALTIMESTAMP")) { next(); if (sym("(")) { if (!sym(")")) { next(); expectSym(")"); } } defNow = true; }
                    else if (sym("(")) { Expr e = expr(); expectSym(")"); def = e instanceof Lit l ? l.v : null; }
                    else { Expr e = unary(); def = e instanceof Lit l ? l.v : e instanceof Unary u && u.op.equals("-") && u.e instanceof Lit l2 ? MyValues.neg(l2.v) : null; }
                }
                else if (kw("ON")) { expectKw("UPDATE"); next(); if (sym("(")) { if (!sym(")")) { next(); expectSym(")"); } } onUpd = true; }
                else if (kw("AUTO_INCREMENT")) auto = true;
                else if (kw("PRIMARY")) { expectKw("KEY"); pri = true; }
                else if (kw("UNIQUE")) { kw("KEY"); uni = true; }
                else if (kw("KEY")) pri = true;
                else if (kw("COMMENT")) comment = next().s;
                else if (kw("GENERATED") || kw("AS")) throw new MyError(1235, "42000", "generated columns are not supported by MinecraftDB");
                else next(); // COLUMN_FORMAT, STORAGE, VISIBLE, SRID ...
            }
            if (pri) notNull = true;
            return new ColumnDef(name, type.toString(), unsigned, notNull, hasDef, def, defNow, auto, pri, uni, comment, onUpd);
        }
        Stmt drop() {
            next(); kw("TEMPORARY");
            if (kw("DATABASE") || kw("SCHEMA") || kw("INDEX") || kw("VIEW") || kw("TRIGGER") || kw("PROCEDURE") || kw("FUNCTION") || kw("USER") || kw("EVENT")) {
                Tok what = t.get(i - 1);
                if (what.kw("INDEX")) { while (!atEnd()) next(); return new NoopStmt("DROP INDEX"); }
                throw new MyError(1235, "42000", "DROP " + what.s.toUpperCase(Locale.ROOT) + " is not supported by MinecraftDB");
            }
            expectKw("TABLE");
            boolean ie = false; if (kw("IF")) { expectKw("EXISTS"); ie = true; }
            List<String> l = new ArrayList<>(); do l.add(qualified()[1]); while (sym(","));
            kw("RESTRICT"); kw("CASCADE");
            return new DropStmt(l, ie);
        }
        Stmt alter() {
            next(); kw("ONLINE"); kw("IGNORE");
            expectKw("TABLE");
            String table = qualified()[1];
            List<Object[]> actions = new ArrayList<>();
            do {
                if (kw("ADD")) {
                    IndexDef d = indexDef();
                    if (d != null) { if (d.kind != null) actions.add(new Object[] {"ADD_INDEX", d}); }
                    else {
                        kw("COLUMN");
                        if (sym("(")) { do actions.add(new Object[] {"ADD_COLUMN", columnDef(), null}); while (sym(",")); expectSym(")"); }
                        else { ColumnDef c = columnDef(); String after = null; if (kw("FIRST")) after = ""; else if (kw("AFTER")) after = ident(); actions.add(new Object[] {"ADD_COLUMN", c, after}); }
                    }
                } else if (kw("DROP")) {
                    if (kw("PRIMARY")) { expectKw("KEY"); actions.add(new Object[] {"DROP_INDEX", "PRIMARY"}); }
                    else if (kw("INDEX") || kw("KEY")) actions.add(new Object[] {"DROP_INDEX", ident()});
                    else if (kw("FOREIGN")) { expectKw("KEY"); ident(); }
                    else { kw("COLUMN"); actions.add(new Object[] {"DROP_COLUMN", ident()}); }
                } else if (kw("CHANGE")) {
                    kw("COLUMN"); String old = ident(); ColumnDef c = columnDef(); String after = null; if (kw("FIRST")) after = ""; else if (kw("AFTER")) after = ident();
                    actions.add(new Object[] {"CHANGE", old, c, after});
                } else if (kw("MODIFY")) {
                    kw("COLUMN"); ColumnDef c = columnDef(); String after = null; if (kw("FIRST")) after = ""; else if (kw("AFTER")) after = ident();
                    actions.add(new Object[] {"CHANGE", c.name(), c, after});
                } else if (kw("RENAME")) {
                    if (kw("COLUMN")) { String a = ident(); expectKw("TO"); actions.add(new Object[] {"RENAME_COLUMN", a, ident()}); }
                    else if (kw("INDEX") || kw("KEY")) { String a = ident(); expectKw("TO"); actions.add(new Object[] {"RENAME_INDEX", a, ident()}); }
                    else { if (!kw("TO")) kw("AS"); throw new MyError(1235, "42000", "RENAME TABLE is not supported by MinecraftDB"); }
                } else { // ENGINE=, CONVERT TO CHARACTER SET, DEFAULT CHARSET, AUTO_INCREMENT= ...
                    while (!peek().sym(",") && !atEnd()) next();
                }
            } while (sym(","));
            return new AlterStmt(table, actions);
        }

        // ---------- SHOW / SET
        Stmt show() {
            next();
            boolean full = kw("FULL");
            kw("GLOBAL"); kw("SESSION"); kw("LOCAL");
            Tok w = next();
            String what = w.s.toUpperCase(Locale.ROOT);
            String arg = null;
            switch (what) {
                case "TABLES": case "DATABASES": case "SCHEMAS": case "VARIABLES": case "STATUS": case "WARNINGS": case "ERRORS": case "ENGINES": case "PROCESSLIST":
                case "COLLATION": case "PLUGINS": case "PRIVILEGES": case "TRIGGERS": case "EVENTS": break;
                case "CHARACTER": expectKw("SET"); what = "CHARSET"; break;
                case "CHARSET": break;
                case "GRANTS": while (!atEnd()) next(); break;
                case "TABLE": expectKw("STATUS"); what = "TABLE STATUS"; break;
                case "COLUMNS": case "FIELDS": what = "COLUMNS"; if (!kw("FROM")) expectKw("IN"); arg = qualified()[1]; break;
                case "INDEX": case "INDEXES": case "KEYS": what = "INDEX"; if (!kw("FROM")) expectKw("IN"); arg = qualified()[1]; break;
                case "CREATE": {
                    Tok k = next();
                    if (k.kw("TABLE")) { what = "CREATE TABLE"; arg = qualified()[1]; }
                    else if (k.kw("DATABASE") || k.kw("SCHEMA")) { what = "CREATE DATABASE"; kw("IF"); kw("NOT"); kw("EXISTS"); arg = ident(); }
                    else throw new MyError(1235, "42000", "SHOW CREATE " + k.s + " is not supported");
                    break;
                }
                case "PROCEDURE": case "FUNCTION": expectKw("STATUS"); what = "ROUTINE STATUS"; break;
                case "MASTER": case "SLAVE": case "REPLICA": case "BINARY": case "OPEN": case "ENGINE": case "PROFILES": while (!atEnd()) next(); return new ShowStmt("EMPTY", null, null, null, false);
                default: throw new MyError(1235, "42000", "SHOW " + what + " is not supported by MinecraftDB");
            }
            if (kw("FROM") || kw("IN")) { String db = qualified()[1]; if (arg == null && !what.equals("TABLES") && !what.equals("TABLE STATUS")) arg = db; }
            String like = null; Expr where = null;
            if (kw("LIKE")) like = next().s;
            else if (kw("WHERE")) where = expr();
            return new ShowStmt(what, arg, like, where, full);
        }
        Stmt set() {
            next();
            List<Object[]> l = new ArrayList<>();
            if (kw("NAMES") || peek().kw("CHARACTER") || peek().kw("CHARSET")) {
                while (!atEnd()) next(); return new NoopStmt("SET NAMES");
            }
            if (kw("TRANSACTION")) { while (!atEnd()) next(); return new NoopStmt("SET TRANSACTION"); }
            do {
                boolean system = true; String name;
                if (kw("GLOBAL") || kw("SESSION") || kw("LOCAL") || kw("PERSIST")) { if (kw("TRANSACTION")) { while (!atEnd() && !peek().sym(",")) next(); continue; } name = ident(); }
                else if (peek().t == T.SYSVAR) { name = next().s.replaceFirst("(?i)^(session|global|local)\\.", ""); }
                else if (peek().t == T.VAR) { name = next().s; system = false; }
                else name = ident();
                if (!sym("=")) expectSym(":=");
                Expr e;
                if (peek().kw("DEFAULT")) { next(); e = new Lit(null); }
                else if ((peek().t == T.WORD) && (peek(1).sym(",") || peek(1).t == T.EOF || peek(1).sym(";"))) e = new Lit(next().s);
                else e = expr();
                l.add(new Object[] {name, system, e});
            } while (sym(","));
            return new SetStmt(l);
        }

        // ---------- expressions (MySQL precedence)
        Expr expr() { return orX(); }
        Expr orX() { Expr e = xorX(); while (kw("OR") || sym("||")) e = new Bin("OR", e, xorX()); return e; }
        Expr xorX() { Expr e = andX(); while (kw("XOR")) e = new Bin("XOR", e, andX()); return e; }
        Expr andX() { Expr e = notX(); while (kw("AND") || sym("&&")) e = new Bin("AND", e, notX()); return e; }
        Expr notX() { if (kw("NOT")) return new Unary("NOT", notX()); return predicate(); }
        Expr predicate() {
            Expr e = bitOr();
            while (true) {
                Tok k = peek();
                if (k.t == T.SYM && Set.of("=", "<=>", ">=", ">", "<=", "<", "<>", "!=").contains(k.s)) {
                    next(); String op = k.s.equals("!=") ? "<>" : k.s;
                    if (peek().kw("ANY") || peek().kw("SOME") || peek().kw("ALL")) throw new MyError(1235, "42000", "ANY/ALL subqueries are not supported");
                    e = new Bin(op, e, bitOr()); continue;
                }
                if (kw("IS")) {
                    boolean not = kw("NOT");
                    if (kw("NULL")) e = new IsNull(e, not);
                    else if (kw("TRUE")) e = new IsBool(e, true, not);
                    else if (kw("FALSE")) e = new IsBool(e, false, not);
                    else if (kw("UNKNOWN")) e = new IsNull(e, not);
                    else throw err("expected NULL, TRUE or FALSE after IS");
                    continue;
                }
                int save = i;
                boolean not = kw("NOT");
                if (kw("LIKE")) { Expr p = bitOr(); Expr esc = kw("ESCAPE") ? bitOr() : null; e = new Like(e, p, esc, not, false); continue; }
                if (kw("REGEXP") || kw("RLIKE")) { e = new Like(e, bitOr(), null, not, true); continue; }
                if (kw("IN")) {
                    expectSym("(");
                    if (peek().kw("SELECT") || (peek().sym("(") && peek(1).kw("SELECT"))) { Select s = selectWithUnion(); expectSym(")"); e = new In(e, null, s, not); continue; }
                    List<Expr> l = new ArrayList<>();
                    if (!peek().sym(")")) do l.add(expr()); while (sym(","));
                    expectSym(")");
                    e = new In(e, l, null, not); continue;
                }
                if (kw("BETWEEN")) { Expr lo = bitOr(); expectKw("AND"); Expr hi = bitOr(); e = new Between(e, lo, hi, not); continue; }
                if (kw("SOUNDS")) { expectKw("LIKE"); bitOr(); throw new MyError(1235, "42000", "SOUNDS LIKE is not supported"); }
                i = save;
                return e;
            }
        }
        Expr bitOr() { Expr e = bitAnd(); while (peek().sym("|")) { next(); e = new Bin("|", e, bitAnd()); } return e; }
        Expr bitAnd() { Expr e = shift(); while (peek().sym("&")) { next(); e = new Bin("&", e, shift()); } return e; }
        Expr shift() { Expr e = add(); while (peek().sym("<<") || peek().sym(">>")) { String op = next().s; e = new Bin(op, e, add()); } return e; }
        Expr add() {
            Expr e = mul();
            while (true) {
                if (peek().sym("+") || peek().sym("-")) {
                    String op = next().s;
                    if (kw("INTERVAL")) { Expr amount = expr(); String unit = next().s.toUpperCase(Locale.ROOT); e = new Func(op.equals("+") ? "DATE_ADD" : "DATE_SUB", List.of(e, new Interval(amount, unit)), false, false, null, null); continue; }
                    e = new Bin(op, e, mul());
                } else return e;
            }
        }
        Expr mul() {
            Expr e = bitXor();
            while (true) {
                if (peek().sym("*") || peek().sym("/") || peek().sym("%")) { String op = next().s; e = new Bin(op, e, bitXor()); }
                else if (kw("DIV")) e = new Bin("DIV", e, bitXor());
                else if (kw("MOD")) e = new Bin("%", e, bitXor());
                else return e;
            }
        }
        Expr bitXor() { Expr e = unary(); while (peek().sym("^")) { next(); e = new Bin("^", e, unary()); } return e; }
        Expr unary() {
            if (sym("-")) return new Unary("-", unary());
            if (sym("+")) return unary();
            if (sym("!")) return new Unary("NOT", unary());
            if (sym("~")) return new Unary("~", unary());
            if (kw("BINARY")) return new Func("BINARY", List.of(unary()), false, false, null, null);
            Expr e = primary();
            while (kw("COLLATE")) ident();
            return e;
        }
        Expr primary() {
            Tok k = next();
            switch (k.t) {
                case NUMBER: {
                    if (k.s.contains(".") || k.s.contains("e") || k.s.contains("E")) return new Lit(new BigDecimal(k.s));
                    try { return new Lit(Long.parseLong(k.s)); } catch (NumberFormatException e) { return new Lit(new BigDecimal(k.s)); }
                }
                case STRING: {
                    StringBuilder b = new StringBuilder(k.s);
                    while (peek().t == T.STRING) b.append(next().s); // 'a' 'b' concatenation
                    return new Lit(b.toString());
                }
                case SYSVAR: return new Var(k.s.replaceFirst("(?i)^(session|global|local)\\.", ""), true);
                case VAR: return new Var(k.s, false);
                case PARAM: throw new MyError(1235, "42000", "placeholders (?) are not supported; send literal values");
                case EOF: i--; throw err("expected an expression");
                case SYM:
                    if (k.s.equals("(")) {
                        if (peek().kw("SELECT") || peek().kw("WITH")) { Select s = selectWithUnion(); expectSym(")"); return new SubQ(s); }
                        Expr e = expr();
                        if (sym(",")) { List<Expr> row = new ArrayList<>(List.of(e)); do row.add(expr()); while (sym(",")); expectSym(")"); return new Func("ROW", row, false, false, null, null); }
                        expectSym(")"); return e;
                    }
                    if (k.s.equals("{")) { ident(); Expr e = expr(); expectSym("}"); return e; } // ODBC escapes {d '...'}
                    i--; throw err("unexpected '" + k.s + "'");
                default: break;
            }
            if (k.t == T.QUOTED) return colRef(k.s);
            String u = k.s.toUpperCase(Locale.ROOT);
            switch (u) {
                case "NULL": return new Lit(null);
                case "TRUE": return new Lit(1L);
                case "FALSE": return new Lit(0L);
                case "DEFAULT":
                    if (sym("(")) { String c = ident(); expectSym(")"); return new Default(c); }
                    return new Default(null);
                case "EXISTS": { expectSym("("); Select s = selectWithUnion(); expectSym(")"); return new Exists(s, false); }
                case "CASE": {
                    Expr subject = peek().kw("WHEN") ? null : expr();
                    List<Expr[]> whens = new ArrayList<>();
                    while (kw("WHEN")) { Expr w = expr(); expectKw("THEN"); whens.add(new Expr[] {w, expr()}); }
                    Expr other = kw("ELSE") ? expr() : null;
                    expectKw("END");
                    return new Case(subject, whens, other);
                }
                case "INTERVAL": { Expr amount = expr(); String unit = next().s.toUpperCase(Locale.ROOT); return new Interval(amount, unit); }
                case "CURRENT_TIMESTAMP": case "CURRENT_DATE": case "CURRENT_TIME": case "LOCALTIME": case "LOCALTIMESTAMP": case "CURRENT_USER": case "UTC_TIMESTAMP": case "UTC_DATE": case "UTC_TIME":
                    if (sym("(")) { if (!peek().sym(")")) expr(); expectSym(")"); }
                    return new Func(u.equals("LOCALTIME") || u.equals("LOCALTIMESTAMP") ? "NOW" : u.equals("CURRENT_TIMESTAMP") ? "NOW" : u.equals("CURRENT_DATE") ? "CURDATE" : u.equals("CURRENT_TIME") ? "CURTIME" : u, List.of(), false, false, null, null);
                case "DATE": case "TIME": case "TIMESTAMP":
                    if (peek().t == T.STRING) return new Lit(next().s); // DATE '2024-01-01'
                    break;
                default: break;
            }
            if (peek().sym("(") && !RESERVED.contains(u) || peek().sym("(") && Set.of("LEFT", "RIGHT", "INSERT", "REPLACE", "MOD", "IF", "VALUES", "DATABASE", "SCHEMA", "USER", "CHAR", "CHARSET", "COLLATION", "FORMAT", "TRUNCATE", "INTERVAL", "DEFAULT").contains(u)) {
                next();
                return call(u);
            }
            if (RESERVED.contains(u) && !Set.of("KEY", "VALUE", "INDEX", "DATE", "TIME", "STATUS", "TIMESTAMP").contains(u)) { i--; throw err("unexpected keyword " + u); }
            return colRef(k.s);
        }
        Expr colRef(String first) {
            if (peek().sym(".") && (peek(1).t == T.WORD || peek(1).t == T.QUOTED)) {
                next(); String second = ident();
                if (peek().sym(".") && (peek(1).t == T.WORD || peek(1).t == T.QUOTED)) { next(); return new Col(second, ident()); } // db.table.col
                return new Col(first, second);
            }
            return new Col(null, first);
        }
        Expr call(String name) {
            switch (name) {
                case "COUNT": case "SUM": case "AVG": case "MIN": case "MAX": case "BIT_AND": case "BIT_OR": case "STD": case "STDDEV": case "VARIANCE": case "GROUP_CONCAT": {
                    if (name.equals("COUNT") && sym("*")) { expectSym(")"); return new Func("COUNT", List.of(), false, true, null, null); }
                    boolean distinct = kw("DISTINCT"); kw("ALL");
                    List<Expr> args = new ArrayList<>(); do args.add(expr()); while (sym(","));
                    List<Order> order = null; String sep = null;
                    if (name.equals("GROUP_CONCAT")) {
                        if (kw("ORDER")) { expectKw("BY"); order = orderList(); }
                        if (kw("SEPARATOR")) sep = next().s;
                    }
                    expectSym(")");
                    if (kw("OVER")) throw new MyError(1235, "42000", "window functions are not supported");
                    return new Func(name, args, distinct, false, order, sep);
                }
                case "CAST": { Expr e = expr(); expectKw("AS"); String type = castType(); expectSym(")"); return new Cast(e, type); }
                case "CONVERT": {
                    Expr e = expr();
                    if (kw("USING")) { ident(); expectSym(")"); return e; }
                    expectSym(","); String type = castType(); expectSym(")"); return new Cast(e, type);
                }
                case "EXTRACT": { String unit = next().s.toUpperCase(Locale.ROOT); expectKw("FROM"); Expr e = expr(); expectSym(")"); return new Func("EXTRACT", List.of(new Lit(unit), e), false, false, null, null); }
                case "TRIM": {
                    String mode = "BOTH";
                    if (kw("BOTH")) mode = "BOTH"; else if (kw("LEADING")) mode = "LEADING"; else if (kw("TRAILING")) mode = "TRAILING";
                    Expr a = null, b;
                    if (kw("FROM")) b = expr();
                    else { a = expr(); if (kw("FROM")) b = expr(); else { b = a; a = null; } }
                    expectSym(")");
                    return new Func("TRIM", Arrays.asList(new Lit(mode), a == null ? new Lit(" ") : a, b), false, false, null, null);
                }
                case "POSITION": { Expr a = bitOr(); expectKw("IN"); Expr b = expr(); expectSym(")"); return new Func("LOCATE", List.of(a, b), false, false, null, null); }
                case "SUBSTRING": case "SUBSTR": case "MID": {
                    Expr s = expr(); List<Expr> args = new ArrayList<>(List.of(s));
                    if (kw("FROM")) { args.add(expr()); if (kw("FOR")) args.add(expr()); }
                    else while (sym(",")) args.add(expr());
                    expectSym(")"); return new Func("SUBSTRING", args, false, false, null, null);
                }
                case "VALUES": case "VALUE": { String c = colName(); expectSym(")"); return new ValuesRef(c); }
                case "CHAR": { List<Expr> args = new ArrayList<>(); do args.add(expr()); while (sym(",")); if (kw("USING")) ident(); expectSym(")"); return new Func("CHAR", args, false, false, null, null); }
                case "DATE_ADD": case "DATE_SUB": case "ADDDATE": case "SUBDATE": case "TIMESTAMPADD": case "TIMESTAMPDIFF": {
                    List<Expr> args = new ArrayList<>();
                    if (name.startsWith("TIMESTAMP")) { args.add(new Lit(next().s.toUpperCase(Locale.ROOT))); expectSym(","); }
                    do args.add(expr()); while (sym(","));
                    expectSym(")");
                    String n = name.equals("ADDDATE") ? "DATE_ADD" : name.equals("SUBDATE") ? "DATE_SUB" : name;
                    return new Func(n, args, false, false, null, null);
                }
                case "MATCH": throw new MyError(1235, "42000", "MATCH ... AGAINST (full-text search) is not supported by MinecraftDB");
                default: {
                    List<Expr> args = new ArrayList<>();
                    if (!peek().sym(")")) do args.add(expr()); while (sym(","));
                    expectSym(")");
                    return new Func(name, args, false, false, null, null);
                }
            }
        }
        String castType() {
            StringBuilder b = new StringBuilder(next().s.toUpperCase(Locale.ROOT));
            if (b.toString().equals("UNSIGNED") || b.toString().equals("SIGNED")) { kw("INTEGER"); kw("INT"); }
            if (sym("(")) { while (!sym(")")) next(); }
            while (kw("CHARACTER") || kw("CHARSET") || kw("COLLATE")) { kw("SET"); ident(); }
            return b.toString();
        }
    }

    static final Set<String> TYPES = new HashSet<>(Arrays.asList(("BIT TINYINT SMALLINT MEDIUMINT INT INTEGER BIGINT REAL DOUBLE FLOAT DECIMAL NUMERIC DATE TIME TIMESTAMP "
            + "DATETIME YEAR CHAR VARCHAR BINARY VARBINARY TINYBLOB BLOB MEDIUMBLOB LONGBLOB TINYTEXT TEXT MEDIUMTEXT LONGTEXT ENUM SET JSON BOOL BOOLEAN").split(" ")));
}
