package io.agentstudio.platform;

import com.zaxxer.hikari.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigurationFreezePoolTest {
    @Test void concurrentFreezeBorrowsOnlyAfterOuterConnectionIsReleased()throws Exception {
        var settings=new HikariConfig();settings.setJdbcUrl("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");settings.setMaximumPoolSize(1);settings.setMinimumIdle(0);settings.setConnectionTimeout(1000);
        try(var pool=new HikariDataSource(settings)){
            try(var c=pool.getConnection();var st=c.createStatement()){for(String sql:new String(getClass().getResourceAsStream("/db/V001__configuration.sql").readAllBytes()).split(";"))if(!sql.isBlank())st.execute(sql);}
            var rendezvous=new CountDownLatch(2);
            var store=new ConfigurationStore(pool).freezeWith((principal,definition)->{
                rendezvous.countDown();assertTrue(rendezvous.await(3,TimeUnit.SECONDS),"freeze held the sole pool connection and blocked the other save");
                try(var c=pool.getConnection();var st=c.createStatement();var rows=st.executeQuery("SELECT 1")){assertTrue(rows.next());}
                return definition;
            });
            var principal=new PlatformServer.Principal("tenant","space","owner");var def=ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
            var executor=Executors.newFixedThreadPool(2);
            try{
                var first=executor.submit(()->store.save(principal,null,null,"duplicate",def));var second=executor.submit(()->store.save(principal,null,null,"duplicate",def));
                assertEquals(first.get(6,TimeUnit.SECONDS),second.get(6,TimeUnit.SECONDS));
                try(var c=pool.getConnection();var st=c.createStatement();var rows=st.executeQuery("SELECT COUNT(*) FROM studio_v2_agent_revision")){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
            }finally{executor.shutdownNow();}
        }
    }
}
