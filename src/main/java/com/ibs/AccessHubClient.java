package com.ibs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AccessHubClient {
    public record Identity(long id, String username) {}
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
    public AccessHubClient(ObjectMapper json) { this.json=json; }
    private ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Access validation unavailable"); }
    private JsonNode call(String path, Map<String,?> body) {
        String key=System.getenv("IBS_INTEGRATION_KEY");
        String url=System.getenv("ACCESSHUB_URL");
        if(key==null || key.length()<32 || !"https://accesshub-povv.onrender.com".equals(url)) throw unavailable();
        try {
            var request=HttpRequest.newBuilder(URI.create(url+path)).timeout(Duration.ofSeconds(45))
                .header("Authorization","Bearer "+key).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());
            // Retry only the read-only authorization check, never password authentication.
            if(path.equals("/internal/access/IBS") && (response.statusCode()==502 || response.statusCode()==503 || response.statusCode()==504)){
                response=http.send(request,HttpResponse.BodyHandlers.ofString());
            }
            if(response.statusCode()==429) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Try again later");
            if(response.statusCode()!=200) throw unavailable();
            return json.readTree(response.body());
        } catch(InterruptedException ex) { Thread.currentThread().interrupt(); throw unavailable(); }
          catch(java.io.IOException | IllegalArgumentException ex) { org.slf4j.LoggerFactory.getLogger(AccessHubClient.class).warn("AccessHub request failed category={}",ex.getClass().getSimpleName()); throw unavailable(); }
    }
    public Identity login(String username,String password) {
        return login(username, password, "CUSTOMER");
    }
    public Identity login(String username,String password,String role) {
        if(username==null || username.isBlank() || username.length()>40 || password==null || password.isEmpty() || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid credentials or access");
        var result=call("/internal/auth/IBS",Map.of("login",username,"password",password,"role_code",role));
        if(result==null || !result.path("authenticated").isBoolean() || !result.path("allowed").isBoolean()) throw unavailable();
        if(!result.path("authenticated").booleanValue() || !result.path("allowed").booleanValue()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid credentials or access");
        var id=result.path("user_id"); var name=result.path("username");
        if(!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue()<=0 || !name.isTextual() || !username.equals(name.textValue())) throw unavailable();
        return new Identity(id.longValue(),name.textValue());
    }
    public boolean allowed(Identity identity) {
        return allowed(identity, "CUSTOMER");
    }
    public boolean allowed(Identity identity,String role) {
        var result=call("/internal/access/IBS",Map.of("username",identity.username(),"user_id",identity.id(),"role_code",role));
        if(result==null || !result.path("allowed").isBoolean()) throw unavailable();
        return result.path("allowed").booleanValue();
    }
}
