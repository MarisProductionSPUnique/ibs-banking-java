package com.ibs;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import jakarta.servlet.http.*;
import java.util.*;
import java.math.BigDecimal;
@SpringBootApplication
@RestController
@RequestMapping("/api")
public class BankingApplication {
 public static void main(String[] args){SpringApplication.run(BankingApplication.class,args);}
 void check(HttpServletRequest r){if(!"IBS-DEMO".equals(r.getHeader("X-IBS-Client")))throw new ResponseStatusException(HttpStatus.FORBIDDEN);}
 @GetMapping("/health") public Map<String,String> health(){return Map.of("status","UP","database","DEFERRED","application","IBS Banking");}
 private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(BankingApplication.class);
 private static ResponseStatusException unavailable(String operation, java.sql.SQLException e, HttpServletResponse response){
   String state=e.getSQLState();
   int code=e.getErrorCode();
   String category=e instanceof java.sql.SQLTimeoutException || code==1013 || code==12170 ? "TIMEOUT" :
     code==1017 || code==28000 || code==28001 ? "AUTH_CONFIGURATION" :
     e instanceof java.sql.SQLRecoverableException || (state!=null && state.startsWith("08")) ? "CONNECTIVITY" : "DATABASE_ERROR";
   String incident=UUID.randomUUID().toString();
   LOG.warn("event=ORACLE_UNAVAILABLE operation={} category={} reference={} SQLState={} code={}",operation,category,incident,state,code);
   response.setHeader("X-IBS-Error-Reference",incident);
   response.setHeader("Cache-Control","no-store");
   response.setHeader("Retry-After","30");
   return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Database temporarily unavailable");
 }
 private final OracleAuthentication authentication;
 private final AccessHubClient accessHub;
 private final BeneficiaryService beneficiaries;
 private final FundTransferService transfers;
 private final java.util.concurrent.Semaphore transferSlots=new java.util.concurrent.Semaphore(2);
 private final java.util.concurrent.Semaphore loginSlots = new java.util.concurrent.Semaphore(2);
 private long loginWindow = System.nanoTime();
 private int loginAttempts;
 public BankingApplication(OracleAuthentication authentication,AccessHubClient accessHub,BeneficiaryService beneficiaries,FundTransferService transfers){this.authentication=authentication;this.accessHub=accessHub;this.beneficiaries=beneficiaries;this.transfers=transfers;}
 private synchronized boolean allowLogin(){
   long now=System.nanoTime();
   if(now-loginWindow>=60_000_000_000L){loginWindow=now;loginAttempts=0;}
   return ++loginAttempts<=20;
 }
 @PostMapping("/login") public Map<String,String> login(@RequestBody Map<String,String> b,HttpServletRequest r,HttpServletResponse response){
   check(r);
   if(!allowLogin() || !loginSlots.tryAcquire())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Try again later");
   try{
     var identity=accessHub.login(b.get("username"),b.get("password"));
     var customer=authentication.mappedCustomer(identity.id())
       .orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"No active customer mapping"));
     HttpSession old=r.getSession(false);if(old!=null)old.invalidate();
     HttpSession session=r.getSession(true);
     session.setMaxInactiveInterval(900);
     session.setAttribute("customerId",customer.customerId());
     session.setAttribute("userId",customer.userId());
     session.setAttribute("accessHubId",identity.id());
     session.setAttribute("accessHubUsername",identity.username());
     
     return Map.of("customer",customer.username(),"bankingMode","ORACLE_BENEFICIARIES");
   }catch(java.sql.SQLException e){
     throw unavailable("LOGIN",e,response);
   }finally{loginSlots.release();}
 }
 @PostMapping("/logout") public Map<String,String> logout(HttpServletRequest r){check(r);HttpSession s=r.getSession(false);if(s!=null)s.invalidate();return Map.of("status","LOGGED_OUT");}
 private long requireCustomer(HttpServletRequest r,HttpServletResponse response){
   response.setHeader("Cache-Control","no-store");
   HttpSession session=r.getSession(false);
   if(session==null || !(session.getAttribute("customerId") instanceof Long customerId) || !(session.getAttribute("accessHubId") instanceof Long hubId) || !(session.getAttribute("accessHubUsername") instanceof String hubName) || !(session.getAttribute("userId") instanceof Long oracleId))
     throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Login required");
   if(!accessHub.allowed(new AccessHubClient.Identity(hubId,hubName))){session.invalidate();throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Access no longer active");}
   try {
     var mapped=authentication.mappedCustomer(hubId);
     if(mapped.isEmpty() || mapped.get().customerId()!=customerId || mapped.get().userId()!=oracleId){session.invalidate();throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Identity mapping changed");}
   }catch(java.sql.SQLException e){throw unavailable("IDENTITY",e,response);}
   return customerId;
 }
 @GetMapping("/accounts") public List<Map<String,Object>> accounts(HttpServletRequest r, HttpServletResponse response){
   long customerId=requireCustomer(r,response);
   String url=System.getenv("BANK_DB_URL"), user=System.getenv("BANK_DB_USER"), password=System.getenv("BANK_DB_PASSWORD");
   if(url==null||user==null||password==null||password.isBlank())
     throw unavailable("ACCOUNTS",new java.sql.SQLException("Missing configuration","08001"),response);
   java.util.Properties props=new java.util.Properties();
   props.setProperty("user",user);props.setProperty("password",password);
   props.setProperty("oracle.net.CONNECT_TIMEOUT","15000");props.setProperty("oracle.jdbc.ReadTimeout","30000");
   String sql="SELECT customer_number, full_name, account_number, type_name, branch_name, ifsc_code, currency_code, available_balance, account_status, opened_at FROM IBS_APP.V_IBS_CUSTOMER_ACCOUNT WHERE customer_id = ?";
   List<Map<String,Object>> rows=new ArrayList<>();
   try(var conn=java.sql.DriverManager.getConnection(url,props);var stmt=conn.prepareStatement(sql)){
     stmt.setLong(1,customerId);stmt.setQueryTimeout(5);
     try(var rs=stmt.executeQuery()){
       while(rs.next()) rows.add(Map.of("customerNumber",rs.getString(1),"customerName",rs.getString(2),"account",rs.getString(3),"accountType",rs.getString(4),"branch",rs.getString(5),"ifsc",rs.getString(6),"currency",rs.getString(7),"balance",rs.getBigDecimal(8),"status",rs.getString(9),"openedAt",rs.getTimestamp(10).toLocalDateTime().toString()));
     }
   }catch(java.sql.SQLException e){
     throw unavailable("ACCOUNTS",e,response);
   }
   return rows;
 }
 private ResponseStatusException beneficiaryError(java.sql.SQLException e,HttpServletResponse response){
   return switch(e.getErrorCode()){
     case 20501 -> new ResponseStatusException(HttpStatus.FORBIDDEN,"Customer unavailable");
     case 20502 -> new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid beneficiary details");
     case 20503,20504 -> new ResponseStatusException(HttpStatus.CONFLICT,"Duplicate beneficiary or invalid state");
     case 20506,20507 -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Beneficiary unavailable");
     default -> unavailable("BENEFICIARY",e,response);
   };
 }
 @GetMapping("/beneficiaries")
 public List<Map<String,Object>> listBeneficiaries(HttpServletRequest r,HttpServletResponse response){
   long id=requireCustomer(r,response);
   try{return beneficiaries.list(id);}catch(java.sql.SQLException e){throw beneficiaryError(e,response);}
 }
 @PostMapping(value="/beneficiaries",consumes="application/json")
 public Map<String,Object> addBeneficiary(@RequestBody Map<String,String> body,HttpServletRequest r,HttpServletResponse response){
   check(r);
   if(!body.keySet().equals(Set.of("name","account","ifsc")))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid beneficiary input");
   long id=requireCustomer(r,response);
   try{return Map.of("beneficiaryId",beneficiaries.add(id,body.get("name"),body.get("account"),body.get("ifsc")),"status","PENDING");}
   catch(java.sql.SQLException e){throw beneficiaryError(e,response);}
 }
 @PostMapping(value="/beneficiaries/{id}/verify",consumes="application/json")
 public Map<String,String> verifyBeneficiary(@PathVariable long id,HttpServletRequest r,HttpServletResponse response){
   check(r);long customer=requireCustomer(r,response);
   try{return Map.of("status",beneficiaries.verify(customer,id));}catch(java.sql.SQLException e){throw beneficiaryError(e,response);}
 }
 @PostMapping(value="/beneficiaries/{id}/block",consumes="application/json")
 public Map<String,String> blockBeneficiary(@PathVariable long id,HttpServletRequest r,HttpServletResponse response){
   check(r);long customer=requireCustomer(r,response);
   try{beneficiaries.block(customer,id);return Map.of("status","BLOCKED");}catch(java.sql.SQLException e){throw beneficiaryError(e,response);}
 }
 @PostMapping(value="/transfer",consumes="application/json")
 public Map<String,Object> transfer(@RequestBody Map<String,String> body,HttpServletRequest r,HttpServletResponse response){
   check(r);
   if(!body.keySet().equals(Set.of("sourceAccount","beneficiaryId","amount","requestKey")))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid transfer fields");
   String source=body.get("sourceAccount"),key=body.get("requestKey"),raw=body.get("amount"),id=body.get("beneficiaryId");
   if(source==null||source.isBlank()||source.length()>24||key==null||!key.matches("[0-9a-fA-F]{32}")||raw==null||!raw.matches("[0-9]{1,16}(\\.[0-9]{1,2})?")||id==null||!id.matches("[1-9][0-9]{0,11}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid transfer input");
   BigDecimal amount=new BigDecimal(raw);
   if(amount.signum()<=0)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid amount");
   if(!transferSlots.tryAcquire())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Transfer service busy");
   try{
     long customer=requireCustomer(r,response);
     return transfers.transfer(customer,source,Long.parseLong(id),amount,key);
   }catch(java.sql.SQLException e){
     int code=e.getErrorCode();
     if(code==20601)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid transfer input");
     if(code==20602)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Customer unavailable");
     if(code==20610)throw new ResponseStatusException(HttpStatus.CONFLICT,"Account, beneficiary or configuration unavailable");
     if(Set.of(20603,20604,20605,20606,20607,20608,20301,20302,20303,20304,20305).contains(code))throw new ResponseStatusException(HttpStatus.CONFLICT,"Transfer rejected or request conflict");
     throw unavailable("TRANSFER",e,response);
   }finally{transferSlots.release();}
 }
 @RequestMapping("/transactions") public void disabled(){throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Unavailable in read-only banking mode");}
}
