package io.github.minecraftdb;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.net.ssl.*;

/** One opt-in listener per application. Only this profile's newly allocated rooms are mapped. */
final class RemoteAccess implements MyEngine.Store {
    private final MyEngine.Store books;
    private final Path dir;
    private final Properties profile = new Properties();
    private final Properties rooms = new Properties();

    static Path directory(Path root, String app) {
        if (!app.matches("[a-z][a-z0-9_]{0,19}")) throw new IllegalArgumentException("Use a lowercase app name (1-20 characters)");
        return root.resolve(app);
    }

    static void setup(Path dir, String host, int port, String source) throws Exception {
        if (port < 1024 || port > 65535 || !host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}"))
            throw new IllegalArgumentException("Specify a DNS name or IPv4 address and port 1024-65535");
        address(source);
        Files.createDirectories(dir.getParent());
        if (Files.getFileStore(dir.getParent()).supportsFileAttributeView("posix"))
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else Files.createDirectory(dir);
        String app = dir.getFileName().toString();
        Properties p = new Properties();
        p.setProperty("host", host); p.setProperty("port", Integer.toString(port));
        p.setProperty("database", app); p.setProperty("user", app); p.setProperty("source", source);
        p.setProperty("password", secret()); p.setProperty("tls", "VERIFY_IDENTITY");
        String key = secret();
        String san = host.matches("[0-9.]+") ? "ip:" + address(host).getHostAddress() : "dns:" + host;
        keytool(dir, key, "-genkeypair", "-keyalg", "RSA", "-keysize", "3072", "-validity", "365", "-dname", "CN=" + host, "-ext", "SAN=" + san, "-ext", "EKU=serverAuth");
        keytool(dir, key, "-exportcert", "-rfc", "-file", "server.pem");
        Files.writeString(dir.resolve("store.pass"), key, StandardOpenOption.CREATE_NEW);
        try (var out = Files.newOutputStream(dir.resolve("connection.properties"), StandardOpenOption.CREATE_NEW)) {
            p.store(out, "Private MySQL connection. Trust server.pem on the client. Never share store.pass or server.p12.");
        }
        Files.createFile(dir.resolve("enabled"));
    }

    static InetAddress address(String ip) throws UnknownHostException {
        if (!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IllegalArgumentException("One client IPv4 address required");
        return InetAddress.getByName(ip);
    }
    private static String secret() {
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private static void keytool(Path dir, String key, String... args) throws Exception {
        String exe = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", exe).toString(),
                "-keystore", "server.p12", "-storetype", "PKCS12", "-storepass:env", "MCDB_STORE", "-alias", "server", "-noprompt"));
        cmd.addAll(List.of(args));
        var pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("MCDB_STORE", key);
        Process proc = pb.start();
        try {
            if (!proc.waitFor(40, TimeUnit.SECONDS) || proc.exitValue() != 0) throw new IOException("JDK keytool failed");
        } finally { if (proc.isAlive()) proc.destroyForcibly(); }
    }

    RemoteAccess(Path dir, MyEngine.Store books) throws IOException {
        this.dir = dir; this.books = books;
        try (var in = Files.newInputStream(dir.resolve("connection.properties"))) { profile.load(in); }
        Path map = dir.resolve("rooms.properties");
        if (Files.exists(map)) try (var in = Files.newInputStream(map)) { rooms.load(in); }
    }
    MySqlServer open(Logger log) throws Exception {
        char[] pass = Files.readString(dir.resolve("store.pass")).trim().toCharArray();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(dir.resolve("server.p12"))) { ks.load(in, pass); }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(ks, pass);
        SSLContext tls = SSLContext.getInstance("TLS"); tls.init(km.getKeyManagers(), null, null);
        return new MySqlServer("0.0.0.0", Integer.parseInt(profile.getProperty("port")), profile.getProperty("user"),
                profile.getProperty("password"), new MyEngine(this, profile.getProperty("database")), log, false, tls, address(profile.getProperty("source")));
    }
    public synchronized List<String> tables() { return rooms.stringPropertyNames().stream().sorted().toList(); }
    public String validateName(String table) {
        if (!table.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException();
        return table;
    }
    public synchronized void createTable(String table) {
        validateName(table);
        if (rooms.containsKey(table)) throw new IllegalStateException("Already mapped");
        String physical = table.substring(0, Math.min(11, table.length())) + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        books.createTable(physical);
        rooms.setProperty(table, physical);
        try {
            Path tmp = Files.createTempFile(dir, "rooms", ".tmp");
            try (var out = Files.newOutputStream(tmp)) { rooms.store(out, "Logical table to Minecraft room"); }
            Files.move(tmp, dir.resolve("rooms.properties"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { rooms.remove(table); throw new UncheckedIOException(e); }
    }
    public void dropTable(String table) { throw new MyAst.MyError(1235, "42000", "DROP TABLE disabled"); }
    private synchronized String room(String table) { return BookCodec.name(rooms.getProperty(table)); }
    public List<RestApi.Record> rows(String table) { return books.rows(room(table)); }
    public void apply(String table, List<Sql.Write> writes) { books.apply(room(table), writes); }
}
