package io.github.minecraftdb;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** HTTP transport. The supplied dispatcher owns thread confinement of the database. */
public final class RestApi implements AutoCloseable {
    public record Record(String key, String value, long version, String etag) {
        /** Legacy convenience: ETag derived from the version. */
        public Record(String key, String value, long version) { this(key, value, version, String.valueOf(version)); }
    }
    public interface Database {
        List<String> tables();
        int createTable(String table);
        List<String> keys(String table);
        /** Records for the given keys, in request order. Keys that no longer exist are skipped. Called on the world thread in small batches. */
        List<Record> records(String table, List<String> keys);
        Record get(String table, String key);
        /** ifMatch: null unconditional, "*" must exist, otherwise must equal the current opaque ETag. */
        Record put(String table, String key, String value, String ifMatch, boolean ifNoneMatch);
        void delete(String table, String key, String ifMatch);
        /** Removes a table, its barrels and (in the library) its room. force=false refuses non-empty tables with 409 table_not_empty. */
        void deleteTable(String table, boolean force);
        /** table == null: all tables. */
        Map<String, Object> stats(String table);
        Map<String, Object> check();
        /** Validated records. apply=false only previews. */
        Map<String, Object> importRecords(String table, LinkedHashMap<String, String> records, boolean apply, boolean overwrite);
        /** Import job status by id. 404 job_not_found when unknown. */
        Map<String, Object> job(String id);
    }
    public interface Dispatcher { Object call(Callable<Object> operation) throws Exception; }
    public static final class ApiException extends RuntimeException {
        final int status;
        final String code;
        public ApiException(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    }
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final int MAX_BODY = 131072;
    /** Keys per world-thread call when search/export read values. Filtering and paging run on the HTTP worker. */
    static final int FETCH_BATCH = 128;
    static final int MAX_IMPORT_BODY = 16 * 1024 * 1024;
    static final int MAX_IMPORT_RECORDS = 5000;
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

    @SuppressWarnings("unchecked")
    private void handle(HttpExchange x) throws IOException {
        try {
            String auth=x.getRequestHeaders().getFirst("Authorization");
            if (auth==null || !auth.startsWith("Bearer ") || !MessageDigest.isEqual(token,auth.substring(7).getBytes(StandardCharsets.UTF_8))) {
                x.getResponseHeaders().set("WWW-Authenticate","Bearer");
                throw new ApiException(401,"unauthorized","A valid Bearer API key is required.");
            }
            String raw=x.getRequestURI().getRawPath();
            if (raw.length()>1024) throw new ApiException(400,"invalid_path","Path too long.");
            if (!raw.startsWith("/api/v1/")) throw new ApiException(404,"not_found","Unknown endpoint.");
            String[] p=raw.substring("/api/v1/".length()).split("/",-1);
            String method=x.getRequestMethod();
            Map<String,String> query=query(x.getRequestURI().getRawQuery());

            // ---- global routes ----
            if (p.length==1) {
                switch (p[0]) {
                    case "health" -> { require(method,"GET",x); respond(x,200,Map.of("status","ok")); return; }
                    case "tables" -> { require(method,"GET",x); respond(x,200,dispatcher.call(() -> Map.of("tables",db.tables()))); return; }
                    case "stats" -> { require(method,"GET",x); respond(x,200,dispatcher.call(() -> db.stats(null))); return; }
                    case "check" -> { require(method,"GET",x); respond(x,200,dispatcher.call(db::check)); return; }
                    case "sql" -> { require(method,"POST",x); respond(x,200,sql(body(x,Sql.MAX_SQL*4+1024))); return; }
                    default -> throw new ApiException(404,"not_found","Unknown endpoint.");
                }
            }
            if (p[0].equals("jobs") && p.length==2) {
                require(method,"GET",x);
                String id=p[1];
                if (!id.matches("[a-f0-9]{1,64}")) throw new ApiException(404,"job_not_found","Unknown or expired job.");
                respond(x,200,dispatcher.call(() -> db.job(id)));
                return;
            }
            if (!p[0].equals("tables") || p.length<2) throw new ApiException(404,"not_found","Unknown endpoint.");
            String table=name(p[1]);
            if (p.length==2) {
                switch (method) {
                    case "POST" -> {
                        if (!query.isEmpty()) throw new ApiException(400,"invalid_query","Create takes no parameters.");
                        dispatcher.call(() -> db.createTable(table));
                        respond(x,201,Map.of("table",table));
                    }
                    case "DELETE" -> {
                        for (String k:query.keySet()) if (!k.equals("force")) throw new ApiException(400,"invalid_query","Unknown parameter: "+k+". Use force.");
                        boolean force=flag(query,"force");
                        dispatcher.call(() -> { db.deleteTable(table,force); return null; });
                        x.sendResponseHeaders(204,-1);
                    }
                    default -> { x.getResponseHeaders().set("Allow","POST, DELETE"); throw new ApiException(405,"method_not_allowed","Use POST or DELETE."); }
                }
                return;
            }
            if (p.length==3) {
                switch (p[2]) {
                    case "records" -> { require(method,"GET",x); respond(x,200,dispatcher.call(() -> Map.of("keys",db.keys(table)))); }
                    case "stats" -> { require(method,"GET",x); respond(x,200,dispatcher.call(() -> db.stats(table))); }
                    case "search" -> {
                        require(method,"GET",x);
                        Search s=Search.of(query);
                        List<String> keys=new ArrayList<>((List<String>)dispatcher.call(() -> db.keys(table)));
                        respond(x,200,s.run(keys,batch -> fetch(table,batch)));
                    }
                    case "export" -> {
                        require(method,"GET",x);
                        List<String> keys=new ArrayList<>((List<String>)dispatcher.call(() -> db.keys(table)));
                        Collections.sort(keys);
                        List<Map<String,Object>> out=new ArrayList<>();
                        for (Record r:fetch(table,keys)) out.add(recordMap(r));
                        Map<String,Object> body=new LinkedHashMap<>();
                        body.put("format","minecraftdb-export"); body.put("version",1); body.put("table",table);
                        body.put("exported_at",Instant.now().toString()); body.put("count",out.size()); body.put("records",out);
                        x.getResponseHeaders().set("Content-Disposition","attachment; filename=\""+table+".minecraftdb.json\"");
                        respond(x,200,body);
                    }
                    case "import" -> {
                        require(method,"POST",x);
                        boolean apply=flag(query,"apply"), overwrite=flag(query,"overwrite");
                        for (String k:query.keySet()) if (!k.equals("apply") && !k.equals("overwrite"))
                            throw new ApiException(400,"invalid_query","Unknown import parameter: "+k+". Use apply, overwrite.");
                        LinkedHashMap<String,String> records=parseImport(body(x,MAX_IMPORT_BODY));
                        Map<String,Object> result=(Map<String,Object>)dispatcher.call(() -> db.importRecords(table,records,apply,overwrite));
                        if (result.containsKey("job_id")) x.getResponseHeaders().set("Location","/api/v1/jobs/"+result.get("job_id"));
                        respond(x,result.containsKey("job_id")?202:200,result);
                    }
                    default -> throw new ApiException(404,"not_found","Unknown endpoint.");
                }
                return;
            }
            if (p.length!=4 || !p[2].equals("records")) throw new ApiException(404,"not_found","Unknown endpoint.");
            String key=name(p[3]);
            switch(method) {
                case "GET" -> record(x,200,(Record)dispatcher.call(() -> db.get(table,key)));
                case "PUT" -> {
                    String value;
                    try {
                        JsonElement parsed=JsonParser.parseString(new String(body(x,MAX_BODY),StandardCharsets.UTF_8));
                        if (!parsed.isJsonObject()) throw new IllegalArgumentException();
                        JsonObject body=parsed.getAsJsonObject();
                        JsonElement v=body.get("value");
                        if(body.size()!=1 || v==null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
                        value=v.getAsString();
                        BookCodec.encode(value);
                    } catch (ApiException e) { throw e; }
                    catch (RuntimeException e) { throw new ApiException(400,"invalid_value","Expected {\"value\":\"text\"}, within 100 book pages."); }
                    String ifMatch=ifMatch(x);
                    boolean ifNoneMatch=ifNoneMatch(x);
                    record(x,200,(Record)dispatcher.call(() -> db.put(table,key,value,ifMatch,ifNoneMatch)));
                }
                case "DELETE" -> { String ifMatch=ifMatch(x); dispatcher.call(() -> { db.delete(table,key,ifMatch); return null; }); x.sendResponseHeaders(204,-1); }
                default -> { x.getResponseHeaders().set("Allow","GET, PUT, DELETE"); throw new ApiException(405,"method_not_allowed","Use GET, PUT or DELETE."); }
            }
        } catch (ApiException e) { error(x,e.status,e.code,e.getMessage()); }
        catch (IllegalArgumentException e) { error(x,400,"invalid_request",e.getMessage()); }
        catch (Exception e) { error(x,503,"unavailable","Database unavailable. A timed-out write may already have completed; read before retrying."); }
        finally { x.close(); }
    }

    /** POST /sql {"sql":"..."}: one SELECT, INSERT, UPDATE, DELETE or SHOW TABLES. Reads are batched world-thread calls, evaluation runs on the HTTP worker. */
    @SuppressWarnings("unchecked")
    private Map<String,Object> sql(byte[] bytes) throws Exception {
        String text;
        try {
            JsonObject o=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement s=o.get("sql");
            if (o.size()!=1 || s==null || !s.isJsonPrimitive() || !s.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
            text=s.getAsString();
        } catch (RuntimeException e) { throw new ApiException(400,"invalid_json","Expected {\"sql\":\"SELECT ...\"}."); }
        try {
            long started=System.nanoTime();
            Sql.Statement st=Sql.parse(text);
            Map<String,Object> out;
            if (st.showTables()) out=st.tables((List<String>)dispatcher.call(db::tables));
            else if (st.table()==null) out=st.execute(List.of());
            else {
                List<String> keys=new ArrayList<>((List<String>)dispatcher.call(() -> db.keys(st.table())));
                List<Record> rows=fetch(st.table(),keys);
                out=st.isWrite() ? applyWrites(st,st.plan(rows)) : st.execute(rows);
            }
            out.put("elapsed_ms",(System.nanoTime()-started)/1_000_000);
            return out;
        } catch (Sql.SqlException e) { throw new ApiException(e.status,e.code,e.getMessage()); }
    }

    /** Writes per world-thread call. A statement up to this size is applied in one tick, so no other request interleaves. */
    static final int WRITE_BATCH = 256;

    /** Applies a planned INSERT/UPDATE/DELETE. Each write carries the ETag read while planning, so concurrent changes are never overwritten. */
    private Map<String,Object> applyWrites(Sql.Statement st,List<Sql.Write> plan) throws Exception {
        String table=st.table();
        int[] applied={0}, skipped={0};
        List<String> keys=new ArrayList<>();
        for (int i=0;i<plan.size();i+=WRITE_BATCH) {
            List<Sql.Write> batch=plan.subList(i,Math.min(plan.size(),i+WRITE_BATCH));
            dispatcher.call(() -> {
                for (Sql.Write w:batch) {
                    if (Sql.unchanged(w)) { applied[0]++; keys.add(w.key()); continue; }
                    try {
                        if (w.value()==null) db.delete(table,w.key(),w.ifMatch());
                        else db.put(table,w.key(),w.value(),w.ifMatch(),w.ifNoneMatch());
                    } catch (ApiException e) {
                        if (w.skipIfExists() && e.status==412) { skipped[0]++; continue; }
                        boolean conflict=e.status==412 || e.status==404 && "record_not_found".equals(e.code);
                        throw new ApiException(conflict?409:e.status,conflict?"conflict":e.code,
                            st.kind()+" stopped at '"+w.key()+"' after "+applied[0]+" of "+plan.size()+" changes: "
                            +(conflict?"the record changed meanwhile.":e.getMessage())+" Already applied changes stay applied.");
                    }
                    applied[0]++; keys.add(w.key());
                }
                return null;
            });
        }
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("statement",st.kind().name());
        out.put("columns",List.of()); out.put("rows",List.of()); out.put("row_count",0); out.put("truncated",false);
        out.put("affected",applied[0]);
        if (skipped[0]>0) out.put("skipped",skipped[0]);
        out.put("keys",keys);
        return out;
    }

    /** Reads values in FETCH_BATCH sized world-thread calls so no single tick copies a whole table. */
    @SuppressWarnings("unchecked")
    private List<Record> fetch(String table,List<String> keys) throws Exception {
        List<Record> out=new ArrayList<>(keys.size());
        for (int i=0;i<keys.size();i+=FETCH_BATCH) {
            List<String> batch=List.copyOf(keys.subList(i,Math.min(keys.size(),i+FETCH_BATCH)));
            out.addAll((List<Record>)dispatcher.call(() -> db.records(table,batch)));
        }
        return out;
    }
    interface Fetcher { List<Record> get(List<String> keys) throws Exception; }

    private static byte[] body(HttpExchange x,int max) throws IOException {
        String type=x.getRequestHeaders().getFirst("Content-Type");
        if (type==null || !type.split(";",2)[0].trim().equalsIgnoreCase("application/json"))
            throw new ApiException(400,"invalid_json","Content-Type must be application/json.");
        byte[] bytes=x.getRequestBody().readNBytes(max+1);
        if (bytes.length>max) throw new ApiException(413,"body_too_large","Request body exceeds "+(max/1024)+" KiB.");
        return bytes;
    }

    /** Accepts {"records":[{"key","value"[,"version"]}]} including MinecraftDB export files. */
    static LinkedHashMap<String,String> parseImport(byte[] bytes) {
        JsonObject root;
        try { root=JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException e) { throw new ApiException(400,"invalid_json","Expected a JSON object with a records array."); }
        JsonElement arr=root.get("records");
        if (arr==null || !arr.isJsonArray()) throw new ApiException(400,"invalid_import","Missing records array.");
        if (arr.getAsJsonArray().size()>MAX_IMPORT_RECORDS) throw new ApiException(413,"too_many_records","At most "+MAX_IMPORT_RECORDS+" records per import.");
        LinkedHashMap<String,String> out=new LinkedHashMap<>();
        int i=0;
        for (JsonElement e:arr.getAsJsonArray()) {
            String where="records["+i+++"]";
            if (!e.isJsonObject()) throw new ApiException(400,"invalid_import",where+" must be an object.");
            JsonObject o=e.getAsJsonObject();
            for (String k:o.keySet()) if (!Set.of("key","value","version").contains(k)) throw new ApiException(400,"invalid_import",where+" has unknown field "+k+".");
            JsonElement k=o.get("key"), v=o.get("value");
            if (k==null || !k.isJsonPrimitive() || !k.getAsJsonPrimitive().isString()) throw new ApiException(400,"invalid_import",where+".key must be a string.");
            if (v==null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) throw new ApiException(400,"invalid_import",where+".value must be a string.");
            String key;
            try { key=BookCodec.name(k.getAsString()); } catch (IllegalArgumentException ex) { throw new ApiException(400,"invalid_import",where+": invalid key."); }
            try { BookCodec.encode(v.getAsString()); } catch (IllegalArgumentException ex) { throw new ApiException(400,"invalid_import",where+" ("+key+"): value exceeds 100 book pages."); }
            if (out.put(key,v.getAsString())!=null) throw new ApiException(400,"invalid_import","Duplicate key in import: "+key+".");
        }
        return out;
    }

    private static boolean flag(Map<String,String> q,String name) {
        String v=q.get(name);
        if (v==null || v.equals("false")) return false;
        if (v.equals("true") || v.isEmpty()) return true;
        throw new ApiException(400,"invalid_query",name+" must be true or false.");
    }
    private static Map<String,Object> recordMap(Record r) {
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("key",r.key()); m.put("value",r.value()); m.put("version",r.version());
        return m;
    }
    private static void record(HttpExchange x,int status,Record r) throws IOException {
        x.getResponseHeaders().set("ETag","\""+r.etag()+"\"");
        respond(x,status,recordMap(r));
    }
    /** Opaque ETag token or "*". Weak prefixes and quotes are accepted. */
    private static String ifMatch(HttpExchange x) {
        String h=x.getRequestHeaders().getFirst("If-Match");
        if (h==null) return null;
        h=h.trim();
        if (h.equals("*")) return "*";
        if (h.startsWith("W/")) h=h.substring(2);
        if (h.length()>=2 && h.startsWith("\"") && h.endsWith("\"")) h=h.substring(1,h.length()-1);
        if (!h.matches("[A-Za-z0-9_-]{1,64}")) throw new ApiException(400,"invalid_precondition","If-Match must be an ETag from a previous response, or *.");
        return h;
    }
    private static boolean ifNoneMatch(HttpExchange x) {
        String h=x.getRequestHeaders().getFirst("If-None-Match");
        if (h==null) return false;
        if (h.trim().equals("*")) return true;
        throw new ApiException(400,"invalid_precondition","If-None-Match only supports *.");
    }

    /** Search filter: every given condition must match. Results are sorted by key, paged by an opaque cursor. */
    public static final class Search {
        final String prefix, q, field, equals, after; final int limit;
        Search(String prefix,String q,String field,String equals,int limit,String after) { this.prefix=prefix; this.q=q; this.field=field; this.equals=equals; this.limit=limit; this.after=after; }
        static Search of(Map<String,String> m) {
            for (String k:m.keySet()) if (!Set.of("prefix","q","field","equals","limit","cursor").contains(k))
                throw new ApiException(400,"invalid_query","Unknown search parameter: "+k+". Use prefix, q, field, equals, limit, cursor.");
            if (m.containsKey("field")!=m.containsKey("equals")) throw new ApiException(400,"invalid_query","field and equals must be used together.");
            int limit=50;
            if (m.containsKey("limit")) {
                try { limit=Integer.parseInt(m.get("limit")); } catch (NumberFormatException e) { limit=-1; }
                if (limit<1 || limit>500) throw new ApiException(400,"invalid_query","limit must be 1-500.");
            }
            String after=null;
            if (m.containsKey("cursor")) {
                try { after=BookCodec.name(new String(Base64.getUrlDecoder().decode(m.get("cursor")),StandardCharsets.UTF_8)); }
                catch (IllegalArgumentException e) { throw new ApiException(400,"invalid_cursor","Cursor is invalid. Use next_cursor from a previous response."); }
            }
            return new Search(m.get("prefix"),m.get("q"),m.get("field"),m.get("equals"),limit,after);
        }
        boolean matches(Record r) {
            if (prefix!=null && !r.key().startsWith(prefix)) return false;
            if (q!=null && !r.value().toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))) return false;
            if (field!=null) {
                JsonElement cur;
                try { cur=JsonParser.parseString(r.value()); } catch (RuntimeException e) { return false; }
                for (String part:field.split("\\.")) {
                    if (cur==null || !cur.isJsonObject()) return false;
                    cur=cur.getAsJsonObject().get(part);
                }
                if (cur==null || !cur.isJsonPrimitive()) return false;
                return cur.getAsString().equalsIgnoreCase(equals);
            }
            return true;
        }
        boolean needsValues() { return q!=null || field!=null; }
        /** keys: every key of the table. Values are only fetched when a value filter needs them, or for the returned page. */
        Map<String,Object> run(List<String> keys,Fetcher fetcher) throws Exception {
            List<String> candidates=new ArrayList<>();
            for (String k:keys) if (prefix==null || k.startsWith(prefix)) candidates.add(k);
            Collections.sort(candidates);
            List<Map<String,Object>> hits=new ArrayList<>();
            int total=0; boolean more=false;
            if (!needsValues()) {
                total=candidates.size();
                List<String> page=new ArrayList<>();
                for (String k:candidates) {
                    if (after!=null && k.compareTo(after)<=0) continue;
                    if (page.size()<limit) page.add(k); else { more=true; break; }
                }
                for (Record r:fetcher.get(page)) hits.add(recordMap(r));
            } else {
                for (int i=0;i<candidates.size();i+=FETCH_BATCH) {
                    for (Record r:fetcher.get(candidates.subList(i,Math.min(candidates.size(),i+FETCH_BATCH)))) {
                        if (!matches(r)) continue;
                        total++;
                        if (after!=null && r.key().compareTo(after)<=0) continue;
                        if (hits.size()<limit) hits.add(recordMap(r)); else more=true;
                    }
                }
            }
            Map<String,Object> out=new LinkedHashMap<>();
            out.put("results",hits); out.put("count",hits.size()); out.put("total",total);
            out.put("next_cursor",more && !hits.isEmpty() ? Base64.getUrlEncoder().withoutPadding().encodeToString(((String)hits.get(hits.size()-1).get("key")).getBytes(StandardCharsets.UTF_8)) : null);
            return out;
        }
    }
    private static Map<String,String> query(String raw) {
        Map<String,String> m=new LinkedHashMap<>();
        if (raw==null || raw.isEmpty()) return m;
        if (raw.length()>2048) throw new ApiException(400,"invalid_query","Query too long.");
        for (String part:raw.split("&")) {
            if (part.isEmpty()) continue;
            String[] kv=part.split("=",2);
            m.put(URLDecoder.decode(kv[0],StandardCharsets.UTF_8),kv.length>1?URLDecoder.decode(kv[1],StandardCharsets.UTF_8):"");
        }
        return m;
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
