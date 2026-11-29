package com.ibs;
import java.sql.*;
import java.util.Properties;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
public class OracleProbe {
    private static void check(String prefix,String sql) {
        long start=System.nanoTime();
        String url=System.getenv(prefix+"_DB_URL"), user=System.getenv(prefix+"_DB_USER"), password=System.getenv(prefix+"_DB_PASSWORD");
        if(url==null || url.isBlank() || user==null || user.isBlank() || password==null || password.isBlank()){
            System.out.println("IBS dependency probe "+prefix+" status=NOT_CONFIGURED");return;
        }
        if(prefix.equals("AUTH") && !user.equalsIgnoreCase("IBS_AUTH_RUNTIME")){
            System.out.println("IBS dependency probe AUTH status=UNEXPECTED_RUNTIME_USER");return;
        }
        Properties props=new Properties();
        props.setProperty("user",user);props.setProperty("password",password);
        props.setProperty("oracle.net.CONNECT_TIMEOUT","15000");props.setProperty("oracle.jdbc.ReadTimeout","30000");
        try(Connection c=DriverManager.getConnection(url,props);PreparedStatement s=c.prepareStatement(sql)){
            s.setQueryTimeout(5);
            try(ResultSet rs=s.executeQuery()){
                rs.next();
                System.out.println("IBS dependency probe "+prefix+" status=OK durationMs="+elapsed(start));
            }
        }catch(SQLException e){
            System.out.println("IBS dependency probe "+prefix+" status=FAILED SQLState="+e.getSQLState()+" code="+e.getErrorCode()+" durationMs="+elapsed(start));
        }
    }
    private static long elapsed(long start){return (System.nanoTime()-start)/1000000;}
    private static void hub(){
        long start=System.nanoTime();
        String url=System.getenv("ACCESSHUB_URL"),key=System.getenv("IBS_INTEGRATION_KEY");
        if(!"https://accesshub-povv.onrender.com".equals(url)||key==null||key.length()<32){
            System.out.println("IBS dependency probe ACCESSHUB status=NOT_CONFIGURED");return;
        }
        try{
            var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
            var request=HttpRequest.newBuilder(URI.create(url+"/internal/access/IBS")).timeout(Duration.ofSeconds(45))
                .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"__ibs_probe_no_grant__\",\"user_id\":9223372036854775807,\"role_code\":\"CUSTOMER\"}")).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==502 || response.statusCode()==503 || response.statusCode()==504){
                Thread.sleep(2000);
                response=client.send(request,HttpResponse.BodyHandlers.ofString());
            }
            boolean denied=response.statusCode()==200 && response.body().replaceAll("\\s","").equals("{\"allowed\":false}");
            System.out.println("IBS dependency probe ACCESSHUB status="+(denied?"OK_DENIED":"FAILED")+" http="+response.statusCode()+" durationMs="+elapsed(start));
        }catch(InterruptedException e){Thread.currentThread().interrupt();System.out.println("IBS dependency probe ACCESSHUB status=INTERRUPTED");}
        catch(Exception e){System.out.println("IBS dependency probe ACCESSHUB status=FAILED category="+e.getClass().getSimpleName()+" durationMs="+elapsed(start));}
    }
    public static void main(String[] args){
        DriverManager.setLoginTimeout(35);
        switch(args.length==0?"AUTH":args[0]){
            case "AUTH" -> check("AUTH","SELECT COUNT(*) FROM IBS_USER_APP.V_IBS_ACCESSHUB_IDENTITY WHERE accesshub_user_id=-1");
            case "BANK" -> check("BANK","SELECT COUNT(*) FROM IBS_APP.V_IBS_CUSTOMER_ACCOUNT WHERE customer_id=-1");
            case "ACCESSHUB" -> hub();
            default -> System.out.println("IBS dependency probe status=UNKNOWN_CHECK");
        }
    }
}
