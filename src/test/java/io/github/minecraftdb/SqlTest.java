package io.github.minecraftdb;

import java.util.*;

/** Sql engine without HTTP or Bukkit. */
public final class SqlTest {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    static final List<RestApi.Record> ROWS = List.of(
            new RestApi.Record("player_ada", "{\"name\":\"Ada\",\"level\":12,\"biome\":\"desert\",\"home\":{\"x\":10,\"y\":64},\"vip\":true}", 3),
            new RestApi.Record("player_bob", "{\"name\":\"Bob\",\"level\":3,\"biome\":\"taiga\",\"home\":{\"x\":-5,\"y\":70},\"vip\":false}", 1),
            new RestApi.Record("player_cy", "{\"name\":\"Cy\",\"level\":40,\"biome\":\"desert\",\"key\":\"inner\"}", 2),
            new RestApi.Record("note", "just text, not json", 1),
            new RestApi.Record("player_dee", "{\"name\":\"Dee O'Neil\",\"level\":\"7\",\"biome\":\"Taiga\"}", 5));

    static List<List<Object>> rows(String sql) {
        @SuppressWarnings("unchecked") List<List<Object>> r = (List<List<Object>>) Sql.parse(sql).execute(ROWS).get("rows");
        return r;
    }
    static Map<String, Object> run(String sql) { return Sql.parse(sql).execute(ROWS); }
    static String err(String sql) {
        try { Sql.parse(sql).execute(ROWS); return null; } catch (Sql.SqlException e) { return e.getMessage(); }
    }

    static String err2(String sql) {
        try { Sql.parse(sql).plan(ROWS); return ""; } catch (Sql.SqlException e) { return e.getMessage(); }
    }

    public static void main(String[] args) {
        // basics
        check(rows("SELECT * FROM t").size() == 5, "star returns all rows");
        check(run("select * from t").get("columns").equals(List.of("key", "value", "version")), "star columns");
        check(rows("SELECT key FROM t").get(0).equals(List.of("note")), "rows sorted by key by default");
        check(rows("SELECT name FROM t WHERE key = 'player_ada'").equals(List.of(List.of("Ada"))), "json field");
        check(rows("SELECT home.x, home.y FROM t WHERE key='player_bob'").equals(List.of(List.of(-5L, 70L))), "nested path");
        check(run("SELECT home.x FROM t").get("columns").equals(List.of("home.x")), "path label");
        check(rows("SELECT value.key FROM t WHERE key='player_cy'").equals(List.of(List.of("inner"))), "value.key reaches json field");
        check(rows("SELECT \"key\" FROM t WHERE key='player_cy'").equals(List.of(List.of("inner"))), "quoted ident is json field");
        check(rows("SELECT name FROM t WHERE key='note'").get(0).get(0) == null, "non json value gives null");
        check(rows("SELECT version FROM t WHERE key='player_dee'").equals(List.of(List.of(5L))), "version column");
        // where
        check(rows("SELECT key FROM t WHERE level > 10").size() == 2, "numeric compare");
        check(rows("SELECT key FROM t WHERE level > 5 AND level < 10").equals(List.of(List.of("player_dee"))), "numeric text compares as number");
        check(rows("SELECT key FROM t WHERE biome = 'desert' OR name = 'Bob'").size() == 3, "or");
        check(rows("SELECT key FROM t WHERE NOT (biome = 'desert')").size() == 2, "not skips null rows");
        check(rows("SELECT key FROM t WHERE name LIKE 'D%'").size() == 1, "like");
        check(rows("SELECT key FROM t WHERE biome ILIKE 'taiga'").size() == 2, "ilike");
        check(rows("SELECT key FROM t WHERE name LIKE '_o_'").size() == 1, "like underscore");
        check(rows("SELECT key FROM t WHERE name NOT LIKE '%a%'").size() == 3, "not like");
        check(rows("SELECT key FROM t WHERE level IN (3, 40)").size() == 2, "in");
        check(rows("SELECT key FROM t WHERE level NOT IN (3)").size() == 3, "not in");
        check(rows("SELECT key FROM t WHERE level BETWEEN 3 AND 12").size() == 3, "between");
        check(rows("SELECT key FROM t WHERE name IS NULL").equals(List.of(List.of("note"))), "is null");
        check(rows("SELECT key FROM t WHERE vip").size() == 1 && rows("SELECT key FROM t WHERE vip = false").size() == 1, "booleans");
        check(rows("SELECT key FROM t WHERE name = 'Dee O''Neil'").size() == 1, "escaped quote");
        check(rows("SELECT key FROM t WHERE value LIKE '%text%'").size() == 1, "value column");
        // expressions
        check(rows("SELECT level * 2 + 1 AS x FROM t WHERE key='player_ada'").equals(List.of(List.of(25L))), "arithmetic");
        check(rows("SELECT 7 / 2").equals(List.of(List.of(new java.math.BigDecimal("3.5")))), "select without from");
        check(rows("SELECT UPPER(name) || '!' FROM t WHERE key='player_bob'").equals(List.of(List.of("BOB!"))), "functions and concat");
        check(rows("SELECT LENGTH('📚ab'), SUBSTR('minecraft', 5, 5), ROUND(2.345, 2), ABS(-3), COALESCE(NULL, 'x'), TRIM('  a ')")
                .equals(List.of(List.of(3L, "craft", new java.math.BigDecimal("2.35"), 3L, "x", "a"))), "function set");
        // aggregates
        check(rows("SELECT COUNT(*) FROM t").equals(List.of(List.of(5L))), "count star");
        check(rows("SELECT COUNT(name), COUNT(DISTINCT biome) FROM t").equals(List.of(List.of(4L, 3L))), "count col, distinct is case sensitive");
        check(rows("SELECT SUM(level), MIN(level), MAX(level) FROM t").equals(List.of(List.of(62L, 3L, 40L))), "sum min max");
        check(rows("SELECT AVG(level) FROM t WHERE biome='desert'").equals(List.of(List.of(26L))), "avg");
        check(rows("SELECT COUNT(*) FROM t WHERE level > 1000").equals(List.of(List.of(0L))), "aggregate over empty set");
        var g = rows("SELECT LOWER(biome) AS b, COUNT(*) AS n FROM t WHERE biome IS NOT NULL GROUP BY LOWER(biome) ORDER BY n DESC, b");
        check(g.equals(List.of(List.of("desert", 2L), List.of("taiga", 2L))), "group by " + g);
        check(rows("SELECT biome, COUNT(*) FROM t GROUP BY biome HAVING COUNT(*) > 1").equals(List.of(List.of("desert", 2L))), "having");
        // order, limit, distinct
        check(rows("SELECT name FROM t WHERE name IS NOT NULL ORDER BY level DESC LIMIT 2").equals(List.of(List.of("Cy"), List.of("Ada"))), "order desc limit");
        check(rows("SELECT name FROM t ORDER BY level LIMIT 1").equals(List.of(List.of("Bob"))), "order asc, nulls last");
        check(rows("SELECT name, level FROM t WHERE level IS NOT NULL ORDER BY 2 DESC LIMIT 1 OFFSET 1").equals(List.of(List.of("Ada", 12L))), "order by position, offset");
        check(rows("SELECT DISTINCT biome FROM t WHERE biome IS NOT NULL ORDER BY biome").size() == 3, "distinct");
        check(rows("SELECT key FROM t LIMIT 0").isEmpty(), "limit 0");
        check(rows("SELECT name FROM t -- comment\n WHERE /* inline */ key = 'player_ada';").size() == 1, "comments and semicolon");
        check(Sql.parse("SHOW TABLES").showTables(), "show tables");
        check(Sql.parse("SELECT 1").table() == null && "players".equals(Sql.parse("SELECT key FROM players").table()), "table name");
        // errors
        check(err("DELETE FROM t").contains("WHERE"), "delete needs where");
        check(err("DROP TABLE t").contains("not supported"), "ddl rejected");
        // write plans (no writing here)
        var del = Sql.parse("DELETE FROM t WHERE biome = 'desert'").plan(ROWS);
        check(del.size() == 2 && del.get(0).value() == null && del.get(0).ifMatch() != null, "delete plan carries etags");
        var up = Sql.parse("UPDATE t SET level = level * 2, home.z = 'n' WHERE key = 'player_bob'").plan(ROWS);
        check(up.size() == 1 && up.get(0).value().equals("{\"name\":\"Bob\",\"level\":6,\"biome\":\"taiga\",\"home\":{\"x\":-5,\"y\":70,\"z\":\"n\"},\"vip\":false}"), "update keeps other fields " + up);
        var ins = Sql.parse("INSERT INTO t (key, a.b, c) VALUES ('new_1', 1.50, NULL)").plan(ROWS);
        check(ins.size() == 1 && ins.get(0).value().equals("{\"a\":{\"b\":1.5},\"c\":null}") && ins.get(0).ifNoneMatch(), "insert builds nested json " + ins);
        check(Sql.parse("INSERT INTO t (key, value) VALUES ('note', 'x') ON CONFLICT DO NOTHING").plan(ROWS).isEmpty(), "on conflict skips");
        check(err2("INSERT INTO t (key, value) VALUES ('note', 'x')").contains("already exists"), "duplicate key");
        check(err2("INSERT INTO t (key, value) VALUES ('bad key!', 'x')").contains("invalid key"), "key validated");
        check(err2("INSERT INTO t (key, name) VALUES ('k', Ada)").contains("constants"), "bare identifier in values");
        check(err2("UPDATE t SET name = 'x' WHERE true").contains("not a JSON object"), "field update on text");
        check(err2("UPDATE t SET version = 1 WHERE true").contains("version"), "version immutable");
        check(err2("INSERT INTO t (key, value, name) VALUES ('k', 'v', 'n')").contains("not both"), "value and fields");
        check(err("SELECT * FROM t; DROP TABLE t").contains("Only one statement"), "single statement");
        check(err("SELECT FROM t") != null, "missing columns");
        check(err("SELECT name FROM t WHERE").contains("end of statement"), "error at end");
        check(err("SELECT 'abc") != null && err("SELECT 'abc").contains("Unterminated"), "unterminated string");
        check(err("SELECT name FROM t WHERE COUNT(*) > 1").contains("HAVING"), "aggregate in where");
        check(err("SELECT nope(1)").contains("Unknown function"), "unknown function");
        check(err("SELECT 1/0").contains("Division by zero"), "division by zero");
        check(err("SELECT name * 2 FROM t WHERE key='player_ada'").contains("needs numbers"), "type error");
        check(err("SELECT * FROM \"bad name!\"").contains("Invalid table name"), "table name validated");
        check(err("SELECT key FROM t LIMIT -1") != null, "negative limit");
        check(err("SELECT name FROM t ORDER BY 5") .contains("out of range"), "order position range");
        check(err("x".repeat(Sql.MAX_SQL + 1)).contains("longer"), "length limit");
        // truncation
        List<RestApi.Record> many = new ArrayList<>();
        for (int i = 0; i < Sql.MAX_ROWS + 5; i++) many.add(new RestApi.Record(String.format("k%05d", i), "{}", 1));
        var big = Sql.parse("SELECT key FROM t").execute(many);
        check(((List<?>) big.get("rows")).size() == Sql.MAX_ROWS && Boolean.TRUE.equals(big.get("truncated")), "row cap");
        check(Boolean.FALSE.equals(Sql.parse("SELECT key FROM t LIMIT 10").execute(many).get("truncated")), "limit is not truncation");
        System.out.println("SqlTest passed " + checks + " checks");
    }
}
