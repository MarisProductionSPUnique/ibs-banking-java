package com.ibs;
import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
final class SupportHubClient {
 private static final ObjectMapper JSON=new ObjectMapper();
 private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
 static final java.util.Set<String> APPS=java.util.Set.of("IBS_SUPPORT","IBS_GRAFANA","IBS_SPLUNK","API_MONITOR","SERVER_MONITOR","DB_MONITOR");
 static final java.util.Set<String> ROLES=java.util.Set.of("L1_SUPPORT","L2_SUPPORT","L3_SUPPORT");
 static JsonNode call(String operation,String app,Map<String,?> body){
  if(!APPS.contains(app))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
  String key=System.getenv(app+"_INTEGRATION_KEY");
  if(key==null||key.length()<32)throw unavailable();
  try{
   var request=HttpRequest.newBuilder(URI.create("https://support-access-hub.onrender.com/internal/"+operation+"/"+app)).timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+key).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
   var response=HTTP.send(request,HttpResponse.BodyHandlers.ofString());
   if(response.statusCode()==429)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
   if(response.statusCode()!=200)throw unavailable();
   var result=JSON.readTree(response.body());
   if(result==null||!result.path("allowed").isBoolean())throw unavailable();
   return result;
  }catch(InterruptedException e){Thread.currentThread().interrupt();throw unavailable();}
  catch(java.io.IOException|IllegalArgumentException e){throw unavailable();}
 }
 static ResponseStatusException unavailable(){return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Support authorization unavailable");}
 static long login(String app,String role,String username,String password){
  if(!ROLES.contains(role)||username==null||username.isBlank()||username.length()>100||password==null||password.isEmpty()||password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  var result=call("auth",app,Map.of("username",username,"password",password,"role_code",role));
  if(!result.path("allowed").booleanValue())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
  var id=result.path("user_id");
  if(!id.isIntegralNumber()||!id.canConvertToLong()||id.longValue()<=0||!username.equals(result.path("username").asText()))throw unavailable();
  return id.longValue();
 }
 static boolean allowed(String app,String role,long id){
  return ROLES.contains(role)&&call("access",app,Map.of("user_id",id,"role_code",role)).path("allowed").booleanValue();
 }
}
