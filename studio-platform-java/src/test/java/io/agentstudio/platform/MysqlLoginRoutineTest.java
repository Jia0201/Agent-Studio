package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@EnabledIfSystemProperty(named="studio.test.mysqlLoginConfig", matches=".+")
class MysqlLoginRoutineTest {
    @Test void loginChecksAndSessionRotationSurviveBatching() throws Exception {
        var config = ConfigurationStore.JSON.readTree(Path.of(System.getProperty("studio.test.mysqlLoginConfig")).toFile());
        var settings = new com.zaxxer.hikari.HikariConfig();
        settings.setJdbcUrl(config.path("mysqlUrl").asText());
        settings.setUsername(config.path("mysqlUser").asText());
        settings.setPassword(config.path("mysqlPassword").asText());
        settings.setMaximumPoolSize(1);
        try (var pool = new com.zaxxer.hikari.HikariDataSource(settings)) {
            var db = new Jdbc(pool);
            try (var c = pool.getConnection()) { assertEquals("agent_studio_v2_test", c.getCatalog()); }
            var accounts = new Accounts(db,true,true);
            String ip="test-login-"+id(), password=Passwords.token();
            String phone="19"+String.format("%09d",new SecureRandom().nextInt(1_000_000_000));
            var ids=accounts.bootstrap(phone,password,"login integration fixture");
            String user=ids.get("userId"),space=ids.get("workspaceId"),tenant=ids.get("tenantId");
            try {
                var first=attempt(accounts,phone,password,null,ip);
                assertEquals(space,first.actor().spaceId());
                var next=attempt(accounts,phone,password,first.token(),ip);
                assertNull(accounts.authenticate(first.token()));
                assertEquals(user,accounts.authenticate(next.token()).userId());
                assertEquals("LOGIN_FAILED",assertThrows(ConfigurationStore.Failure.class,
                        ()->attempt(accounts,phone,password+"x",null,ip)).getMessage());
                var stale=db.read(c->one(c,"CALL studio_v2_login_finish_v1(?,?,?,?,?)",user,
                        "obsolete-hash",Passwords.token(),null,System.currentTimeMillis()));
                assertEquals("LOGIN_FAILED",stale.get("outcome"));
                db.read(c->update(c,"UPDATE studio_v2_space_member SET enabled=FALSE WHERE user_id=? AND space_id=?",user,space));
                assertEquals("NO_WORKSPACE_ACCESS",assertThrows(ConfigurationStore.Failure.class,
                        ()->attempt(accounts,phone,password,null,ip)).getMessage());
                db.read(c->update(c,"UPDATE studio_v2_user SET disabled=TRUE WHERE id=?",user));
                assertEquals("LOGIN_FAILED",assertThrows(ConfigurationStore.Failure.class,
                        ()->attempt(accounts,phone,password,null,ip)).getMessage());
            } finally {
                db.tx(c->{
                    update(c,"DELETE FROM studio_v2_login_session WHERE user_id=?",user);
                    update(c,"DELETE FROM studio_v2_space_member WHERE user_id=? AND space_id=?",user,space);
                    update(c,"DELETE FROM studio_v2_tenant_member WHERE user_id=? AND tenant_id=?",user,tenant);
                    update(c,"DELETE FROM studio_v2_space WHERE id=?",space);
                    update(c,"DELETE FROM studio_v2_tenant WHERE id=?",tenant);
                    update(c,"DELETE FROM studio_v2_user WHERE id=?",user);
                    update(c,"DELETE FROM studio_v2_auth_rate WHERE id IN (?,?,?)",Passwords.digest("captcha:"+ip),
                            Passwords.digest("login-ip:"+ip),Passwords.digest("login-phone:"+Accounts.phone(phone)));
                    return null;
                });
            }
        }
    }
    private static Accounts.Login attempt(Accounts accounts,String phone,String password,String oldToken,String ip) throws Exception {
        var captcha=accounts.captcha(null,null,ip);
        var body=node(Map.of("phone",phone,"password",password,"captcha","T3ST","challengeId",captcha.id()));
        var result=accounts.login(body,captcha.id(),captcha.browser(),oldToken,ip);
        assertEquals("CAPTCHA_INVALID",assertThrows(ConfigurationStore.Failure.class,
                ()->accounts.login(body,captcha.id(),captcha.browser(),oldToken,ip)).getMessage());
        return result;
    }
}
