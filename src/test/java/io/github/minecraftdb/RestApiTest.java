package io.github.minecraftdb;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

/** Real HTTP round trips without Bukkit. Run with assertions independent of -ea. */
public final class RestApiTest {
    private static final String TOKEN="test-token-only-not-a-real-secret-123456789";
    private static HttpClient client;
    private static String base;
    private static int checks;
    private static HttpResponse<String> request(String method,String path,String body,boolean auth,String... headers) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(java.time.Duration.ofSeconds(10));
        for(int i=0;i<headers.length;i+=2) b.header(headers[i],headers[i+1]);
        if(auth) b.header("Authorization","Bearer "+TOKEN);
        if(body!=null) b.header("Content-Type","application/json");
        return client.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void check(boolean ok,String message) { checks++; if(!ok) throw new AssertionError(message); }
    private static JsonObject json(HttpResponse<String> response) {
        check(response.statusCode()==200,"expected HTTP 200, got "+response.statusCode()+": "+response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }
    private static String batch(String... pairs) {
        JsonArray records=new JsonArray();
        for(int i=0;i<pairs.length;i+=2) {
            JsonObject r=new JsonObject(); r.addProperty("key",pairs[i]); r.addProperty("value",pairs[i+1]); records.add(r);
        }
        JsonObject root=new JsonObject(); root.add("records",records); return root.toString();
    }
    /** Import apply runs as a job: 202, Location, then poll /jobs/{id} until it finishes. */
    private static JsonObject applyJob(String path,String body) throws Exception {
        var started=request("POST",path,body,true);
        check(started.statusCode()==202,"apply returns 202, got "+started.statusCode()+": "+started.body());
        String id=JsonParser.parseString(started.body()).getAsJsonObject().get("job_id").getAsString();
        check(started.headers().firstValue("Location").orElse("").equals("/api/v1/jobs/"+id),"job Location header");
        for(int i=0;i<200;i++) {
            JsonObject job=json(request("GET","/api/v1/jobs/"+id,null,true));
            String state=job.get("state").getAsString();
            if(state.equals("done") || state.equals("failed")) return job;
            Thread.sleep(10);
        }
        throw new AssertionError("job did not finish");
    }
    private static void importExportTests() throws Exception {
        String root="/api/v1/tables/shop", imp=root+"/import";
        String payload=batch("zeta","Grüße 📚\nline two","alpha","{\"x\":1}");
        JsonObject preview=json(request("POST",imp,payload,true));
        check(!preview.get("apply").getAsBoolean() && preview.get("inserted").getAsInt()==2 && preview.get("can_apply").getAsBoolean(),"default import is preview");
        check(json(request("GET",root+"/export",null,true)).get("count").getAsInt()==0,"preview leaves data unchanged");
        JsonObject applied=applyJob(imp+"?apply=true",payload);
        check(applied.get("state").getAsString().equals("done") && applied.get("inserted").getAsInt()==2 && applied.get("total").getAsInt()==2,"apply inserts via job");
        var exported=request("GET",root+"/export",null,true);
        JsonObject export=json(exported);
        check(export.get("format").getAsString().equals("minecraftdb-export") && export.get("version").getAsInt()==1 && export.get("table").getAsString().equals("shop"),"export metadata");
        java.time.Instant.parse(export.get("exported_at").getAsString());
        check(exported.headers().firstValue("Content-Disposition").orElse("").contains("shop.minecraftdb.json"),"export download filename");
        JsonArray rows=export.getAsJsonArray("records");
        check(export.get("count").getAsInt()==2 && rows.get(0).getAsJsonObject().get("key").getAsString().equals("alpha") && rows.get(1).getAsJsonObject().get("key").getAsString().equals("zeta"),"export sorted");
        check(rows.get(1).getAsJsonObject().get("value").getAsString().equals("Grüße 📚\nline two"),"export exact Unicode value");
        JsonObject skip=applyJob(imp+"?apply=true",batch("alpha","changed"));
        check(skip.get("skipped").getAsInt()==1 && skip.get("updated").getAsInt()==0,"default duplicate policy skip");
        JsonObject original=json(request("GET",root+"/records/alpha",null,true));
        check(original.get("value").getAsString().equals("{\"x\":1}") && original.get("version").getAsInt()==1,"skip preserves value and version");
        JsonObject overwritePreview=json(request("POST",imp+"?overwrite=true",batch("alpha","changed"),true));
        check(overwritePreview.get("updated").getAsInt()==1,"overwrite preview counts update");
        check(json(request("GET",root+"/records/alpha",null,true)).equals(original),"overwrite preview does not mutate");
        JsonObject overwrite=applyJob(imp+"?apply=true&overwrite=true",batch("alpha","changed"));
        check(overwrite.get("updated").getAsInt()==1 && overwrite.get("skipped").getAsInt()==0,"overwrite applied");
        JsonObject changed=json(request("GET",root+"/records/alpha",null,true));
        check(changed.get("value").getAsString().equals("changed") && changed.get("version").getAsInt()==2,"overwrite increments version");
        check(request("POST","/api/v1/tables/restore",null,true).statusCode()==201,"create restore table");
        check(applyJob("/api/v1/tables/restore/import?apply=true",exported.body()).get("inserted").getAsInt()==2,"export file imports without conversion");
        check(json(request("GET","/api/v1/tables/restore/export",null,true)).getAsJsonArray("records").equals(rows),"export import round trip records");
        for(String invalid:List.of("[]","{broken","{}","{\"records\":{}}","{\"records\":[null]}","{\"records\":[{\"key\":1,\"value\":\"v\"}]}","{\"records\":[{\"key\":\"x\",\"value\":null}]}","{\"records\":[{\"key\":\"x\",\"value\":\"v\",\"extra\":true}]}",batch("bad/key","v"),batch("same","a","same","b"),batch("big","x".repeat(16001)))) {
            check(request("POST",imp+"?apply=true",invalid,true).statusCode()==400,"invalid import rejected");
        }
        JsonArray tooMany=new JsonArray();
        for(int n=0;n<=RestApi.MAX_IMPORT_RECORDS;n++) { JsonObject row=new JsonObject(); row.addProperty("key","k"+n); row.addProperty("value","v"); tooMany.add(row); }
        JsonObject oversized=new JsonObject(); oversized.add("records",tooMany);
        check(request("POST",imp,oversized.toString(),true).statusCode()==413,"import record count limit");
        check(request("POST",imp," ".repeat(RestApi.MAX_IMPORT_BODY+1),true).statusCode()==413,"import body size limit");
        check(json(request("POST",imp+"?apply=false&overwrite=false",payload,true)).get("skipped").getAsInt()==2,"explicit false flags preserve preview skip defaults");
        for(String query:List.of("apply=1","overwrite=yes","unknown=true")) check(request("POST",imp+"?"+query,payload,true).statusCode()==400,"invalid import query");
        check(json(request("GET",root+"/records/alpha",null,true)).equals(changed),"bad input leaves existing data unchanged");
        check(json(request("POST",imp,batch(),true)).get("inserted").getAsInt()==0,"empty import preview");
        check(request("POST","/api/v1/tables/missing/import",payload,true).statusCode()==404,"import missing table");
        for(String endpoint:List.of(root+"/export",root+"/stats","/api/v1/stats","/api/v1/check")) {
            check(request("GET",endpoint,null,false).statusCode()==401,"new endpoint requires auth");
            check(request("POST",endpoint,null,true).statusCode()==405,"read endpoint requires GET");
        }
        check(request("GET","/api/v1/jobs/ffff0000",null,true).statusCode()==404,"unknown job");
        check(request("GET","/api/v1/jobs/NOT-HEX",null,true).statusCode()==404,"invalid job id");
        check(request("POST","/api/v1/jobs/ffff0000",null,true).statusCode()==405,"jobs are read-only");
        check(request("GET","/api/v1/jobs/ffff0000",null,false).statusCode()==401,"jobs require auth");
        check(request("GET",imp,null,true).statusCode()==405,"import requires POST");
        check(request("POST",imp,payload,false).statusCode()==401,"import requires auth");
        check(request("GET","/api/v1/tables/missing/export",null,true).statusCode()==404,"export missing table");
        check(request("GET","/api/v1/tables/missing/stats",null,true).statusCode()==404,"stats missing table");
        check(json(request("GET",root+"/stats",null,true)).get("records").getAsInt()==2,"table stats count");
        check(json(request("GET","/api/v1/stats",null,true)).getAsJsonObject("totals").get("records").getAsInt()==4,"global stats aggregate");
        JsonObject health=json(request("GET","/api/v1/check",null,true));
        check(health.get("ok").getAsBoolean() && health.getAsJsonArray("issues").isEmpty(),"check response");
    }
    private static HttpResponse<String> sql(String statement) throws Exception {
        JsonObject o=new JsonObject(); o.addProperty("sql",statement);
        return request("POST","/api/v1/sql",o.toString(),true);
    }
    private static void sqlWriteTests() throws Exception {
        check(request("POST","/api/v1/tables/sqlw",null,true).statusCode()==201,"sql write table");
        var ins=sql("INSERT INTO sqlw (key, name, level, home.x) VALUES ('a', 'Ada', 12, 5), ('b', 'Bob', 3, NULL)");
        check(ins.statusCode()==200 && json(ins).get("affected").getAsInt()==2 && json(ins).get("statement").getAsString().equals("INSERT"),"insert "+ins.body());
        check(request("GET","/api/v1/tables/sqlw/records/a",null,true).body().contains("{\\\"name\\\":\\\"Ada\\\",\\\"level\\\":12,\\\"home\\\":{\\\"x\\\":5}}"),"insert builds json");
        check(sql("SELECT home.x FROM sqlw WHERE key = 'a'").body().contains("[[5]]"),"insert readable by select");
        var dup=sql("INSERT INTO sqlw (key, name) VALUES ('c', 'Cy'), ('a', 'Again')");
        check(dup.statusCode()==409 && dup.body().contains("duplicate_key"),"duplicate key rejected "+dup.body());
        check(sql("SELECT COUNT(*) FROM sqlw").body().contains("[[2]]"),"rejected insert wrote nothing");
        var skip=sql("INSERT INTO sqlw (key, name) VALUES ('c', 'Cy'), ('a', 'Again') ON CONFLICT DO NOTHING");
        check(skip.statusCode()==200 && json(skip).get("affected").getAsInt()==1,"on conflict do nothing "+skip.body());
        check(sql("SELECT name FROM sqlw WHERE key='a'").body().contains("Ada"),"existing row untouched");
        var up=sql("UPDATE sqlw SET level = level + 1, home.y = 64 WHERE name = 'Ada'");
        check(up.statusCode()==200 && json(up).get("affected").getAsInt()==1,"update "+up.body());
        var a=request("GET","/api/v1/tables/sqlw/records/a",null,true);
        check(a.body().contains("\"version\":2") && a.body().contains("\\\"level\\\":13") && a.body().contains("\\\"y\\\":64"),"update applied "+a.body());
        check(sql("UPDATE sqlw SET level = 1").statusCode()==400,"update needs where");
        check(sql("DELETE FROM sqlw").statusCode()==400,"delete needs where");
        check(sql("UPDATE sqlw SET key = 'z' WHERE true").statusCode()==400,"key immutable");
        var del=sql("DELETE FROM sqlw WHERE level < 5");
        check(del.statusCode()==200 && json(del).get("affected").getAsInt()==1 && del.body().contains("\"b\""),"delete "+del.body());
        check(request("GET","/api/v1/tables/sqlw/records/b",null,true).statusCode()==404,"deleted");
        check(sql("INSERT INTO sqlw VALUES ('raw', 'plain text')").statusCode()==200,"insert raw value");
        check(request("GET","/api/v1/tables/sqlw/records/raw",null,true).body().contains("\"value\":\"plain text\""),"raw value stored as is");
        var notJson=sql("UPDATE sqlw SET name = 'x' WHERE true");
        check(notJson.statusCode()==400 && notJson.body().contains("not a JSON object"),"field update on text refused "+notJson.body());
        check(request("GET","/api/v1/tables/sqlw/records/a",null,true).body().contains("\"version\":2"),"refused update wrote nothing");
        check(sql("UPDATE sqlw SET value = 'replaced' WHERE key = 'raw'").statusCode()==200 && request("GET","/api/v1/tables/sqlw/records/raw",null,true).body().contains("replaced"),"set value");
        var same=sql("UPDATE sqlw SET value = 'replaced' WHERE key = 'raw'");
        check(json(same).get("affected").getAsInt()==1 && request("GET","/api/v1/tables/sqlw/records/raw",null,true).body().contains("\"version\":2"),"unchanged update does not write");
        check(sql("INSERT INTO missing (key, value) VALUES ('k','v')").statusCode()==404,"insert into missing table");
        StringBuilder many=new StringBuilder("INSERT INTO sqlw (key, n) VALUES ");
        for (int i=0;i<30;i++) many.append(i==0?"":", ").append("('m").append(i).append("', ").append(i).append(")");
        var full=sql(many.toString());
        check(full.statusCode()==409 && full.body().contains("table_full") && full.body().contains("after "),"table full reports progress "+full.body());
        check(request("DELETE","/api/v1/tables/sqlw?force=true",null,true).statusCode()==204,"cleanup sqlw");
    }

    public static void main(String[] args) throws Exception {
        Map<String,Map<String,RestApi.Record>> data=new HashMap<>();
        data.put("test",new LinkedHashMap<>());
        Set<String> tables=new TreeSet<>(Set.of("test"));
        Map<String,ImportJob> jobs=new HashMap<>();
        ExecutorService main=Executors.newSingleThreadExecutor(r -> new Thread(r,"test-world-thread"));
        RestApi.Database db=new RestApi.Database() {
            private Map<String,RestApi.Record> records;
            private void table(String name) {
                RestApiTest.check(Thread.currentThread().getName().equals("test-world-thread"),"world thread confinement");
                if(!tables.contains(name)) throw new RestApi.ApiException(404,"table_not_found","Unknown table.");
                records=data.get(name);
            }
            public List<String> tables() { return List.copyOf(tables); }
            public int createTable(String t) { if(!tables.add(t)) throw new RestApi.ApiException(409,"table_exists","Exists."); data.put(t,new LinkedHashMap<>()); return 1; }
            public List<String> keys(String t) { table(t); return records.keySet().stream().sorted().toList(); }
            // Deliberately unsorted so HTTP sorting is tested, not supplied by the mock.
            public List<RestApi.Record> records(String t,List<String> keys) {
                table(t);
                RestApiTest.check(keys.size()<=RestApi.FETCH_BATCH,"values are fetched in bounded batches");
                List<RestApi.Record> out=new ArrayList<>();
                for(String k:keys) if(records.containsKey(k)) out.add(records.get(k));
                return out;
            }
            public Map<String,Object> stats(String t) {
                RestApiTest.check(Thread.currentThread().getName().equals("test-world-thread"),"stats world thread");
                if(t!=null) { table(t); return Map.of("table",t,"records",records.size(),"slots",27,"free_slots",27-records.size()); }
                return Map.of("tables",List.copyOf(tables),"totals",Map.of("records",data.values().stream().mapToInt(Map::size).sum()));
            }
            public Map<String,Object> check() {
                RestApiTest.check(Thread.currentThread().getName().equals("test-world-thread"),"check world thread");
                return Map.of("ok",true,"issues",List.of(),"tables",tables.size());
            }
            public Map<String,Object> importRecords(String t,LinkedHashMap<String,String> incoming,boolean apply,boolean overwrite) {
                table(t);
                int inserted=0,updated=0,skipped=0;
                for(String k:incoming.keySet()) {
                    if(!records.containsKey(k)) inserted++;
                    else if(overwrite) updated++;
                    else skipped++;
                }
                int free=27-records.size();
                boolean fits=inserted<=free;
                if(apply && !fits) throw new RestApi.ApiException(409,"table_full","Not enough free slots.");
                Map<String,Object> result=new LinkedHashMap<>();
                if(apply) {
                    String id=Long.toHexString(jobs.size()+0xabc000L);
                    ImportJob job=new ImportJob(id,t,incoming,overwrite);
                    Map<String,RestApi.Record> target=records;
                    // Run the real job class in small batches against the mock table.
                    while(!job.finished()) job.step(2,new ImportJob.Ops() {
                        public Long version(String k) { RestApi.Record r=target.get(k); return r==null?null:r.version(); }
                        public boolean hasFreeSlot() { return target.size()<27; }
                        public void allocateBarrel() { throw new RestApi.ApiException(409,"table_full","Full."); }
                        public void write(String k,String v,long next) { target.put(k,new RestApi.Record(k,v,next)); }
                    });
                    jobs.put(id,job);
                    result.put("job_id",id); result.put("state","queued");
                }
                result.put("table",t); result.put("apply",apply); result.put("overwrite",overwrite);
                result.put("inserted",inserted); result.put("updated",updated); result.put("skipped",skipped);
                result.put("required_slots",inserted); result.put("free_slots",free); result.put("new_barrels",0); result.put("can_apply",fits);
                return result;
            }
            public Map<String,Object> job(String id) {
                RestApiTest.check(Thread.currentThread().getName().equals("test-world-thread"),"job world thread");
                ImportJob job=jobs.get(id);
                if(job==null) throw new RestApi.ApiException(404,"job_not_found","Unknown job.");
                return job.snapshot();
            }
            public RestApi.Record get(String t,String k) { table(t); if(!records.containsKey(k)) throw new RestApi.ApiException(404,"record_not_found","Missing record."); return records.get(k); }
            public RestApi.Record put(String t,String k,String v,String ifMatch,boolean ifNoneMatch) {
                table(t);
                RestApi.Record cur=records.get(k);
                if(ifNoneMatch && cur!=null) throw new RestApi.ApiException(412,"precondition_failed","Exists.");
                if(ifMatch!=null && (cur==null || (!ifMatch.equals("*") && !ifMatch.equals(cur.etag())))) throw new RestApi.ApiException(412,"precondition_failed","Changed.");
                if(cur==null && records.size()>=27) throw new RestApi.ApiException(409,"table_full","Full.");
                RestApi.Record r=new RestApi.Record(k,v,cur==null?1:cur.version()+1,"e"+Long.toHexString(++etags)); records.put(k,r); return r;
            }
            private long etags=0x5eed;
            public void delete(String t,String k,String ifMatch) { RestApi.Record cur=get(t,k); if(ifMatch!=null && !ifMatch.equals("*") && !ifMatch.equals(cur.etag())) throw new RestApi.ApiException(412,"precondition_failed","Changed."); records.remove(k); }
            public void deleteTable(String t,boolean force) {
                table(t);
                if(!records.isEmpty() && !force) throw new RestApi.ApiException(409,"table_not_empty","Not empty.");
                tables.remove(t); data.remove(t);
            }
        };
        try (RestApi api=new RestApi("127.0.0.1",0,TOKEN,db,op -> {
            try { return main.submit(op).get(2,TimeUnit.SECONDS); }
            catch(ExecutionException e) { if(e.getCause() instanceof RuntimeException cause) throw cause; throw e; }
        })) {
            api.start(); base="http://127.0.0.1:"+api.port(); client=HttpClient.newHttpClient();
            check(request("GET","/api/v1/health",null,false).statusCode()==401,"auth required");
            check(request("GET","/api/v1/health",null,true).body().contains("ok"),"health");
            check(request("GET","/api/v1/tables",null,true).body().contains("test"),"tables");
            String path="/api/v1/tables/test/records/ada";
            check(request("PUT",path,"{\"value\":\"Grüße 📚\\nline two\"}",true).statusCode()==200,"put unicode");
            check(request("GET",path,null,true).body().contains("Grüße 📚"),"round trip unicode");
            check(request("PUT",path,"{\"value\":\"updated\"}",true).statusCode()==200,"overwrite");
            check(request("GET",path,null,true).body().contains("updated"),"read overwrite");
            check(request("GET","/api/v1/tables/test/records",null,true).body().contains("ada"),"keys");
            check(request("DELETE",path,null,true).statusCode()==204,"delete");
            check(request("GET",path,null,true).statusCode()==404,"missing record");
            check(request("GET","/api/v1/tables/missing/records",null,true).statusCode()==404,"missing table");
            // SQL
            request("PUT","/api/v1/tables/test/records/p1","{\"value\":\"{\\\"name\\\":\\\"Ada\\\",\\\"level\\\":12}\"}",true);
            request("PUT","/api/v1/tables/test/records/p2","{\"value\":\"{\\\"name\\\":\\\"Bob\\\",\\\"level\\\":3}\"}",true);
            var sq=request("POST","/api/v1/sql","{\"sql\":\"SELECT key, name FROM test WHERE level > 5\"}",true);
            check(sq.statusCode()==200 && json(sq).getAsJsonArray("rows").size()==1 && sq.body().contains("[\"p1\",\"Ada\"]"),"sql select "+sq.body());
            check(request("POST","/api/v1/sql","{\"sql\":\"SHOW TABLES\"}",true).body().contains("\"test\""),"sql show tables");
            check(request("POST","/api/v1/sql","{\"sql\":\"SELECT * FROM missing\"}",true).statusCode()==404,"sql missing table");
            var sqlBad=request("POST","/api/v1/sql","{\"sql\":\"DROP TABLE test\"}",true);
            check(sqlBad.statusCode()==400 && sqlBad.body().contains("invalid_sql"),"sql ddl rejected");
            sqlWriteTests();
            check(request("POST","/api/v1/sql","{\"query\":1}",true).statusCode()==400,"sql bad body");
            check(request("GET","/api/v1/sql",null,true).statusCode()==405,"sql needs POST");
            request("DELETE","/api/v1/tables/test/records/p1",null,true); request("DELETE","/api/v1/tables/test/records/p2",null,true);
            check(request("GET","/api/v1/tables/test/records/bad%2Fname",null,true).statusCode()==400,"encoded slash invalid");
            // auto table creation
            check(request("POST","/api/v1/tables/shop",null,true).statusCode()==201,"create table");
            check(request("POST","/api/v1/tables/shop",null,true).statusCode()==409,"duplicate table");
            check(request("GET","/api/v1/tables",null,true).body().contains("shop"),"created table listed");
            // optimistic concurrency with opaque ETags
            String c="/api/v1/tables/test/records/counter";
            var first=request("PUT",c,"{\"value\":\"1\"}",true,"If-None-Match","*");
            String e1=first.headers().firstValue("ETag").orElse("");
            check(first.statusCode()==200 && e1.matches("\"[A-Za-z0-9_-]+\""),"create-only returns opaque ETag");
            check(request("GET",c,null,true).headers().firstValue("ETag").orElse("").equals(e1),"GET returns same ETag");
            check(request("PUT",c,"{\"value\":\"x\"}",true,"If-None-Match","*").statusCode()==412,"create-only rejects existing");
            var second=request("PUT",c,"{\"value\":\"2\"}",true,"If-Match",e1);
            String e2=second.headers().firstValue("ETag").orElse("");
            check(second.body().contains("\"version\":2") && !e2.equals(e1),"matching ETag updates, new ETag");
            check(request("PUT",c,"{\"value\":\"lost\"}",true,"If-Match",e1).statusCode()==412,"stale ETag rejected");
            check(request("PUT",c,"{\"value\":\"lost\"}",true,"If-Match","W/"+e1).statusCode()==412,"stale weak ETag rejected");
            check(request("GET",c,null,true).body().contains("\"value\":\"2\""),"lost update prevented");
            check(request("PUT",c,"{\"value\":\"3\"}",true,"If-Match","bogus").statusCode()==412,"unknown ETag rejected");
            check(request("PUT",c,"{\"value\":\"3\"}",true,"If-Match","\"a b\"").statusCode()==400,"invalid If-Match");
            check(request("PUT","/api/v1/tables/test/records/nope","{\"value\":\"3\"}",true,"If-Match","*").statusCode()==412,"If-Match star needs record");
            check(request("DELETE",c,null,true,"If-Match",e1).statusCode()==412,"stale delete rejected");
            check(request("DELETE",c,null,true,"If-Match",e2).statusCode()==204,"versioned delete");
            // ABA: delete + re-create restarts at version 1, but the old ETag must not match again
            var again=request("PUT",c,"{\"value\":\"1\"}",true);
            check(again.body().contains("\"version\":1") && !again.headers().firstValue("ETag").orElse("").equals(e1),"re-created record gets fresh ETag");
            check(request("PUT",c,"{\"value\":\"aba\"}",true,"If-Match",e1).statusCode()==412,"ABA prevented");
            check(request("DELETE",c,null,true).statusCode()==204,"cleanup counter");
            // table deletion
            check(request("POST","/api/v1/tables/tmp",null,true).statusCode()==201,"create tmp");
            request("PUT","/api/v1/tables/tmp/records/k","{\"value\":\"v\"}",true);
            var notEmpty=request("DELETE","/api/v1/tables/tmp",null,true);
            check(notEmpty.statusCode()==409 && notEmpty.body().contains("table_not_empty"),"delete non-empty table refused");
            check(request("DELETE","/api/v1/tables/tmp?force=maybe",null,true).statusCode()==400,"invalid force flag");
            check(request("DELETE","/api/v1/tables/tmp?nuke=1",null,true).statusCode()==400,"unknown delete parameter");
            check(request("DELETE","/api/v1/tables/tmp?force=true",null,true).statusCode()==204,"force delete table");
            check(!request("GET","/api/v1/tables",null,true).body().contains("tmp"),"deleted table gone");
            check(request("DELETE","/api/v1/tables/tmp",null,true).statusCode()==404,"delete missing table");
            check(request("POST","/api/v1/tables/tmp2",null,true).statusCode()==201,"create tmp2");
            check(request("DELETE","/api/v1/tables/tmp2",null,true).statusCode()==204,"delete empty table");
            check(request("PATCH","/api/v1/tables/test",null,true).statusCode()==405,"table method not allowed");
            // search
            request("PUT","/api/v1/tables/test/records/kunde_1","{\"value\":\"{\\\"name\\\":\\\"Ada\\\",\\\"adresse\\\":{\\\"stadt\\\":\\\"Berlin\\\"}}\"}",true);
            request("PUT","/api/v1/tables/test/records/kunde_2","{\"value\":\"{\\\"name\\\":\\\"Bob\\\",\\\"adresse\\\":{\\\"stadt\\\":\\\"Hamburg\\\"}}\"}",true);
            request("PUT","/api/v1/tables/test/records/notiz","{\"value\":\"Ada war hier, kein JSON\"}",true);
            String s="/api/v1/tables/test/search";
            var r1=request("GET",s+"?prefix=kunde_",null,true);
            check(r1.statusCode()==200 && r1.body().contains("\"total\":2"),"prefix search");
            check(request("GET",s+"?q=ada",null,true).body().contains("\"total\":2"),"case-insensitive text search");
            var r3=request("GET",s+"?field=adresse.stadt&equals=berlin",null,true);
            check(r3.body().contains("kunde_1") && !r3.body().contains("kunde_2") && r3.body().contains("\"total\":1"),"nested json field search");
            check(request("GET",s+"?prefix=kunde_&q=Hamburg",null,true).body().contains("\"total\":1"),"combined filters");
            var r5=request("GET",s+"?prefix=kunde_&limit=1",null,true);
            check(r5.body().contains("\"count\":1") && r5.body().contains("\"total\":2"),"limit");
            check(request("GET",s+"?q=Gr%C3%BC%C3%9Fe",null,true).statusCode()==200,"url-encoded unicode query");
            check(request("GET",s+"?field=name",null,true).statusCode()==400,"field without equals");
            check(request("GET",s+"?limit=0",null,true).statusCode()==400,"bad limit");
            check(request("GET",s+"?foo=1",null,true).statusCode()==400,"unknown parameter");
            check(request("GET","/api/v1/tables/missing/search?q=x",null,true).statusCode()==404,"search missing table");
            check(request("POST",s,null,true).statusCode()==405,"search only GET");
            for(String k:List.of("kunde_1","kunde_2","notiz")) request("DELETE","/api/v1/tables/test/records/"+k,null,true);
            check(request("POST",path,"{}",true).statusCode()==405,"wrong method");
            for(String invalid:List.of("[]","{broken","{\"value\":12}","{\"value\":null}","{\"value\":{}}","{\"value\":\"x\",\"extra\":true}","{\"value\":\""+"a".repeat(16001)+"\"}"))
                check(request("PUT",path,invalid,true).statusCode()==400,"invalid body rejected");
            check(request("PUT",path,"a".repeat(131073),true).statusCode()==413,"body limit");
            importExportTests();
            for(int n=0;n<27;n++) check(request("PUT","/api/v1/tables/test/records/k"+n,"{\"value\":\"v\"}",true).statusCode()==200,"fill "+n);
            check(request("PUT",path,"{\"value\":\"overflow\"}",true).statusCode()==409,"capacity");
            String fullImport="/api/v1/tables/test/import";
            String overflow=batch("k0","must-not-change","extra","overflow");
            JsonObject noRoom=json(request("POST",fullImport+"?overwrite=true",overflow,true));
            check(!noRoom.get("can_apply").getAsBoolean() && noRoom.get("required_slots").getAsInt()==1 && noRoom.get("free_slots").getAsInt()==0,"capacity preview reports insufficient space");
            check(request("POST",fullImport+"?apply=true&overwrite=true",overflow,true).statusCode()==409,"import capacity rejected");
            JsonObject unchanged=json(request("GET","/api/v1/tables/test/records/k0",null,true));
            check(unchanged.get("value").getAsString().equals("v") && unchanged.get("version").getAsInt()==1,"capacity preflight prevents partial overwrite");
            check(request("GET","/api/v1/tables/test/records/extra",null,true).statusCode()==404,"capacity failure inserts nothing");
            check(applyJob(fullImport+"?apply=true",batch("k0","ignored")).get("skipped").getAsInt()==1,"skip succeeds in full table");
            check(applyJob(fullImport+"?apply=true&overwrite=true",batch("k0","replacement")).get("updated").getAsInt()==1,"overwrite needs no extra slot");
            // Populate directly on the mock world thread, bypassing its 27-slot PUT capacity.
            main.submit(() -> {
                tables.add("large");
                Map<String,RestApi.Record> large=new LinkedHashMap<>();
                for(int n=1006;n>=0;n--) { String key=String.format(Locale.ROOT,"r%04d",n); large.put(key,new RestApi.Record(key,n%2==0?"even":"odd",1)); }
                data.put("large",large);
            }).get(2,TimeUnit.SECONDS);
            String search="/api/v1/tables/large/search?limit=500";
            List<String> seen=new ArrayList<>();
            String cursor=null;
            for(int page=0;page<3;page++) {
                JsonObject result=json(request("GET",search+(cursor==null?"":"&cursor="+cursor),null,true));
                check(result.get("total").getAsInt()==1007,"pagination total remains full match count");
                check(result.get("count").getAsInt()==(page<2?500:7),"pagination page size");
                for(JsonElement record:result.getAsJsonArray("results")) seen.add(record.getAsJsonObject().get("key").getAsString());
                if(page<2) { check(!result.get("next_cursor").isJsonNull(),"nonfinal cursor present"); cursor=result.get("next_cursor").getAsString(); }
                else check(result.get("next_cursor").isJsonNull(),"no final cursor");
            }
            check(seen.size()==1007 && new HashSet<>(seen).size()==1007,"pagination no duplicate or missing rows");
            for(int n=0;n<1007;n++) check(seen.get(n).equals(String.format(Locale.ROOT,"r%04d",n)),"pagination sorted key "+n);
            JsonObject filtered=json(request("GET",search+"&q=even",null,true));
            check(filtered.get("total").getAsInt()==504 && filtered.get("count").getAsInt()==500,"filtered pagination first page");
            JsonObject tail=json(request("GET",search+"&q=even&cursor="+filtered.get("next_cursor").getAsString(),null,true));
            check(tail.get("count").getAsInt()==4 && tail.get("total").getAsInt()==504 && tail.get("next_cursor").isJsonNull(),"filtered pagination tail");
            JsonObject exact=json(request("GET","/api/v1/tables/large/search?prefix=r100&limit=7",null,true));
            check(exact.get("count").getAsInt()==7 && exact.get("next_cursor").isJsonNull(),"exactly full final page has no cursor");
            JsonObject empty=json(request("GET",search+"&prefix=missing",null,true));
            check(empty.get("count").getAsInt()==0 && empty.get("next_cursor").isJsonNull(),"empty results have no cursor");
            for(String invalid:List.of("!","","Lw","YS9i")) {
                var bad=request("GET",search+"&cursor="+invalid,null,true);
                check(bad.statusCode()==400 && bad.body().contains("invalid_cursor"),"invalid cursor rejected");
            }
            check(request("GET","/api/v1/tables/large/search?limit=501",null,true).statusCode()==400,"pagination max limit");
            check(request("GET","/unknown",null,true).statusCode()==404,"unknown path");
        } finally { main.shutdownNow(); }
        try (RestApi api=new RestApi("127.0.0.1",0,TOKEN,db,op -> {throw new TimeoutException();})) {
            api.start(); base="http://127.0.0.1:"+api.port();
            var response=request("GET","/api/v1/tables",null,true);
            check(response.statusCode()==503 && response.body().contains("unavailable"),"unavailable maps to 503");
        }
        System.out.println("RestApi: all "+checks+" checks passed (real HTTP, authentication, CRUD, table creation, ETag concurrency, search pagination, import/export, stats/check, Unicode, limits, thread confinement, failure mapping).");
    }
}
