package com.ibs;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
class DatabaseHealthAccessTest {
 @Test void anonymousCannotRunDatabaseProbe(){
  var response=new MockHttpServletResponse();
  var error=assertThrows(org.springframework.web.server.ResponseStatusException.class,()->new DatabaseHealthController().health(new MockHttpServletRequest(),response));
  assertEquals(401,error.getStatusCode().value());
  assertEquals("no-store",response.getHeader("Cache-Control"));
 }
}
