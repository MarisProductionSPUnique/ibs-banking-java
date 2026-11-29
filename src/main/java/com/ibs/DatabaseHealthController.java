package com.ibs;
import java.sql.*;
import java.util.*;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
@RestController
@RequestMapping("/api/support")
public class DatabaseHealthController {
 private final Semaphore slots=new Semaphore(1);
 @GetMapping("/database-health")
 public Map<String,Object> health(HttpServletRequest req,HttpServletResponse res){
  res.setHeader("Cache-Control","no-store");
  if(!SupportPortalController.authorized(req,"DB_MONITOR"))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  if(!slots.tryAcquire())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
  try{return Map.of("application","IBS","timestamp",Instant.now().toString(),"scope","Read-only Oracle runtime connectivity, not database-wide performance","checks",List.of(probe("AUTH"),probe("BANK")));}
  finally{slots.release();}
 }
 private Map<String,Object> probe(String prefix){
  String url=System.getenv(prefix+"_DB_URL"),user=System.getenv(prefix+"_DB_USER"),password=System.getenv(prefix+"_DB_PASSWORD");
  if(url==null||url.isBlank()||user==null||user.isBlank()||password==null||password.isBlank())return Map.of("dependency",prefix,"status","NOT_CONFIGURED");
  if(prefix.equals("AUTH")&&!user.equalsIgnoreCase("IBS_AUTH_RUNTIME"))return Map.of("dependency",prefix,"status","UNEXPECTED_RUNTIME_USER");
  long start=System.nanoTime();
  var props=new Properties();props.setProperty("user",user);props.setProperty("password",password);props.setProperty("oracle.net.CONNECT_TIMEOUT","5000");props.setProperty("oracle.jdbc.ReadTimeout","5000");
  try(Connection c=DriverManager.getConnection(url,props);PreparedStatement s=c.prepareStatement("SELECT 1 FROM DUAL")){
   s.setQueryTimeout(3);
   try(ResultSet rs=s.executeQuery()){return Map.of("dependency",prefix,"status",rs.next()&&rs.getInt(1)==1?"UP":"UNKNOWN","durationMs",(System.nanoTime()-start)/1000000);}
  }catch(SQLException e){return Map.of("dependency",prefix,"status","UNAVAILABLE","durationMs",(System.nanoTime()-start)/1000000);}
 }
}
