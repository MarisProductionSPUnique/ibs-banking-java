package com.ibs;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class BeneficiaryAuthorizationTest {
 OracleAuthentication auth=mock(OracleAuthentication.class);
 AccessHubClient hub=mock(AccessHubClient.class);
 BeneficiaryService service=mock(BeneficiaryService.class);
 BankingApplication app=new BankingApplication(auth,hub,service);
 MockHttpServletRequest r=new MockHttpServletRequest();
 MockHttpServletResponse res=new MockHttpServletResponse();
 @BeforeEach void setup(){r.addHeader("X-IBS-Client","IBS-DEMO");}
 void session()throws Exception{
   var s=r.getSession();s.setAttribute("customerId",190L);s.setAttribute("userId",5L);
   s.setAttribute("accessHubId",4L);s.setAttribute("accessHubUsername","test");
   when(hub.allowed(new AccessHubClient.Identity(4L,"test"))).thenReturn(true);
   when(auth.mappedCustomer(4L)).thenReturn(Optional.of(new OracleAuthentication.Customer(5L,190L,"oracle")));
 }
 @Test void noSession(){assertEquals(401,assertThrows(ResponseStatusException.class,()->app.listBeneficiaries(r,res)).getStatusCode().value());verifyNoInteractions(service);}
 @Test void revoked()throws Exception{session();when(hub.allowed(any())).thenReturn(false);assertEquals(403,assertThrows(ResponseStatusException.class,()->app.blockBeneficiary(10,r,res)).getStatusCode().value());verifyNoInteractions(service);}
 @Test void mappedIdentity()throws Exception{session();when(service.list(190L)).thenReturn(List.of());app.listBeneficiaries(r,res);verify(service).list(190L);}
 @Test void changedMapping()throws Exception{session();when(auth.mappedCustomer(4L)).thenReturn(Optional.of(new OracleAuthentication.Customer(5L,191L,"oracle")));assertEquals(403,assertThrows(ResponseStatusException.class,()->app.verifyBeneficiary(10,r,res)).getStatusCode().value());verifyNoInteractions(service);}
 @Test void rejectInjectedCustomer()throws Exception{session();assertEquals(400,assertThrows(ResponseStatusException.class,()->app.addBeneficiary(Map.of("name","Test","account","Test","ifsc","TEST","customerId","191"),r,res)).getStatusCode().value());verifyNoInteractions(service);}
 @Test void addUsesSession()throws Exception{session();when(service.add(190L,"Test","A","IFSC")).thenReturn(12L);assertEquals("PENDING",app.addBeneficiary(Map.of("name","Test","account","A","ifsc","IFSC"),r,res).get("status"));verify(service).add(190L,"Test","A","IFSC");}
}
