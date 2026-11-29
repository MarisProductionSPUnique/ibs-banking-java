package com.ibs;
import java.sql.*;
import java.util.*;
import org.springframework.stereotype.Service;
@Service
public class BeneficiaryService {
 private static final String PKG="IBS_APP.PKG_IBS_CUSTOMER_BENEFICIARY.";
 private Connection connect() throws SQLException {
   String url=System.getenv("BANK_DB_URL"),user=System.getenv("BANK_DB_USER"),password=System.getenv("BANK_DB_PASSWORD");
   if(url==null||!"IBS_BANK_RUNTIME".equalsIgnoreCase(user)||password==null||password.isBlank())throw new SQLException("Missing runtime configuration","08001");
   Properties p=new Properties();p.setProperty("user",user);p.setProperty("password",password);
   p.setProperty("oracle.net.CONNECT_TIMEOUT","15000");p.setProperty("oracle.jdbc.ReadTimeout","30000");
   return DriverManager.getConnection(url,p);
 }
 public List<Map<String,Object>> list(long customer) throws SQLException {
   try(Connection c=connect();CallableStatement s=c.prepareCall("{call "+PKG+"LIST_BENEFICIARIES(?,?)}")){
     s.setQueryTimeout(10);s.setLong(1,customer);s.registerOutParameter(2,Types.REF_CURSOR);s.execute();
     List<Map<String,Object>> rows=new ArrayList<>();
     try(ResultSet rs=(ResultSet)s.getObject(2)){
       while(rs.next()){
         Map<String,Object> row=new LinkedHashMap<>();
         row.put("id",rs.getLong(1));row.put("name",rs.getString(2));row.put("account",rs.getString(3));
         row.put("ifsc",rs.getString(4));row.put("status",rs.getString(5));
         rows.add(row);
       }
     }
     return rows;
   }
 }
 @FunctionalInterface interface Transaction<T>{T run(Connection c)throws SQLException;}
 private <T> T write(Transaction<T> operation)throws SQLException{
   try(Connection c=connect()){
     c.setAutoCommit(false);
     try{T result=operation.run(c);c.commit();return result;}
     catch(SQLException|RuntimeException e){try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}throw e;}
   }
 }
 public long add(long customer,String name,String account,String ifsc)throws SQLException{
   return write(c->{try(CallableStatement s=c.prepareCall("{call "+PKG+"ADD_BENEFICIARY(?,?,?,?,?)}")){
     s.setQueryTimeout(10);s.setLong(1,customer);s.setString(2,name);s.setString(3,account);s.setString(4,ifsc);
     s.registerOutParameter(5,Types.NUMERIC);s.execute();return s.getLong(5);
   }});
 }
 public String verify(long customer,long id)throws SQLException{
   return write(c->{try(CallableStatement s=c.prepareCall("{call "+PKG+"VERIFY_BENEFICIARY(?,?,?)}")){
     s.setQueryTimeout(10);s.setLong(1,customer);s.setLong(2,id);s.registerOutParameter(3,Types.VARCHAR);s.execute();return s.getString(3);
   }});
 }
 public void block(long customer,long id)throws SQLException{
   write(c->{try(CallableStatement s=c.prepareCall("{call "+PKG+"BLOCK_BENEFICIARY(?,?)}")){
     s.setQueryTimeout(10);s.setLong(1,customer);s.setLong(2,id);s.execute();return null;
   }});
 }
}
