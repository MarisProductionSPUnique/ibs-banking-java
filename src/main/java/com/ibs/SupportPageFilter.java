package com.ibs;
import java.io.IOException;
import java.util.Map;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
@Component
public class SupportPageFilter extends OncePerRequestFilter {
 static final Map<String,String> PAGES=Map.of("/support.html","IBS_SUPPORT","/monitor.html","IBS_GRAFANA","/logs.html","IBS_SPLUNK","/servicedesk.html","IBS_SUPPORT");
 @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)throws ServletException,IOException{
  String path=req.getServletPath();
  String app=PAGES.get(path);
  if(app==null){chain.doFilter(req,res);return;}
  res.setHeader("Cache-Control","no-store");
  try{
   if(!SupportPortalController.authorized(req,"IBS_SUPPORT")){
    res.sendRedirect("/support-login.html");return;
   }
   if(!app.equals("IBS_SUPPORT")&&!SupportPortalController.authorized(req,app)){
    res.sendError(403,"Approved application access required");return;
   }
  }catch(ResponseStatusException e){res.sendError(e.getStatusCode().value(),"Support authorization unavailable");return;}
  chain.doFilter(req,res);
 }
}
