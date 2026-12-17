package io.github.minecraftdb;

import java.util.*;

/** MySQL engine against an in-memory store with the same write rules as the barrels (ETags, 24 char keys, book size). */
public final class MyEngineTest {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    /** In-memory store: table -> key -> record. Snapshots change identity after every write, like the plugin. */
    static final class MemStore implements MyEngine.Store {
        final Map<String, TreeMap<String, RestApi.Record>> tables = new TreeMap<>();
        final Map<String, List<RestApi.Record>> snaps = new HashMap<>();
        int etags, writes;
        public List<String> tables() { return new ArrayList<>(tables.keySet()); }
        public void createTable(String t) { if (tables.putIfAbsent(BookCodec.name(t), new TreeMap<>()) != null) throw new RestApi.ApiException(409, "table_exists", "exists"); }
        public void dropTable(String t) { tables.remove(t); snaps.remove(t); }
        public List<RestApi.Record> rows(String t) {
            return snaps.computeIfAbsent(t, x -> { TreeMap<String, RestApi.Record> m = tables.get(t); if (m == null) throw new RestApi.ApiException(404, "table_not_found", t); return List.copyOf(m.values()); });
        }
        public void apply(String t, List<Sql.Write> ws) {
            TreeMap<String, RestApi.Record> m = tables.get(t);
            for (Sql.Write w : ws) {
                BookCodec.name(w.key());
                RestApi.Record old = m.get(w.key());
                if (w.ifNoneMatch() && old != null) throw new RestApi.ApiException(412, "precondition_failed", "exists");
                if (w.ifMatch() != null && (old == null || !w.ifMatch().equals("*") && !w.ifMatch().equals(old.etag()))) throw new RestApi.ApiException(412, "precondition_failed", "changed");
                writes++;
                if (w.value() == null) { if (old == null) throw new RestApi.ApiException(404, "record_not_found", "gone"); m.remove(w.key()); }
                else {
                    if (BookCodec.encode(w.value()).size() > 99) throw new IllegalArgumentException("too large");
                    m.put(w.key(), new RestApi.Record(w.key(), w.value(), old == null ? 1 : old.version() + 1, "e" + (++etags)));
                }
            }
            snaps.remove(t);
        }
    }

    static MemStore store;
    static MyEngine eng;
    static MyEngine.Session ses;

    static MyEngine.Result q(String sql) { return eng.execute(ses, sql); }
    static List<List<Object>> rows(String sql) {
        MyEngine.Result r = q(sql);
        List<List<Object>> out = new ArrayList<>();
        for (Object[] row : r.rows) out.add(Arrays.asList(row));
        return out;
    }
    static Object one(String sql) { List<List<Object>> r = rows(sql); check(r.size() == 1 && r.get(0).size() == 1, "one value expected for " + sql + " got " + r); return r.get(0).get(0); }
    static int err(String sql) { try { q(sql); return 0; } catch (MyAst.MyError e) { return e.code; } }

    public static void main(String[] args) {
        store = new MemStore();
        eng = new MyEngine(store, "minecraft");
        ses = new MyEngine.Session(1, "minecraft");

        // ----- connection chatter of PHP/mysqli, WordPress and GUI clients
        q("SET NAMES utf8mb4 COLLATE utf8mb4_unicode_520_ci");
        q("SET SESSION sql_mode='NO_ZERO_IN_DATE,ERROR_FOR_DIVISION_BY_ZERO'");
        check(one("SELECT @@SESSION.sql_mode").equals("NO_ZERO_IN_DATE,ERROR_FOR_DIVISION_BY_ZERO"), "session var stored");
        check(one("SELECT VERSION()").toString().startsWith("8.0"), "version");
        check(rows("SHOW VARIABLES LIKE 'max_allowed_packet'").get(0).get(1).equals("16777216"), "show variables like");
        check(one("SELECT DATABASE()").equals("minecraft"), "database()");
        check(rows("SHOW DATABASES").size() == 2, "show databases");
        q("/*!40101 SET character_set_client = utf8 */;");
        check(rows("SELECT @@version_comment LIMIT 1").size() == 1, "mysql cli greeting");

        // ----- WordPress schema (dbDelta style)
        q("CREATE TABLE wp_options (\n option_id bigint(20) unsigned NOT NULL auto_increment,\n option_name varchar(191) NOT NULL default '',\n"
                + " option_value longtext NOT NULL,\n autoload varchar(20) NOT NULL default 'yes',\n PRIMARY KEY  (option_id),\n UNIQUE KEY option_name (option_name),\n"
                + " KEY autoload (autoload)\n) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_520_ci");
        q("CREATE TABLE wp_posts (\n ID bigint(20) unsigned NOT NULL auto_increment,\n post_author bigint(20) unsigned NOT NULL default '0',\n"
                + " post_date datetime NOT NULL default '0000-00-00 00:00:00',\n post_content longtext NOT NULL,\n post_title text NOT NULL,\n"
                + " post_status varchar(20) NOT NULL default 'publish',\n post_name varchar(200) NOT NULL default '',\n post_type varchar(20) NOT NULL default 'post',\n"
                + " post_parent bigint(20) unsigned NOT NULL default '0',\n menu_order int(11) NOT NULL default '0',\n comment_count bigint(20) NOT NULL default '0',\n"
                + " PRIMARY KEY  (ID),\n KEY post_name (post_name(191)),\n KEY type_status_date (post_type,post_status,post_date,ID),\n KEY post_parent (post_parent)\n) DEFAULT CHARACTER SET utf8mb4");
        q("CREATE TABLE wp_term_relationships (\n object_id bigint(20) unsigned NOT NULL default 0,\n term_taxonomy_id bigint(20) unsigned NOT NULL default 0,\n"
                + " term_order int(11) NOT NULL default 0,\n PRIMARY KEY  (object_id,term_taxonomy_id),\n KEY term_taxonomy_id (term_taxonomy_id)\n)");
        q("CREATE TABLE IF NOT EXISTS wp_options (x int)");
        check(err("CREATE TABLE wp_options (x int)") == 1050, "duplicate table");
        check(rows("SHOW TABLES").equals(List.of(List.of("wp_options"), List.of("wp_posts"), List.of("wp_term_relationships"))), "schema table hidden: " + rows("SHOW TABLES"));
        check(rows("SHOW TABLES LIKE 'wp\\_posts'").size() == 1, "show tables like with escape");
        check(store.tables.values().stream().allMatch(m -> m.containsKey(MyEngine.SCHEMA_KEY)), "schema lives as books");
        List<List<Object>> desc = rows("DESCRIBE wp_options");
        check(desc.get(0).equals(Arrays.asList("option_id", "bigint(20) unsigned", "NO", "PRI", null, "auto_increment")), "describe: " + desc.get(0));
        check(desc.get(1).get(3).equals("UNI") && desc.get(3).get(3).equals("MUL"), "describe keys");
        check(rows("SHOW FULL COLUMNS FROM wp_posts").size() == 11, "show full columns");
        check(rows("SHOW INDEX FROM wp_posts").size() == 7, "show index rows per column");
        check(one("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'minecraft'").equals(3L), "information_schema.tables");
        check(rows("SHOW CREATE TABLE wp_options").get(0).get(1).toString().contains("UNIQUE KEY `option_name` (`option_name`)"), "show create table");

        // ----- inserts, auto increment, last insert id
        MyEngine.Result r = q("INSERT INTO `wp_options` (`option_name`, `option_value`, `autoload`) VALUES ('siteurl', 'http://localhost', 'yes')");
        check(r.affected == 1 && r.insertId == 1, "insert id 1");
        q("INSERT INTO wp_options (option_name, option_value, autoload) VALUES ('blogname', 'Books & Barrels', 'yes'), ('blogdescription', 'It\\'s \"stored\" in books', 'yes'), ('cron', 'a:0:{}', 'no')");
        check(ses.lastInsertId == 2, "multi-row insert reports first id");
        check(one("SELECT LAST_INSERT_ID()").equals(2L), "last_insert_id()");
        check(one("SELECT option_value FROM wp_options WHERE option_name = 'blogdescription'").equals("It's \"stored\" in books"), "escapes round trip");
        check(err("INSERT INTO wp_options (option_name, option_value) VALUES ('siteurl', 'x')") == 1062, "unique key enforced");
        check(err("INSERT INTO wp_options (option_name, option_value) VALUES ('SITEURL ', 'x')") == 1062, "unique key is case and trailing-space insensitive");
        check(q("INSERT IGNORE INTO wp_options (option_name, option_value) VALUES ('siteurl', 'x')").affected == 0, "insert ignore");
        r = q("INSERT INTO `wp_options` (`option_name`, `option_value`, `autoload`) VALUES ('blogname', 'New name', 'yes') ON DUPLICATE KEY UPDATE `option_name` = VALUES(`option_name`), `option_value` = VALUES(`option_value`), `autoload` = VALUES(`autoload`)");
        check(r.affected == 2, "on duplicate key update reports 2");
        check(one("SELECT option_value FROM wp_options WHERE option_id = 2").equals("New name"), "upsert applied in place");
        check(one("SELECT COUNT(*) FROM wp_options").equals(4L), "count after upsert");
        check(store.tables.get("wp_options").containsKey("2"), "book key is the primary key");
        q("INSERT INTO wp_options (option_name, option_value) VALUES ('_transient_x', 'v')");
        long transientId = ses.lastInsertId;
        check(transientId > 4 && one("SELECT MAX(option_id) FROM wp_options").equals(transientId), "auto increment continues");
        q("DELETE FROM wp_options WHERE option_name = '_transient_x'");
        q("INSERT INTO wp_options (option_name, option_value) VALUES ('_transient_y', 'v')");
        check(one("SELECT option_id FROM wp_options WHERE option_name='_transient_y'").equals(transientId + 1), "auto increment never reuses ids");
        check(one("SELECT autoload FROM wp_options WHERE option_name = '_transient_y'").equals("yes"), "string default applied");

        // ----- the queries WordPress actually runs on every page
        List<List<Object>> autoload = rows("SELECT option_name, option_value FROM wp_options WHERE autoload IN ( 'yes', 'on', 'auto-on', 'auto' )");
        check(autoload.size() == 4, "autoload options: " + autoload);
        check(rows("SELECT option_value FROM wp_options WHERE option_name = 'nope' LIMIT 1").isEmpty(), "missing option");
        r = q("UPDATE `wp_options` SET `option_value` = 'a:1:{i:0;s:3:\\\"abc\\\";}' WHERE `option_name` = 'cron'");
        check(r.affected == 1, "update affected");
        check(one("SELECT option_value FROM wp_options WHERE option_name='cron'").equals("a:1:{i:0;s:3:\"abc\";}"), "serialized php survives");
        check(q("UPDATE wp_options SET option_value = 'a:1:{i:0;s:3:\"abc\";}' WHERE option_name='cron'").affected == 0, "unchanged update affects 0");

        q("INSERT INTO wp_posts (post_author, post_date, post_content, post_title, post_status, post_name, post_type) VALUES "
                + "(1, '2026-12-01 10:00:00', 'Welcome to WordPress.', 'Hello world!', 'publish', 'hello-world', 'post'),"
                + "(1, '2026-12-02 11:00:00', 'Sample page', 'Sample Page', 'publish', 'sample-page', 'page'),"
                + "(1, '2026-12-03 12:00:00', 'Draft', 'A draft', 'draft', '', 'post'),"
                + "(1, '2026-12-04 09:30:00', 'Second', 'Second post', 'publish', 'second', 'post')");
        List<List<Object>> posts = rows("SELECT SQL_CALC_FOUND_ROWS  wp_posts.ID FROM wp_posts  WHERE 1=1  AND ((wp_posts.post_type = 'post' AND (wp_posts.post_status = 'publish')))  ORDER BY wp_posts.post_date DESC LIMIT 0, 1");
        check(posts.equals(List.of(List.of(4L))), "main loop query: " + posts);
        check(one("SELECT FOUND_ROWS()").equals(2L), "found_rows after calc");
        check(rows("SELECT wp_posts.* FROM wp_posts WHERE ID IN (1,4)").get(0).size() == 11, "posts.* columns");
        check(one("SELECT post_type FROM wp_posts WHERE post_name = 'sample-page' AND post_type IN ('page','attachment')").equals("page"), "page by path");
        check(rows("SELECT YEAR(post_date) AS `year`, MONTH(post_date) AS `month`, count(ID) as posts FROM wp_posts WHERE post_type = 'post' AND post_status = 'publish' GROUP BY YEAR(post_date), MONTH(post_date) ORDER BY post_date DESC")
                .equals(List.of(List.of(2026L, 12L, 2L))), "archives widget");
        check(rows("SELECT post_status, COUNT( * ) AS num_posts FROM wp_posts WHERE post_type = 'post' GROUP BY post_status").size() == 2, "count posts by status");
        check(one("SELECT DATE_FORMAT(post_date, '%Y/%m/%d') FROM wp_posts WHERE ID = 1").equals("2026/12/01"), "date_format");
        check(one("SELECT ID FROM wp_posts WHERE post_date > DATE_SUB('2026-12-04 12:00:00', INTERVAL 1 DAY) AND post_type='post'").equals(4L), "interval arithmetic");
        check(one("SELECT COUNT(*) FROM wp_posts WHERE post_date >= '2026-12-02' AND post_date < '2026-12-04'").equals(2L), "datetime string range");

        // joins
        q("INSERT INTO wp_term_relationships (object_id, term_taxonomy_id) VALUES (1, 1), (4, 1), (4, 2)");
        check(store.tables.get("wp_term_relationships").containsKey("c4_2"), "composite key book name");
        check(err("INSERT INTO wp_term_relationships (object_id, term_taxonomy_id) VALUES (4, 2)") == 1062, "composite primary key");
        check(rows("SELECT p.ID, tr.term_taxonomy_id FROM wp_posts AS p INNER JOIN wp_term_relationships AS tr ON p.ID = tr.object_id WHERE tr.term_taxonomy_id IN (1) ORDER BY p.ID").equals(
                List.of(List.of(1L, 1L), List.of(4L, 1L))), "inner join");
        check(rows("SELECT p.ID, tr.object_id FROM wp_posts p LEFT JOIN wp_term_relationships tr ON (p.ID = tr.object_id) WHERE p.post_type = 'page'").equals(
                List.of(Arrays.asList(2L, null))), "left join null side");
        check(one("SELECT COUNT(DISTINCT object_id) FROM wp_term_relationships").equals(2L), "count distinct");
        check(rows("SELECT object_id, GROUP_CONCAT(term_taxonomy_id ORDER BY term_taxonomy_id DESC SEPARATOR '|') FROM wp_term_relationships GROUP BY object_id HAVING COUNT(*) > 1").equals(
                List.of(List.of(4L, "2|1"))), "group_concat + having");
        check(rows("SELECT ID FROM wp_posts WHERE ID IN (SELECT object_id FROM wp_term_relationships WHERE term_taxonomy_id = 2)").equals(List.of(List.of(4L))), "in subquery");
        check(rows("SELECT ID FROM wp_posts p WHERE NOT EXISTS (SELECT 1 FROM wp_term_relationships t WHERE t.object_id = p.ID) ORDER BY ID").equals(List.of(List.of(2L), List.of(3L))), "correlated not exists");
        check(one("SELECT (SELECT COUNT(*) FROM wp_term_relationships t WHERE t.object_id = p.ID) FROM wp_posts p WHERE ID = 4").equals(2L), "scalar subquery");
        check(rows("SELECT ID FROM wp_posts WHERE post_type='page' UNION SELECT object_id FROM wp_term_relationships ORDER BY 1").equals(List.of(List.of(1L), List.of(2L), List.of(4L))), "union");
        check(rows("SELECT * FROM (SELECT ID, post_type FROM wp_posts) AS x WHERE x.post_type = 'page'").equals(List.of(List.of(2L, "page"))), "derived table");
        check(err("SELECT ID FROM wp_posts p JOIN wp_term_relationships t ON p.ID = t.object_id WHERE term_order = 0 AND ID = ID") == 0, "unambiguous columns");

        // expressions and functions
        check(one("SELECT IF(1 > 2, 'a', 'b')").equals("b"), "if");
        check(one("SELECT COALESCE(NULL, NULL, 3)").equals(3L), "coalesce");
        check(one("SELECT CONCAT('a', 1, 'b')").equals("a1b"), "concat");
        check(one("SELECT CONCAT('a', NULL)") == null, "concat null");
        check(one("SELECT 'abc' = 'ABC'").equals(1L), "case insensitive compare");
        check(one("SELECT '10' = 10").equals(1L), "loose number compare");
        check(one("SELECT 7 / 2").toString().equals("3.5000"), "division");
        check(one("SELECT 7 DIV 2").equals(3L), "div");
        check(one("SELECT NULL = NULL") == null && one("SELECT NULL <=> NULL").equals(1L), "null-safe compare");
        check(one("SELECT CASE WHEN 1 THEN 'y' ELSE 'n' END").equals("y"), "case");
        check(one("SELECT SUBSTRING_INDEX('www.mysql.com', '.', -2)").equals("mysql.com"), "substring_index negative");
        check(one("SELECT SUBSTRING_INDEX('www.mysql.com', '.', 2)").equals("www.mysql"), "substring_index positive");
        check(one("SELECT LENGTH('ä')").equals(2L) && one("SELECT CHAR_LENGTH('ä')").equals(1L), "length is bytes");
        check(one("SELECT REPLACE('aXbX', 'X', '-')").equals("a-b-"), "replace");
        check(one("SELECT 'foo_bar' LIKE 'foo\\_%'").equals(1L) && one("SELECT 'fooxbar' LIKE 'foo\\_%'").equals(0L), "like escape");
        check(one("SELECT 'Hello' REGEXP '^h'").equals(1L), "regexp");
        check(one("SELECT CAST('12abc' AS UNSIGNED)").equals(12L), "cast");
        check(one("SELECT UNIX_TIMESTAMP('1970-01-02 00:00:00') > 0").equals(1L), "unix_timestamp");
        check(one("SELECT MD5('a')").equals("0cc175b9c0f1b6a831c399e269772661"), "md5");
        check(one("SELECT FIND_IN_SET('b','a,b,c')").equals(2L), "find_in_set");
        check(one("SELECT 1 FROM DUAL").equals(1L), "dual");

        // ----- big values: split across books in the same room
        String big = "x".repeat(40_000) + "ä\"\\";
        q("INSERT INTO wp_options (option_name, option_value, autoload) VALUES ('rewrite_rules', '" + big.replace("\\", "\\\\").replace("\"", "\\\"") + "', 'yes')");
        long partBooks = store.tables.get("wp_options").keySet().stream().filter(k -> MyEngine.isPart(k)).count();
        check(partBooks == 3, "40k row uses 3 part books, got " + partBooks);
        check(one("SELECT option_value FROM wp_options WHERE option_name='rewrite_rules'").equals(big), "big value round trip");
        q("UPDATE wp_options SET option_value = 'small' WHERE option_name = 'rewrite_rules'");
        check(store.tables.get("wp_options").keySet().stream().noneMatch(k -> MyEngine.isPart(k)), "parts removed when row shrinks");
        q("UPDATE wp_options SET option_value = REPEAT('y', 20000) WHERE option_name = 'rewrite_rules'");
        q("DELETE FROM wp_options WHERE option_name = 'rewrite_rules'");
        check(store.tables.get("wp_options").keySet().stream().noneMatch(k -> MyEngine.isPart(k)), "parts removed with row");

        // ----- updates with expressions, limits, deletes, joins
        q("UPDATE wp_posts SET comment_count = comment_count + 1 WHERE ID = 1");
        check(one("SELECT comment_count FROM wp_posts WHERE ID = 1").equals(1L), "update with expression");
        r = q("UPDATE wp_posts SET menu_order = 5 WHERE post_type = 'post' ORDER BY ID DESC LIMIT 1");
        check(r.affected == 1 && one("SELECT menu_order FROM wp_posts WHERE ID = 4").equals(5L), "update order by limit");
        check(err("UPDATE wp_options SET option_name = 'siteurl' WHERE option_name = 'blogname'") == 1062, "update keeps unique keys");
        r = q("DELETE a, b FROM wp_options a, wp_options b WHERE a.option_name LIKE '\\_transient\\_%' AND a.option_name = b.option_name");
        check(r.affected == 1 && one("SELECT COUNT(*) FROM wp_options WHERE option_name LIKE '\\_transient%'").equals(0L), "multi-table delete");
        q("DELETE FROM wp_term_relationships WHERE object_id = 4 AND term_taxonomy_id = 2");
        check(one("SELECT COUNT(*) FROM wp_term_relationships").equals(2L), "delete composite");

        // ----- DDL changes
        q("ALTER TABLE wp_posts ADD COLUMN guid varchar(255) NOT NULL default '' AFTER post_name, ADD KEY guid (guid(191))");
        check(one("SELECT guid FROM wp_posts WHERE ID = 1").equals(""), "added column default");
        q("ALTER TABLE wp_posts CHANGE COLUMN guid guid varchar(300) NOT NULL default ''");
        check(rows("DESCRIBE wp_posts guid").get(0).get(1).equals("varchar(300)"), "change column type");
        q("ALTER TABLE wp_posts DROP COLUMN guid");
        check(rows("DESCRIBE wp_posts").size() == 11, "drop column");
        q("CREATE TABLE tmp_x LIKE wp_term_relationships");
        q("INSERT INTO tmp_x SELECT * FROM wp_term_relationships");
        check(one("SELECT COUNT(*) FROM tmp_x").equals(2L), "insert select");
        q("TRUNCATE TABLE tmp_x");
        check(one("SELECT COUNT(*) FROM tmp_x").equals(0L), "truncate");
        q("DROP TABLE IF EXISTS tmp_x, does_not_exist");
        check(!store.tables.containsKey("tmp_x"), "drop removes room and schema book");
        check(err("SELECT * FROM nope") == 1146, "unknown table");
        check(err("SELECT nope FROM wp_posts") == 1054, "unknown column");
        check(err("SELEC 1") == 1064, "syntax error");
        check(err("CREATE TABLE this_table_name_is_way_too_long_for_a_book (a int)") == 1103, "book name limit");

        // ----- plain key-value tables (made with REST or /mcdb) stay usable
        store.createTable("players");
        store.apply("players", List.of(new Sql.Write("ada", "{\"level\":3}", null, true, false)));
        check(rows("SELECT `key`, value, version FROM players").equals(List.of(List.of("ada", "{\"level\":3}", 1L))), "kv table view");
        q("INSERT INTO players (`key`, value) VALUES ('bob', 'hi')");
        q("UPDATE players SET value = 'yo' WHERE `key` = 'bob'");
        check(one("SELECT value FROM players WHERE `key`='bob'").equals("yo"), "kv update");
        check(err("UPDATE players SET `key` = 'x' WHERE `key` = 'bob'") == 1235, "kv key immutable");

        // A fresh integrated listener reads the existing room books, not a separate SQL store.
        MyEngine original = eng;
        eng = new MyEngine(MyEngine.scoped(store, List.of("wp_posts", "wp_options")), "minecraft");
        check(rows("SHOW TABLES").equals(List.of(List.of("wp_options"), List.of("wp_posts"))), "scoped discovery");
        check(one("SELECT post_title FROM wp_posts WHERE ID=1").equals("Hello world!"), "reopen existing books");
        check(err("SELECT * FROM players") == 1146, "unlisted table hidden");
        check(err("CREATE TABLE unrelated (id int)") == 1044, "unlisted create blocked");
        check(err("DROP TABLE wp_posts") == 1235, "room deletion blocked");
        q("UPDATE wp_posts SET post_title='Reopened' WHERE ID=1");
        eng = original;
        check(one("SELECT post_title FROM wp_posts WHERE ID=1").equals("Reopened"), "same books after reopen");

        q("START TRANSACTION");
        q("CREATE TABLE bb_config (config_name varchar(255) PRIMARY KEY, config_value text)");
        check(ses.tx == null, "DDL ends transaction");
        q("COMMIT");
        q("START TRANSACTION");
        q("INSERT INTO bb_config VALUES ('x','one')");
        q("UPDATE bb_config SET config_value='two' WHERE config_name='x'");
        check(one("SELECT config_value FROM bb_config").equals("two"), "read pending changes");
        var other = new MyEngine.Session(2,"minecraft");
        check(eng.execute(other,"SELECT * FROM bb_config").rows.isEmpty(), "pending changes private");
        q("ROLLBACK");
        check(rows("SELECT * FROM bb_config").isEmpty(), "rollback");
        q("BEGIN"); q("INSERT INTO bb_config VALUES ('x','one')"); q("COMMIT");
        check(one("SELECT config_value FROM bb_config").equals("one"), "committed book");
        q("BEGIN"); q("DELETE FROM bb_config WHERE config_name='x'");
        eng.execute(other,"UPDATE bb_config SET config_value='new' WHERE config_name='x'");
        check(err("COMMIT") == 1213 && one("SELECT config_value FROM bb_config").equals("new"), "concurrent edit survives");
        check(err("START REPLICA") != 0, "reject unrelated START");
        // ----- protocol helpers
        check(Arrays.equals(MySqlServer.sha1("abc".getBytes()), HexFormat.of().parseHex("a9993e364706816aba3e25717850c26c9cd0d89d")), "sha1");

        System.out.println("MyEngineTest: " + checks + " checks passed");
    }
}
