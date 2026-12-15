package io.github.minecraftdb;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** HTTP transport. The supplied dispatcher owns thread confinement of the database. */
public final class RestApi implements AutoCloseable {
    public record Record(String key, String value, long version) {}
    public interface Database {
        List<String> tables();
        int createTable(String table);
        List<String> keys(String table);
        Record get(String table, String key);
        /** ifMatch: null unconditional, -1 must exist, n must equal current version. */
        Record put(String table, String key, String value, Long ifMatch, boolean ifNoneMatch);
        void delete(String table, String key, Long ifMatch);
    }
    public interface Dispatcher { Object call(Callable<Object> operation) throws Exception; }
    public static final class ApiException extends RuntimeException {
        final int status;
        final String code;
        public ApiException(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    }
    private static final Gson JSON = new Gson();
    private static final int MAX_BODY = 131072;
    private final HttpServer server;
    private final ThreadPoolExecutor workers;
    private final byte[] token;
    private final Database db;
    private final Dispatcher dispatcher;

    public RestApi(String host, int port, String key, Database db, Dispatcher dispatcher) throws IOException {
        if (key == null || key.length() < 32) throw new IllegalArgumentException("API key must contain at least 32 characters");
        this.token=key.getBytes(StandardCharsets.UTF_8); this.db=db; this.dispatcher=dispatcher;
        server=HttpServer.create(new InetSocketAddress(host,port),32);
        workers=new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32), r -> {
            Thread t=new Thread(r,"MinecraftDB-HTTP"); t.setDaemon(true); return t;
        },new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(workers);
        server.createContext("/",this::handle);
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }
    @Override public void close() { server.stop(0); workers.shutdownNow(); }

    private void handle(HttpExchange x) throws IOException {
        try {
            String auth=x.getRequestHeaders().getFirst("Authorization");
            if (auth==null || !auth.startsWith("Bearer ") || !MessageDigest.isEqual(token,auth.substring(7).getBytes(StandardCharsets.UTF_8))) {
                x.getResponseHeaders().set("WWW-Authenticate","Bearer");
                throw new ApiException(401,"unauthorized","A valid Bearer API key is required.");
            }
            String raw=x.getRequestURI().getRawPath();
            if (raw.length()>1024) throw new ApiException(400,"invalid_path","Path too long.");
            String[] p=raw.split("/",-1);
            String method=x.getRequestMethod();
            if (raw.equals("/api/v1/health")) { require(method,"GET",x); respond(x,200,Map.of("status","ok")); return; }
            if (raw.equals("/api/v1/tables")) { require(method,"GET",x); respond(x,200,dispatcher.call(() -> Map.of("tables",db.tables()))); return; }
            if (p.length==5 && p[1].equals("api") && p[2].equals("v1") && p[3].equals("tables")) {
                require(method,"POST",x);
                String t=name(p[4]);
                dispatcher.call(() -> db.createTable(t));
                respond(x,201,Map.of("table",t));
                return;
            }
            if (p.length<6 || !p[1].equals("api") || !p[2].equals("v1") || !p[3].equals("tables") || !p[5].equals("records") || p.length>7)
                throw new ApiException(404,"not_found","Unknown endpoint.");
            String table=name(p[4]);
            if (p.length==6) { require(method,"GET",x); respond(x,200,dispatcher.call(() -> Map.of("keys",db.keys(table)))); return; }
            String key=name(p[6]);
            switch(method) {
                case "GET" -> record(x,200,(Record)dispatcher.call(() -> db.get(table,key)));
                case "PUT" -> {
                    String type=x.getRequestHeaders().getFirst("Content-Type");
                    if (type==null || !type.split(";",2)[0].trim().equalsIgnoreCase("application/json"))
                        throw new ApiException(400,"invalid_json","Content-Type must be application/json.");
                    byte[] bytes=x.getRequestBody().readNBytes(MAX_BODY+1);
                    if (bytes.length>MAX_BODY) throw new ApiException(413,"body_too_large","Request body exceeds 128 KiB.");
                    String value;
                    try {
                        JsonElement parsed=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8));
                        if (!parsed.isJsonObject()) throw new IllegalArgumentException();
                        JsonObject body=parsed.getAsJsonObject();
                        JsonElement v=body.get("value");
                        if(body.size()!=1 || v==null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
                        value=v.getAsString();
                        BookCodec.encode(value);
                    } catch (RuntimeException e) { throw new ApiException(400,"invalid_value","Expected {\"value\":\"text\"}, within 100 book pages."); }
                    Long ifMatch=ifMatch(x);
                    boolean ifNoneMatch=ifNoneMatch(x);
                    record(x,200,(Record)dispatcher.call(() -> db.put(table,key,value,ifMatch,ifNoneMatch)));
                }
                case "DELETE" -> { Long ifMatch=ifMatch(x); dispatcher.call(() -> { db.delete(table,key,ifMatch); return null; }); x.sendResponseHeaders(204,-1); }
                default -> { x.getResponseHeaders().set("Allow","GET, PUT, DELETE"); throw new ApiException(405,"method_not_allowed","Use GET, PUT or DELETE."); }
            }
        } catch (ApiException e) { error(x,e.status,e.code,e.getMessage()); }
        catch (IllegalArgumentException e) { error(x,400,"invalid_request",e.getMessage()); }
        catch (Exception e) { error(x,503,"unavailable","Database unavailable. A timed-out write may already have completed; read before retrying."); }
        finally { x.close(); }
    }
    private static void record(HttpExchange x,int status,Record r) throws IOException {
        x.getResponseHeaders().set("ETag","\""+r.version()+"\"");
        respond(x,status,Map.of("key",r.key(),"value",r.value(),"version",r.version()));
    }
    private static Long ifMatch(HttpExchange x) {
        String h=x.getRequestHeaders().getFirst("If-Match");
        if (h==null) return null;
        h=h.trim();
        if (h.equals("*")) return -1L;
        if (h.startsWith("W/")) h=h.substring(2);
        if (h.length()>=2 && h.startsWith("\"") && h.endsWith("\"")) h=h.substring(1,h.length()-1);
        try { long v=Long.parseLong(h); if (v<1) throw new NumberFormatException(); return v; }
        catch (NumberFormatException e) { throw new ApiException(400,"invalid_precondition","If-Match must be an ETag like \"3\" or *."); }
    }
    private static boolean ifNoneMatch(HttpExchange x) {
        String h=x.getRequestHeaders().getFirst("If-None-Match");
        if (h==null) return false;
        if (h.trim().equals("*")) return true;
        throw new ApiException(400,"invalid_precondition","If-None-Match only supports *.");
    }
    private static String name(String raw) {
        try { return BookCodec.name(URLDecoder.decode(raw,StandardCharsets.UTF_8)); }
        catch (IllegalArgumentException e) { throw new ApiException(400,"invalid_name","Names must contain 1-24 letters, numbers, underscores or hyphens."); }
    }
    private static void require(String method,String allowed,HttpExchange x) {
        if(!method.equals(allowed)) { x.getResponseHeaders().set("Allow",allowed); throw new ApiException(405,"method_not_allowed","Use "+allowed+"."); }
    }
    private static void error(HttpExchange x,int status,String code,String message) throws IOException { respond(x,status,Map.of("error",Map.of("code",code,"message",message))); }
    private static void respond(HttpExchange x,int status,Object value) throws IOException {
        byte[] body=JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.getResponseHeaders().set("X-Content-Type-Options","nosniff");
        x.sendResponseHeaders(status,body.length);
        x.getResponseBody().write(body);
    }
}
