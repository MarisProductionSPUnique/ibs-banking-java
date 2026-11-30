package com.ibs;
import java.sql.*;
import java.util.*;
import java.math.BigDecimal;
import org.springframework.stereotype.Service;
@Service
public class FundTransferService {
 public Map<String,Object> transfer(long customer,String source,long beneficiary,BigDecimal amount,String key)throws SQLException {
   String url=System.getenv("BANK_DB_URL"),user=System.getenv("BANK_DB_USER"),password=System.getenv("BANK_DB_PASSWORD");
   if(url==null||!"IBS_BANK_RUNTIME".equalsIgnoreCase(user)||password==null||password.isBlank())throw new SQLException("Missing runtime configuration","08001");
   Properties props=new Properties();props.setProperty("user",user);props.setProperty("password",password);
   props.setProperty("oracle.net.CONNECT_TIMEOUT","15000");props.setProperty("oracle.jdbc.ReadTimeout","30000");
   try(Connection c=DriverManager.getConnection(url,props)){
     c.setAutoCommit(false);
     try{
       Map<String,Object> result;
       try(CallableStatement s=c.prepareCall("{call IBS_APP.PKG_IBS_CUSTOMER_TRANSFER.TRANSFER_FUNDS(?,?,?,?,?,?,?,?)}")){
         s.setQueryTimeout(15);
         s.setLong(1,customer);s.setString(2,source);s.setLong(3,beneficiary);s.setBigDecimal(4,amount);s.setString(5,key);
         s.registerOutParameter(6,Types.NUMERIC);s.registerOutParameter(7,Types.VARCHAR);s.registerOutParameter(8,Types.VARCHAR);
         s.execute();
         long id=s.getLong(6);String ref=s.getString(7),status=s.getString(8);
         if(id<=0||ref==null||ref.isBlank()||!"SUCCESS".equals(status))throw new SQLException("Unexpected transfer result");
         result=Map.of("transferId",id,"reference",ref,"status",status,"amount",amount.toPlainString());
       }
       try{c.commit();}catch(SQLException e){throw new SQLException("Commit outcome unknown","08007",e);}
       return result;
     }catch(SQLException|RuntimeException e){try{c.rollback();}catch(SQLException rollback){e.addSuppressed(rollback);}throw e;}
   }
 }
}
