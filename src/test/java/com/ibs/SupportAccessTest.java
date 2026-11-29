package com.ibs;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
class SupportAccessTest {
 @Test void anonymousPagesRedirect() throws Exception {
  for(String path:SupportPageFilter.PAGES.keySet()){
   var request=new MockHttpServletRequest("GET",path);request.setServletPath(path);
   var response=new MockHttpServletResponse();
   new SupportPageFilter().doFilter(request,response,new MockFilterChain());
   assertEquals(302,response.getStatus());assertEquals("/support-login.html",response.getRedirectedUrl());
  }
 }
 @Test void customerSessionIsNotSupportSession(){
  var request=new MockHttpServletRequest();request.getSession().setAttribute("customerId","C1");
  assertFalse(SupportPortalController.authorized(request));
 }
 @Test void expiredSupportSessionDenied(){
  var request=new MockHttpServletRequest();var session=request.getSession();
  session.setAttribute("supportUser",1L);session.setAttribute("supportRole","L2_SUPPORT");session.setAttribute("supportUntil",0L);
  assertFalse(SupportPortalController.authorized(request));
 }
 @Test void oldSharedKeyCannotAuthorizeLogs(){
  var request=new MockHttpServletRequest();request.addHeader("X-Support-Key","old-key");
  assertThrows(org.springframework.web.server.ResponseStatusException.class,()->new SupportLogController().logs(request,"","","","",""));
 }
 @Test void customerPagePassesFilter() throws Exception {
  var request=new MockHttpServletRequest("GET","/");request.setServletPath("/");
  var response=new MockHttpServletResponse();var chain=new MockFilterChain();
  new SupportPageFilter().doFilter(request,response,chain);
  assertSame(request,chain.getRequest());
 }
}
