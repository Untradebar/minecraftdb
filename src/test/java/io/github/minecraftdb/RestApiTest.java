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
    private static HttpResponse<String> request(String method,String path,String body,boolean auth) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(base+path)).timeout(java.time.Duration.ofSeconds(10));
        if(auth) b.header("Authorization","Bearer "+TOKEN);
        if(body!=null) b.header("Content-Type","application/json");
        return client.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void check(boolean ok,String message) { checks++; if(!ok) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        Map<String,String> records=new HashMap<>();
        ExecutorService main=Executors.newSingleThreadExecutor(r -> new Thread(r,"test-world-thread"));
        RestApi.Database db=new RestApi.Database() {
            private void table(String name) {
                check(Thread.currentThread().getName().equals("test-world-thread"),"world thread confinement");
                if(!name.equals("test")) throw new RestApi.ApiException(404,"table_not_found","Unknown table.");
            }
            public List<String> tables() { table("test"); return List.of("test"); }
            public List<String> keys(String t) { table(t); return records.keySet().stream().sorted().toList(); }
            public String get(String t,String k) { table(t); if(!records.containsKey(k)) throw new RestApi.ApiException(404,"record_not_found","Missing record."); return records.get(k); }
            public void put(String t,String k,String v) { table(t); if(!records.containsKey(k) && records.size()>=27) throw new RestApi.ApiException(409,"table_full","Full."); records.put(k,v); }
            public void delete(String t,String k) { get(t,k); records.remove(k); }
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
        System.out.println("RestApi: all "+checks+" checks passed (real HTTP, authentication, CRUD, Unicode, limits, thread confinement, failure mapping).");
    }
}
