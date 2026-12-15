package io.github.minecraftdb;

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
    public static void main(String[] args) throws Exception {
        Map<String,RestApi.Record> records=new HashMap<>();
        Set<String> tables=new TreeSet<>(Set.of("test"));
        ExecutorService main=Executors.newSingleThreadExecutor(r -> new Thread(r,"test-world-thread"));
        RestApi.Database db=new RestApi.Database() {
            private void table(String name) {
                check(Thread.currentThread().getName().equals("test-world-thread"),"world thread confinement");
                if(!tables.contains(name)) throw new RestApi.ApiException(404,"table_not_found","Unknown table.");
            }
            public List<String> tables() { return List.copyOf(tables); }
            public int createTable(String t) { if(!tables.add(t)) throw new RestApi.ApiException(409,"table_exists","Exists."); return 1; }
            public List<String> keys(String t) { table(t); return records.keySet().stream().sorted().toList(); }
            public List<RestApi.Record> records(String t) { table(t); return records.values().stream().sorted(Comparator.comparing(RestApi.Record::key)).toList(); }
            public RestApi.Record get(String t,String k) { table(t); if(!records.containsKey(k)) throw new RestApi.ApiException(404,"record_not_found","Missing record."); return records.get(k); }
            public RestApi.Record put(String t,String k,String v,Long ifMatch,boolean ifNoneMatch) {
                table(t);
                RestApi.Record cur=records.get(k);
                if(ifNoneMatch && cur!=null) throw new RestApi.ApiException(412,"precondition_failed","Exists.");
                if(ifMatch!=null && (cur==null || (ifMatch>=0 && ifMatch!=cur.version()))) throw new RestApi.ApiException(412,"precondition_failed","Changed.");
                if(cur==null && records.size()>=27) throw new RestApi.ApiException(409,"table_full","Full.");
                RestApi.Record r=new RestApi.Record(k,v,cur==null?1:cur.version()+1); records.put(k,r); return r;
            }
            public void delete(String t,String k,Long ifMatch) { RestApi.Record cur=get(t,k); if(ifMatch!=null && ifMatch>=0 && ifMatch!=cur.version()) throw new RestApi.ApiException(412,"precondition_failed","Changed."); records.remove(k); }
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
            check(request("GET","/api/v1/tables/test/records/bad%2Fname",null,true).statusCode()==400,"encoded slash invalid");
            // auto table creation
            check(request("POST","/api/v1/tables/shop",null,true).statusCode()==201,"create table");
            check(request("POST","/api/v1/tables/shop",null,true).statusCode()==409,"duplicate table");
            check(request("GET","/api/v1/tables",null,true).body().contains("shop"),"created table listed");
            // optimistic concurrency
            String c="/api/v1/tables/test/records/counter";
            var first=request("PUT",c,"{\"value\":\"1\"}",true,"If-None-Match","*");
            check(first.statusCode()==200 && first.headers().firstValue("ETag").orElse("").equals("\"1\""),"create-only with ETag 1");
            check(request("PUT",c,"{\"value\":\"x\"}",true,"If-None-Match","*").statusCode()==412,"create-only rejects existing");
            check(request("PUT",c,"{\"value\":\"2\"}",true,"If-Match","\"1\"").body().contains("\"version\":2"),"matching version updates");
            check(request("PUT",c,"{\"value\":\"lost\"}",true,"If-Match","\"1\"").statusCode()==412,"stale version rejected");
            check(request("GET",c,null,true).body().contains("\"value\":\"2\""),"lost update prevented");
            check(request("PUT",c,"{\"value\":\"3\"}",true,"If-Match","bogus").statusCode()==400,"invalid If-Match");
            check(request("PUT","/api/v1/tables/test/records/nope","{\"value\":\"3\"}",true,"If-Match","*").statusCode()==412,"If-Match star needs record");
            check(request("DELETE",c,null,true,"If-Match","\"1\"").statusCode()==412,"stale delete rejected");
            check(request("DELETE",c,null,true,"If-Match","\"2\"").statusCode()==204,"versioned delete");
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
            for(int n=0;n<27;n++) check(request("PUT","/api/v1/tables/test/records/k"+n,"{\"value\":\"v\"}",true).statusCode()==200,"fill "+n);
            check(request("PUT",path,"{\"value\":\"overflow\"}",true).statusCode()==409,"capacity");
            check(request("GET","/unknown",null,true).statusCode()==404,"unknown path");
        } finally { main.shutdownNow(); }
        try (RestApi api=new RestApi("127.0.0.1",0,TOKEN,db,op -> {throw new TimeoutException();})) {
            api.start(); base="http://127.0.0.1:"+api.port();
            var response=request("GET","/api/v1/tables",null,true);
            check(response.statusCode()==503 && response.body().contains("unavailable"),"unavailable maps to 503");
        }
        System.out.println("RestApi: all "+checks+" checks passed (real HTTP, authentication, CRUD, table creation, ETag concurrency, search, Unicode, limits, thread confinement, failure mapping).");
    }
}
