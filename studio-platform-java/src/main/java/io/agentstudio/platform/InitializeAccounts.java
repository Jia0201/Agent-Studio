package io.agentstudio.platform;

import com.zaxxer.hikari.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Explicit isolated-test initializer. Never invoked by ordinary service startup. */
public final class InitializeAccounts {
 public static void main(String[] args)throws Exception {
  if(args.length!=1)throw new IllegalArgumentException("Isolated state directory required");
  Path state=Path.of(args[0]).toRealPath(),login=state.resolve("workbench-account.json");
  var json=ConfigurationStore.JSON;var connection=json.readTree(state.resolve("connections.json").toFile());
  var config=new HikariConfig();config.setJdbcUrl(connection.path("mysqlUrl").asText());config.setUsername(connection.path("mysqlUser").asText());config.setPassword(connection.path("mysqlPassword").asText());config.setMaximumPoolSize(2);config.setMinimumIdle(0);
  try(var pool=new HikariDataSource(config)) {
   try(var c=pool.getConnection()){if(!"agent_studio_v2_test".equals(c.getCatalog()))throw new IllegalStateException("Refusing non-test database");}
   Path account=state.resolve("accounts.json");
   if(!Files.exists(account))write(account,Map.of("encryptionKey",Base64.getEncoder().encodeToString(Passwords.random(32)),"origins",List.of("http://127.0.0.1:5180","http://127.0.0.1:5182"),"secureCookie",false,"testEndpoints",List.of("http://127.0.0.1:18107/v1","http://127.0.0.1:18106/mcp")));
   if(Files.exists(login))throw new IllegalStateException("Account file already exists; credentials were not changed");
   String phone="19900000001",password=Passwords.token();
   var ids=new Accounts(new Jdbc(pool),false).bootstrap(phone,password,"测试管理员");
   var saved=new LinkedHashMap<String,Object>(ids);saved.put("phone",phone);saved.put("password",password);write(login,saved);
   System.out.println("Test account created; credentials saved privately, not printed. No legacy account data imported.");
  }
 }
 private static void write(Path path,Object value)throws Exception{Files.createFile(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));Files.writeString(path,ConfigurationStore.JSON.writeValueAsString(value));}
}
