package com.runnershigh.service.observations.load;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.AbstractDataSource;
import static org.junit.jupiter.api.Assertions.*;

class LoadDataSourceMetricsTest {
    @SuppressWarnings("unchecked") static <T>T fake(Class<T> type,InvocationHandler handler){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);}
    @Test void forwardsTransactionsBatchResultsRowsAndFailuresWithoutKeepingBoundValues()throws Exception {
        var closes=new AtomicInteger();var next=new AtomicInteger();var rows=fake(ResultSet.class,(p,m,a)->m.getName().equals("next")?next.incrementAndGet()<=2:null);
        var statement=fake(PreparedStatement.class,(p,m,a)->switch(m.getName()){case "executeQuery"->rows;case "executeBatch"->new int[]{1,1};case "executeUpdate"->throw new SQLException("fixture");case "close"->{closes.incrementAndGet();yield null;}default->null;});
        var connection=fake(Connection.class,(p,m,a)->m.getName().equals("prepareStatement")?statement:null);
        DataSource source=new AbstractDataSource(){public Connection getConnection(){return connection;}public Connection getConnection(String u,String p){return connection;}};
        var metrics=new LoadDataSourceMetrics(source);assertSame(metrics,metrics.unwrap(LoadDataSourceMetrics.class));metrics.phase("intake");
        try(var c=metrics.getConnection();var s=c.prepareStatement("SELECT secret FROM fixture WHERE password=?")){s.setString(1,"not-for-logs");assertSame(c,s.getConnection());try(var r=s.executeQuery()){assertSame(s,r.getStatement());assertTrue(r.next());assertTrue(r.next());assertFalse(r.next());}s.addBatch();s.addBatch();assertArrayEquals(new int[]{1,1},s.executeBatch());assertThrows(SQLException.class,s::executeUpdate);c.commit();c.rollback();}
        String result=metrics.snapshot().toString();assertTrue(result.contains("batchLogicalStatements=2"));assertTrue(result.contains("rowsIteratedOrUpdated=2"));assertTrue(result.contains("connection.commit"));assertTrue(result.contains("connection.rollback"));assertTrue(result.contains("failures=1"));assertFalse(result.contains("not-for-logs"));assertEquals(1,closes.get());
    }
}
