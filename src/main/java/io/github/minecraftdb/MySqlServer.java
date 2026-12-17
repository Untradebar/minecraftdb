package io.github.minecraftdb;

import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/** MySQL client/server protocol (text protocol, mysql_native_password) in front of {@link MyEngine}. */
final class MySqlServer implements AutoCloseable {
    private static final int CLIENT_LONG_PASSWORD = 1, CLIENT_FOUND_ROWS = 2, CLIENT_LONG_FLAG = 4, CLIENT_CONNECT_WITH_DB = 8,
            CLIENT_PROTOCOL_41 = 0x200, CLIENT_TRANSACTIONS = 0x2000, CLIENT_SECURE_CONNECTION = 0x8000, CLIENT_MULTI_RESULTS = 0x20000,
            CLIENT_PLUGIN_AUTH = 0x80000, CLIENT_CONNECT_ATTRS = 0x100000, CLIENT_PLUGIN_AUTH_LENENC = 0x200000, CLIENT_SSL = 0x800;
    private static final int SERVER_CAPS = CLIENT_LONG_PASSWORD | CLIENT_FOUND_ROWS | CLIENT_LONG_FLAG | CLIENT_CONNECT_WITH_DB | CLIENT_PROTOCOL_41
            | CLIENT_TRANSACTIONS | CLIENT_SECURE_CONNECTION | CLIENT_MULTI_RESULTS | CLIENT_PLUGIN_AUTH | CLIENT_CONNECT_ATTRS | CLIENT_PLUGIN_AUTH_LENENC;
    private static final int STATUS_AUTOCOMMIT = 2;
    private static final int UTF8MB4 = 255, BINARY = 63;
    static final int MAX_CONNECTIONS = 32;

    private final ServerSocket server;
    private final MyEngine engine;
    private final String user;
    private final byte[] passwordSha1Sha1;
    private final Logger log;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final AtomicLong ids = new AtomicLong();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;
    private final boolean logQueries;
    private final javax.net.ssl.SSLContext tls;
    private final InetAddress client;

    MySqlServer(String host, int port, String user, String password, MyEngine engine, Logger log, boolean logQueries) throws IOException {
        this(host, port, user, password, engine, log, logQueries, null, null);
    }

    MySqlServer(String host, int port, String user, String password, MyEngine engine, Logger log, boolean logQueries,
                javax.net.ssl.SSLContext tls, InetAddress client) throws IOException {
        this.tls = tls;
        this.client = client;
        if (password == null || password.length() < 12) throw new IllegalArgumentException("mysql.password must have at least 12 characters");
        this.engine = engine; this.user = user; this.log = log; this.logQueries = logQueries;
        this.passwordSha1Sha1 = sha1(sha1(password.getBytes(StandardCharsets.UTF_8)));
        InetAddress addr = InetAddress.getByName(host);
        if (!addr.isLoopbackAddress() && (tls == null || client == null)) throw new IllegalArgumentException("Remote MySQL requires TLS and a client address");
        if (client == null) {
            server = new ServerSocket(port, 50, addr);
        } else {
            // Profiles allow a single IPv4 source. A dual-stack wildcard would accept
            // IPv6 localhost, then reject it before clients could fall back to IPv4.
            var channel = java.nio.channels.ServerSocketChannel.open(StandardProtocolFamily.INET);
            try {
                channel.bind(new InetSocketAddress(addr, port), 50);
                server = channel.socket();
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
        }
    }

    int port() { return server.getLocalPort(); }

    void start() {
        Thread t = Thread.ofPlatform().daemon().name("MinecraftDB-MySQL-accept").start(() -> {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    if (closed || client != null && !client.equals(s.getInetAddress())) { s.close(); continue; }
                    if (open.size() >= MAX_CONNECTIONS) {
                        try (s) { Conn c = new Conn(s, 0); c.error(1040, "08004", "Too many connections"); } catch (IOException ignored) {}
                        continue;
                    }
                    open.add(s);
                    pool.submit(() -> {
                        try { new Conn(s, ids.incrementAndGet()).run(); }
                        catch (IOException ignored) {}
                        finally { open.remove(s); try { s.close(); } catch (IOException ignored) {} }
                    });
                } catch (IOException e) { if (!closed) log.warning("MySQL accept failed: " + e.getMessage()); }
            }
        });
    }

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) {}
        for (Socket s : open) try { s.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    static byte[] sha1(byte[]... parts) {
        try { MessageDigest md = MessageDigest.getInstance("SHA-1"); for (byte[] p : parts) md.update(p); return md.digest(); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** One client connection. */
    final class Conn {
        final Socket socket; InputStream in; OutputStream out; final long id;
        int seq; int clientCaps;
        final MyEngine.Session ses;

        Conn(Socket s, long id) throws IOException {
            this.socket = s; this.id = id;
            s.setTcpNoDelay(true);
            s.setSoTimeout(10000);
            in = s.getInputStream();
            out = new BufferedOutputStream(s.getOutputStream(), 65536);
            ses = new MyEngine.Session(id, engine.database);
        }

        void run() {
            try {
                if (!handshake()) return;
                socket.setSoTimeout(300000);
                while (true) {
                    byte[] p = readPacket();
                    if (p == null || p.length == 0) return;
                    int cmd = p[0] & 0xff;
                    switch (cmd) {
                        case 0x01 -> { return; } // COM_QUIT
                        case 0x0e -> ok(0, 0, null); // COM_PING
                        case 0x02 -> { if (engine.database.equals(new String(p, 1, p.length - 1, StandardCharsets.UTF_8))) ok(0, 0, null); else error(1049, "42000", "Unknown database"); } // COM_INIT_DB
                        case 0x03 -> query(new String(p, 1, p.length - 1, StandardCharsets.UTF_8));
                        case 0x04 -> fieldList(p);
                        case 0x09 -> { seq = 1; writePacket(("Uptime: " + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + "  Threads: " + open.size()).getBytes(StandardCharsets.UTF_8)); out.flush(); }
                        case 0x1f -> { ses.tx = null; ses.userVars.clear(); ses.sysVars.clear(); ok(0, 0, null); } // COM_RESET_CONNECTION
                        case 0x1b -> { seq = 1; eof(); out.flush(); } // COM_SET_OPTION
                        case 0x16 -> error(1295, "HY000", "Prepared statements are not supported by MinecraftDB; use the text protocol");
                        default -> error(1047, "08S01", "Unknown command " + cmd);
                    }
                }
            } catch (IOException e) {
                // client went away
            } catch (RuntimeException e) {
                log.warning("MySQL connection " + id + " failed: " + e);
            }
        }

        boolean handshake() throws IOException {
            byte[] salt = new byte[20];
            for (int i = 0; i < salt.length; i++) salt[i] = (byte) (33 + random.nextInt(94)); // printable, no NUL
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(10);
            b.write(MyEngine.VERSION.getBytes(StandardCharsets.US_ASCII)); b.write(0);
            int4(b, (int) id);
            b.write(salt, 0, 8); b.write(0);
            int2(b, (SERVER_CAPS | (tls == null ? 0 : CLIENT_SSL)) & 0xffff);
            b.write(UTF8MB4);
            int2(b, STATUS_AUTOCOMMIT);
            int2(b, SERVER_CAPS >>> 16);
            b.write(21);
            b.write(new byte[10]);
            b.write(salt, 8, 12); b.write(0);
            b.write("mysql_native_password".getBytes(StandardCharsets.US_ASCII)); b.write(0);
            seq = 0;
            writePacket(b.toByteArray()); out.flush();

            byte[] r = readPacket();
            if (r == null) return false;
            if (tls != null) {
                if (r.length != 32 || (new Reader(r).int4() & CLIENT_SSL) == 0) {
                    error(3159, "HY000", "TLS required"); return false;
                }
                var secure = (javax.net.ssl.SSLSocket) tls.getSocketFactory().createSocket(socket,
                        socket.getInetAddress().getHostAddress(), socket.getPort(), true);
                secure.setUseClientMode(false);
                secure.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                secure.startHandshake();
                in = secure.getInputStream(); out = new BufferedOutputStream(secure.getOutputStream(), 65536);
                r = readPacket();
                if (r == null || r.length <= 32) return false;
            }
            in = new BufferedInputStream(in);
            Reader rd = new Reader(r);
            clientCaps = rd.int4();
            if ((clientCaps & CLIENT_PROTOCOL_41) == 0) { error(1251, "08004", "Client does not support protocol 4.1"); return false; }
            rd.int4(); rd.int1(); rd.skip(23);
            if (r.length == 32 && (clientCaps & CLIENT_SSL) != 0) { error(1251, "08004", "SSL is not supported; connect without SSL (e.g. ssl-mode=DISABLED) or use an SSH tunnel"); return false; }
            String name = rd.cstr();
            byte[] auth;
            if ((clientCaps & CLIENT_PLUGIN_AUTH_LENENC) != 0) auth = rd.bytes((int) rd.lenenc());
            else if ((clientCaps & CLIENT_SECURE_CONNECTION) != 0) auth = rd.bytes(rd.int1());
            else auth = rd.cstr().getBytes(StandardCharsets.ISO_8859_1);
            if ((clientCaps & CLIENT_CONNECT_WITH_DB) != 0 && rd.remaining() > 0) { String db = rd.cstr(); if (!db.isEmpty()) ses.db = db; }
            String plugin = "mysql_native_password";
            if ((clientCaps & CLIENT_PLUGIN_AUTH) != 0 && rd.remaining() > 0) plugin = rd.cstr();
            if (!plugin.equals("mysql_native_password")) {
                ByteArrayOutputStream sw = new ByteArrayOutputStream();
                sw.write(0xfe); sw.write("mysql_native_password".getBytes(StandardCharsets.US_ASCII)); sw.write(0); sw.write(salt); sw.write(0);
                writePacket(sw.toByteArray()); out.flush();
                auth = readPacket();
                if (auth == null) return false;
            }
            if (!name.equals(user) || !checkNative(salt, auth)) {
                error(1045, "28000", "Access denied for user '" + name + "' (using password: " + (auth.length > 0 ? "YES" : "NO") + ")");
                return false;
            }
            if (!engine.database.equals(ses.db)) { error(1049, "42000", "Unknown database"); return false; }
            ok(0, 0, null);
            return true;
        }

        boolean checkNative(byte[] salt, byte[] scramble) {
            if (scramble.length != 20) return false;
            // scramble = SHA1(pw) XOR SHA1(salt + SHA1(SHA1(pw)))  ->  SHA1(scramble XOR SHA1(salt + stored)) == stored
            byte[] mask = sha1(salt, passwordSha1Sha1);
            byte[] candidate = new byte[20];
            for (int i = 0; i < 20; i++) candidate[i] = (byte) (scramble[i] ^ mask[i]);
            return MessageDigest.isEqual(sha1(candidate), passwordSha1Sha1);
        }

        void query(String sql) throws IOException {
            long t0 = System.nanoTime();
            MyEngine.Result r;
            try { r = engine.execute(ses, sql); }
            catch (MyAst.MyError e) { log(sql, t0, "ERR " + e.code + " " + e.getMessage()); error(e.code, e.state, e.getMessage()); return; }
            catch (RestApi.ApiException e) { MyAst.MyError m = MyEngine.storeError(e); log(sql, t0, "ERR " + m.code + " " + m.getMessage()); error(m.code, m.state, m.getMessage()); return; }
            catch (RuntimeException e) {
                Throwable c = e.getCause();
                if (c instanceof TimeoutException) { error(1205, "HY000", "Lock wait timeout exceeded; the Minecraft server did not answer in time"); return; }
                log.warning("MySQL query failed: " + e.getClass().getSimpleName());
                error(1105, "HY000", "MinecraftDB internal error: " + e.getClass().getSimpleName());
                return;
            }
            log(sql, t0, r.isQuery() ? r.rows.size() + " rows" : "OK " + r.affected);
            if (r.isQuery()) resultSet(r);
            else { if (r.insertId != 0) ses.lastInsertId = r.insertId; ok(r.affected, r.insertId, r.info); }
        }
        private void log(String sql, long t0, String outcome) {
            if (logQueries) log.info("[mysql " + id + "] " + (System.nanoTime() - t0) / 1_000_000 + " ms " + outcome.split(" ")[0]);
        }

        void fieldList(byte[] p) throws IOException {
            int end = 1; while (end < p.length && p[end] != 0) end++;
            String table = new String(p, 1, end - 1, StandardCharsets.UTF_8);
            seq = 1;
            try {
                MyEngine.Schema s = engine.schema(table);
                for (MyEngine.ColumnInfo c : s.columns) writePacket(columnDef(new MyEngine.Column(c.name, s.table, s.table, c.name, c.type), null));
                eof(); out.flush();
            } catch (MyAst.MyError e) { error(e.code, e.state, e.getMessage()); }
        }

        void resultSet(MyEngine.Result r) throws IOException {
            seq = 1;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            lenenc(b, r.columns.size());
            writePacket(b.toByteArray());
            for (int i = 0; i < r.columns.size(); i++) {
                Object sample = null;
                for (Object[] row : r.rows) if (row[i] != null) { sample = row[i]; break; }
                writePacket(columnDef(r.columns.get(i), sample));
            }
            eof();
            for (Object[] row : r.rows) {
                ByteArrayOutputStream rb = new ByteArrayOutputStream();
                for (Object v : row) {
                    if (v == null) rb.write(0xfb);
                    else { byte[] s = MyValues.str(v).getBytes(StandardCharsets.UTF_8); lenenc(rb, s.length); rb.write(s); }
                }
                writePacket(rb.toByteArray());
            }
            eof();
            out.flush();
        }

        byte[] columnDef(MyEngine.Column c, Object sample) throws IOException {
            int type; int charset = UTF8MB4; long length = 1020; int flags = 0; int decimals = 0;
            String t = c.type() == null ? null : c.type().toLowerCase(Locale.ROOT);
            String base = t == null ? null : t.replaceAll("[ (].*$", "");
            if (base != null) {
                switch (base) {
                    case "tinyint", "bool", "boolean" -> { type = 1; length = 4; }
                    case "smallint" -> { type = 2; length = 6; }
                    case "mediumint" -> { type = 9; length = 9; }
                    case "int", "integer" -> { type = 3; length = 11; }
                    case "bigint", "serial" -> { type = 8; length = 20; }
                    case "decimal", "numeric" -> { type = 246; length = 65; decimals = 2; }
                    case "float" -> { type = 4; length = 12; decimals = 31; }
                    case "double", "real" -> { type = 5; length = 22; decimals = 31; }
                    case "date" -> { type = 10; length = 10; }
                    case "datetime" -> { type = 12; length = 19; }
                    case "timestamp" -> { type = 7; length = 19; }
                    case "time" -> { type = 11; length = 10; }
                    case "year" -> { type = 13; length = 4; }
                    case "char" -> { type = 254; }
                    case "tinytext", "text", "mediumtext", "longtext", "json" -> { type = 252; length = base.equals("tinytext") ? 1020 : base.equals("text") ? 262140 : base.equals("mediumtext") ? 67108860 : 4294967295L; flags |= 16; }
                    case "tinyblob", "blob", "mediumblob", "longblob" -> { type = 252; charset = BINARY; flags |= 16 | 128; length = 65535; }
                    case "enum" -> { type = 254; flags |= 256; }
                    case "set" -> { type = 254; flags |= 2048; }
                    default -> type = 253;
                }
                if (type < 15 || type == 246) { charset = BINARY; flags |= 32768; if (t.contains("unsigned")) flags |= 32; }
            } else if (sample instanceof Long) { type = 8; charset = BINARY; length = 21; flags |= 32768 | 128; }
            else if (sample instanceof BigDecimal d) { type = 246; charset = BINARY; length = 67; decimals = Math.max(0, Math.min(30, d.scale())); flags |= 32768 | 128; }
            else if (sample instanceof Double) { type = 5; charset = BINARY; length = 23; decimals = 31; flags |= 32768 | 128; }
            else type = 253;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            lenstr(b, "def"); lenstr(b, c.table() == null || c.table().isEmpty() ? "" : ses.db == null ? engine.database : ses.db);
            lenstr(b, c.table() == null ? "" : c.table()); lenstr(b, c.orgTable() == null ? "" : c.orgTable());
            lenstr(b, c.name()); lenstr(b, c.orgName() == null ? "" : c.orgName());
            b.write(0x0c); int2(b, charset); int4(b, (int) Math.min(length, 0xffffffffL)); b.write(type); int2(b, flags); b.write(decimals); int2(b, 0);
            return b.toByteArray();
        }

        void ok(long affected, long insertId, String info) throws IOException {
            if (seq == 0) seq = 1;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0); lenenc(b, affected); lenenc(b, insertId); int2(b, STATUS_AUTOCOMMIT | (ses.tx == null ? 0 : 1)); int2(b, 0);
            // Omit optional OK text: mysqlnd may interpret it as a length-encoded field.
            writePacket(b.toByteArray()); out.flush();
        }
        void eof() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0xfe); int2(b, 0); int2(b, STATUS_AUTOCOMMIT | (ses.tx == null ? 0 : 1));
            writePacket(b.toByteArray());
        }
        void error(int code, String state, String msg) throws IOException {
            if (seq == 0) seq = 1;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0xff); int2(b, code); b.write('#'); b.write(state.getBytes(StandardCharsets.US_ASCII)); b.write(msg.getBytes(StandardCharsets.UTF_8));
            writePacket(b.toByteArray()); out.flush();
        }

        byte[] readPacket() throws IOException {
            ByteArrayOutputStream all = null;
            while (true) {
                int a = in.read(), b2 = in.read(), c = in.read(), s = in.read();
                if (a < 0 || b2 < 0 || c < 0 || s < 0) return null;
                int len = a | (b2 << 8) | (c << 16);
                if (len > 4 * 1024 * 1024) throw new IOException("packet too large");
                byte[] p = in.readNBytes(len);
                if (p.length < len) return null;
                seq = (s + 1) & 0xff;
                if (len < 0xffffff && all == null) return p;
                if (all == null) all = new ByteArrayOutputStream();
                all.write(p);
                if (len < 0xffffff) return all.toByteArray();
            }
        }
        void writePacket(byte[] p) throws IOException {
            int off = 0;
            while (true) {
                int len = Math.min(0xffffff, p.length - off);
                out.write(len & 0xff); out.write((len >> 8) & 0xff); out.write((len >> 16) & 0xff); out.write(seq & 0xff);
                seq = (seq + 1) & 0xff;
                out.write(p, off, len);
                off += len;
                if (len < 0xffffff) return;
            }
        }
    }

    // ------------------------------------------------------------------ encoding helpers

    static void int2(ByteArrayOutputStream b, int v) { b.write(v & 0xff); b.write((v >> 8) & 0xff); }
    static void int4(ByteArrayOutputStream b, int v) { int2(b, v & 0xffff); int2(b, (v >>> 16) & 0xffff); }
    static void lenenc(ByteArrayOutputStream b, long v) {
        if (v < 251) b.write((int) v);
        else if (v < 0x10000) { b.write(0xfc); int2(b, (int) v); }
        else if (v < 0x1000000) { b.write(0xfd); b.write((int) (v & 0xff)); b.write((int) ((v >> 8) & 0xff)); b.write((int) ((v >> 16) & 0xff)); }
        else { b.write(0xfe); for (int i = 0; i < 8; i++) b.write((int) ((v >> (8 * i)) & 0xff)); }
    }
    static void lenstr(ByteArrayOutputStream b, String s) { byte[] x = s.getBytes(StandardCharsets.UTF_8); lenenc(b, x.length); b.write(x, 0, x.length); }
    static String abbreviate(String s) { s = s.replaceAll("\\s+", " "); return s.length() > 300 ? s.substring(0, 300) + "…" : s; }

    static final class Reader {
        final byte[] p; int i;
        Reader(byte[] p) { this.p = p; }
        int remaining() { return p.length - i; }
        int int1() { return i < p.length ? p[i++] & 0xff : 0; }
        int int2() { return int1() | (int1() << 8); }
        int int4() { return int2() | (int2() << 16); }
        void skip(int n) { i = Math.min(p.length, i + n); }
        long lenenc() {
            int f = int1();
            if (f < 251) return f;
            if (f == 0xfc) return int2();
            if (f == 0xfd) return int1() | (int1() << 8) | ((long) int1() << 16);
            long v = 0; for (int k = 0; k < 8; k++) v |= (long) int1() << (8 * k); return v;
        }
        byte[] bytes(int n) { n = Math.max(0, Math.min(n, p.length - i)); byte[] o = Arrays.copyOfRange(p, i, i + n); i += n; return o; }
        String cstr() { int s = i; while (i < p.length && p[i] != 0) i++; String r = new String(p, s, i - s, StandardCharsets.UTF_8); if (i < p.length) i++; return r; }
    }
}
