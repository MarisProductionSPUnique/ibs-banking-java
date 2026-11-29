package com.ibs;
import java.sql.*;
import java.util.Optional;
import org.springframework.stereotype.Service;
@Service
public class OracleAuthentication {
    public record Customer(long userId,long customerId,String username) {}
    public Optional<Customer> mappedCustomer(long accessHubId) throws SQLException {
        String url=System.getenv("AUTH_DB_URL"), user=System.getenv("AUTH_DB_USER"), secret=System.getenv("AUTH_DB_PASSWORD");
        if(url==null || user==null || secret==null || secret.isBlank()) throw new SQLException("Authentication database not configured","08001");
        var props=new java.util.Properties();
        props.setProperty("user",user);props.setProperty("password",secret);
        props.setProperty("oracle.net.CONNECT_TIMEOUT","15000");props.setProperty("oracle.jdbc.ReadTimeout","30000");
        String sql="SELECT oracle_user_id, customer_id, oracle_username FROM IBS_USER_APP.V_IBS_ACCESSHUB_IDENTITY WHERE accesshub_user_id=?";
        try(var conn=DriverManager.getConnection(url,props);var stmt=conn.prepareStatement(sql)){
            stmt.setLong(1,accessHubId);stmt.setQueryTimeout(5);
            try(var rs=stmt.executeQuery()){
                if(!rs.next()) return Optional.empty();
                var customer=new Customer(rs.getLong(1),rs.getLong(2),rs.getString(3));
                if(rs.next() || customer.userId()<=0 || customer.customerId()<=0 || customer.username()==null) throw new SQLException("Invalid identity mapping");
                return Optional.of(customer);
            }
        }
    }
}
