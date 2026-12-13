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
 private final java.util.concurrent.Semaphore loginSlots = new java.util.concurrent.Semaphore(2);
 private long loginWindow = System.nanoTime();
 private int loginAttempts;
 public BankingApplication(OracleAuthentication authentication,AccessHubClient accessHub){this.authentication=authentication;this.accessHub=accessHub;}
 private synchronized boolean allowLogin(){
   long now=System.nanoTime();
   if(now-loginWindow>=60_000_000_000L){loginWindow=now;loginAttempts=0;}
   return ++loginAttempts<=20;
 }
 @PostMapping("/login") public Map<String,String> login(@RequestBody Map<String,String> b,HttpServletRequest r,HttpServletResponse response){
   check(r);
   String database=b.getOrDefault("database","supabase");
   if(!"oracle".equals(database)&&!"supabase".equals(database))
     throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose Oracle or Supabase");
   if(!allowLogin() || !loginSlots.tryAcquire())throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Try again later");
   try{
     var identity=accessHub.login(b.get("username"),b.get("password"));
     if("supabase".equals(database)){
       supabaseAccounts(identity.id());
       startCustomerSession(r,identity,database);
       return Map.of("customer",identity.username(),"bankingMode","SUPABASE_READ_ONLY");
     }
     var customer=authentication.mappedCustomer(identity.id())
       .orElseThrow(()->new ResponseStatusException(HttpStatus.FORBIDDEN,"No active customer mapping"));
     HttpSession session=startCustomerSession(r,identity,database);
     session.setAttribute("customerId",customer.customerId());
     session.setAttribute("userId",customer.userId());

     
     return Map.of("customer",customer.username(),"bankingMode","ORACLE_READ_ONLY");
   }catch(java.sql.SQLException e){
     throw unavailable("LOGIN",e,response);
   }finally{loginSlots.release();}
 }
 private HttpSession startCustomerSession(HttpServletRequest request,AccessHubClient.Identity identity,String database){
   HttpSession session=renewSession(request);
   session.setAttribute("accessHubId",identity.id());
   session.setAttribute("accessHubUsername",identity.username());
   session.setAttribute("database",database);
   return session;
 }
 private HttpSession renewSession(HttpServletRequest request){
   HttpSession old=request.getSession(false);
   if(old!=null)old.invalidate();
   HttpSession session=request.getSession(true);
   session.setMaxInactiveInterval(900);
   return session;
 }
 public record StaffLogin(String username, String password, String role) {}
 @PostMapping("/loans/staff/login")
 public Map<String,String> loanStaffLogin(@RequestBody StaffLogin input, HttpServletRequest request,
     HttpServletResponse response){
   check(request);
   response.setHeader("Cache-Control", "no-store");
   if(!"LOAN_OFFICER".equals(input.role()) && !"BRANCH_MANAGER".equals(input.role()))
     throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a loan staff role");
   if(!allowLogin() || !loginSlots.tryAcquire())
     throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Try again later");
   try {
     var identity=accessHub.login(input.username(),input.password(),input.role());
     var session=renewSession(request);
     session.setAttribute("loanStaffIdentity",identity);
     session.setAttribute("loanStaffRole",input.role());
     return Map.of("role",input.role());
   } finally {
     loginSlots.release();
   }
 }
 private List<Map<String,Object>> supabaseAccounts(long hubId){
   String query="select * from ibs_app.list_accesshub_customer_accounts(?)";
   List<Map<String,Object>> accounts=new ArrayList<>();
   try(var connection=openSupabaseConnection();var statement=connection.prepareStatement(query)){

     statement.setLong(1,hubId);
     statement.setQueryTimeout(5);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       while(rows.next()) accounts.add(Map.of("customerNumber",rows.getString("customer_number"),
         "customerName",rows.getString("customer_name"),"account",rows.getString("account_number"),
         "accountType",rows.getString("account_type"),"branch",rows.getString("branch_name"),
         "ifsc",rows.getString("ifsc"),"currency",rows.getString("currency"),
         "balance",rows.getBigDecimal("balance"),"status",rows.getString("status"),
         "openedAt",rows.getTimestamp("opened_at").toInstant().toString()));
     }
   }catch(java.sql.SQLException e){
     if("42501".equals(e.getSQLState())&&"Customer mapping unavailable".equals(e.getMessage().lines().findFirst().orElse("").replace("ERROR: ","")))
       throw new ResponseStatusException(HttpStatus.FORBIDDEN,"No active customer mapping");
     LOG.warn("event=SUPABASE_ACCOUNT_LOOKUP_FAILED SQLState={}",e.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Supabase accounts temporarily unavailable");
   }
   return accounts;
 }
 java.sql.Connection openSupabaseConnection() throws java.sql.SQLException {
   String url=System.getenv("IBS_CUSTOMER_JDBC_URL"),user=System.getenv("IBS_CUSTOMER_JDBC_USER"),password=System.getenv("IBS_CUSTOMER_JDBC_PASSWORD");
   if(url==null||url.isBlank()||user==null||password==null||password.isBlank())
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Supabase is not configured");
   return DiagnosticEvents.jdbc("SUPABASE_CONNECT", () -> java.sql.DriverManager.getConnection(url,user,password));
 }

 public record BeneficiaryInput(String name,String account,String ifsc){}
 @PostMapping("/beneficiaries")
 @ResponseStatus(HttpStatus.CREATED)
 public Map<String,Object> addBeneficiary(@RequestBody BeneficiaryInput input,HttpServletRequest request){
   check(request);
   long hubId=requireSupabaseCustomer(request);
   try(var connection=openSupabaseConnection();
       var statement=connection.prepareStatement("select ibs_app.add_accesshub_beneficiary(?,?,?,?)")){
     statement.setLong(1,hubId);
     statement.setString(2,input.name());
     statement.setString(3,input.account());
     statement.setString(4,input.ifsc());
     statement.setQueryTimeout(5);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       if(!rows.next()) throw new java.sql.SQLException("Missing beneficiary result");
       return Map.of("id",rows.getLong(1),"status","PENDING");
     }
   }catch(java.sql.SQLException error){
     if("42501".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Beneficiary registration unavailable");
     if("22023".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter an active internal account and matching IFSC");
     if("23505".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.CONFLICT,"Beneficiary already exists");
     LOG.warn("event=SUPABASE_BENEFICIARY_CREATE_FAILED SQLState={}",error.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Beneficiary registration temporarily unavailable");
   }
 }
 @PostMapping("/beneficiaries/{id}/verify")
 public Map<String,String> verifyBeneficiary(@PathVariable long id,HttpServletRequest request){
   check(request);
   long hubId=requireSupabaseCustomer(request);
   try(var connection=openSupabaseConnection();
       var statement=connection.prepareStatement("select ibs_app.verify_accesshub_beneficiary(?,?)")){
     statement.setLong(1,hubId);
     statement.setLong(2,id);
     statement.setQueryTimeout(5);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       if(!rows.next()) throw new java.sql.SQLException("Missing verification result");
       return Map.of("status",rows.getString(1));
     }
   }catch(java.sql.SQLException error){
     if("42501".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Beneficiary access unavailable");
     if("22023".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.CONFLICT,"Beneficiary is no longer pending or is unavailable");
     LOG.warn("event=SUPABASE_BENEFICIARY_VERIFY_FAILED SQLState={}",error.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Beneficiary verification temporarily unavailable");
   }
 }

 @GetMapping("/beneficiaries")
 public List<Map<String,Object>> beneficiaries(HttpServletRequest request,HttpServletResponse response){
   response.setHeader("Cache-Control","no-store");
   long hubId=requireSupabaseCustomer(request);
   return listBeneficiaries(hubId);
 }
 long requireSupabaseCustomer(HttpServletRequest request){
   HttpSession session=request.getSession(false);
   if(session==null || !(session.getAttribute("accessHubId") instanceof Long hubId)
      || !(session.getAttribute("accessHubUsername") instanceof String hubName))
     throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Login required");
   if(!accessHub.allowed(new AccessHubClient.Identity(hubId,hubName))){
     session.invalidate();
     throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Access no longer active");
   }
   if(!"supabase".equals(session.getAttribute("database")))
     throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Choose Supabase when signing in to use this service");
   return hubId;
 }
 private List<Map<String,Object>> listBeneficiaries(long hubId){
   List<Map<String,Object>> beneficiaries=new ArrayList<>();
   try(var connection=openSupabaseConnection();
       var statement=connection.prepareStatement("select * from ibs_app.list_accesshub_beneficiaries(?)")){
     statement.setLong(1,hubId);
     statement.setQueryTimeout(5);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       while(rows.next()) beneficiaries.add(Map.of(
         "id",rows.getLong("beneficiary_id"),"name",rows.getString("name"),
         "account",rows.getString("account_reference"),"status",rows.getString("status")));
     }
   }catch(java.sql.SQLException error){
     if("42501".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Beneficiary access unavailable");
     LOG.warn("event=SUPABASE_BENEFICIARY_LOOKUP_FAILED SQLState={}",error.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Saved beneficiaries temporarily unavailable");
   }
   return beneficiaries;
 }

 @PostMapping("/logout") public Map<String,String> logout(HttpServletRequest r){check(r);HttpSession s=r.getSession(false);if(s!=null)s.invalidate();return Map.of("status","LOGGED_OUT");}
 @GetMapping("/accounts") public List<Map<String,Object>> accounts(HttpServletRequest r, HttpServletResponse response){
   response.setHeader("Cache-Control","no-store");
   HttpSession session=r.getSession(false);
   if(session==null || !(session.getAttribute("accessHubId") instanceof Long hubId) || !(session.getAttribute("accessHubUsername") instanceof String hubName))
     throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Login required");
   if(!accessHub.allowed(new AccessHubClient.Identity(hubId,hubName))){session.invalidate();throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Access no longer active");}
   if("supabase".equals(session.getAttribute("database")))return supabaseAccounts(hubId);
   if(!(session.getAttribute("customerId") instanceof Long customerId) || !(session.getAttribute("userId") instanceof Long oracleId))
     throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Login required");
   try {
     var mapped=authentication.mappedCustomer(hubId);
     if(mapped.isEmpty() || mapped.get().customerId()!=customerId || mapped.get().userId()!=oracleId){session.invalidate();throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Identity mapping changed");}
   }catch(java.sql.SQLException e){throw unavailable("IDENTITY",e,response);}
   String url=System.getenv("BANK_DB_URL"), user=System.getenv("BANK_DB_USER"), password=System.getenv("BANK_DB_PASSWORD");
   if(url==null||user==null||password==null||password.isBlank())
     throw unavailable("ACCOUNTS",new java.sql.SQLException("Missing configuration","08001"),response);
   java.util.Properties props=new java.util.Properties();
   props.setProperty("user",user);props.setProperty("password",password);
   props.setProperty("oracle.net.CONNECT_TIMEOUT","15000");props.setProperty("oracle.jdbc.ReadTimeout","30000");
   String sql="SELECT customer_number, full_name, account_number, type_name, branch_name, ifsc_code, currency_code, available_balance, account_status, opened_at FROM IBS_APP.V_IBS_CUSTOMER_ACCOUNT WHERE customer_id = ?";
   List<Map<String,Object>> rows=new ArrayList<>();
   try(var conn=DiagnosticEvents.jdbc("ORACLE_CONNECT", () -> java.sql.DriverManager.getConnection(url,props));var stmt=conn.prepareStatement(sql)){
     stmt.setLong(1,customerId);stmt.setQueryTimeout(5);
     try(var rs=DiagnosticEvents.jdbc("SQL_QUERY", stmt::executeQuery)){
       while(rs.next()) rows.add(Map.of("customerNumber",rs.getString(1),"customerName",rs.getString(2),"account",rs.getString(3),"accountType",rs.getString(4),"branch",rs.getString(5),"ifsc",rs.getString(6),"currency",rs.getString(7),"balance",rs.getBigDecimal(8),"status",rs.getString(9),"openedAt",rs.getTimestamp(10).toLocalDateTime().toString()));
     }
   }catch(java.sql.SQLException e){
     throw unavailable("ACCOUNTS",e,response);
   }
   return rows;
 }
 @GetMapping("/transactions")
 public List<Map<String,Object>> transactions(@RequestParam String account,HttpServletRequest request,HttpServletResponse response){
   response.setHeader("Cache-Control","no-store");
   long hubId=requireSupabaseCustomer(request);
   List<Map<String,Object>> result=new ArrayList<>();
   try(var connection=openSupabaseConnection();
       var statement=connection.prepareStatement("select * from ibs_app.list_accesshub_transactions(?,?)")){
     statement.setLong(1,hubId);
     statement.setString(2,account);
     statement.setQueryTimeout(5);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       while(rows.next()){
         Map<String,Object> transaction=new LinkedHashMap<>();
         transaction.put("reference",rows.getString("reference"));
         transaction.put("type",rows.getString("transaction_type"));
         transaction.put("amount",rows.getBigDecimal("amount"));
         transaction.put("direction",rows.getString("direction"));
         transaction.put("status",rows.getString("status"));
         var posted=rows.getTimestamp("posted_at");
         transaction.put("postedAt",posted==null?null:posted.toInstant().toString());
         result.add(transaction);
       }
     }
   }catch(java.sql.SQLException error){
     if("42501".equals(error.getSQLState()))
       throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Account unavailable");
     LOG.warn("event=SUPABASE_TRANSACTION_LOOKUP_FAILED SQLState={}",error.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Transaction history temporarily unavailable");
   }
   return result;
 }

 @GetMapping(value="/statement",produces="application/json")
 public String statement(@RequestParam String account,@RequestParam java.time.LocalDate from,
     @RequestParam java.time.LocalDate to,HttpServletRequest request,HttpServletResponse response){
   response.setHeader("Cache-Control","no-store");
   long hubId=requireSupabaseCustomer(request);
   try(var connection=openSupabaseConnection();
       var query=connection.prepareStatement("select ibs_app.get_accesshub_statement(?,?,?,?)")){
     query.setLong(1,hubId);
     query.setString(2,account);
     query.setObject(3,from);
     query.setObject(4,to);
     query.setQueryTimeout(10);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", query::executeQuery)){
       if(rows.next())return rows.getString(1);
       throw new java.sql.SQLException("Missing statement");
     }
   }catch(java.sql.SQLException error){
     if("22023".equals(error.getSQLState()))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid statement date range");
     if("42501".equals(error.getSQLState()))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Account unavailable");
     LOG.warn("event=SUPABASE_STATEMENT_FAILED SQLState={}",error.getSQLState());
     throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Statement temporarily unavailable");
   }
 }

 public record TransferInput(String account,Long beneficiaryId,BigDecimal amount,String requestKey){}
 @PostMapping("/transfer")
 public Map<String,Object> transfer(@RequestBody TransferInput input,HttpServletRequest request){
   check(request);
   long hubId=requireSupabaseCustomer(request);
   if(input.account()==null||input.beneficiaryId()==null||input.amount()==null||input.requestKey()==null)
     throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Account, beneficiary, amount and request key are required");
   try(var connection=openSupabaseConnection();
       var statement=connection.prepareStatement("select * from ibs_app.submit_customer_transfer(?,?,?, ?,?)")){
     statement.setLong(1,hubId);
     statement.setString(2,input.account());
     statement.setLong(3,input.beneficiaryId());
     statement.setBigDecimal(4,input.amount());
     statement.setString(5,input.requestKey());
     statement.setQueryTimeout(12);
     try(var rows=DiagnosticEvents.jdbc("SQL_QUERY", statement::executeQuery)){
       if(!rows.next())throw new java.sql.SQLException("Missing transfer result");
       return Map.of("reference",rows.getString("reference"),"status",rows.getString("status"));
     }
   }catch(java.sql.SQLException error){
     throw switch(Objects.toString(error.getSQLState(),"")){
       case "42501" -> new ResponseStatusException(HttpStatus.FORBIDDEN,"Transfer access unavailable");
       case "22023" -> new ResponseStatusException(HttpStatus.BAD_REQUEST,"Check the account, beneficiary, balance and transfer limits");
       case "23505" -> new ResponseStatusException(HttpStatus.CONFLICT,"Transfer request conflicts with an existing request");
       default -> {
         LOG.warn("event=SUPABASE_TRANSFER_FAILED SQLState={}",error.getSQLState());
         yield new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Transfer result unavailable");
       }
     };
   }
 }
}
