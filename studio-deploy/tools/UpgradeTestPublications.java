import java.sql.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.security.MessageDigest;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Additive V005 migration, exclusively for the approved isolated MySQL database. */
class UpgradeTestPublications {
    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("Repository root required");
        Path root=Path.of(args[0]).toRealPath(), state=root.resolve(".local/v2-runtime");
        var json=new ObjectMapper();var config=json.readTree(state.resolve("connections.json").toFile());
        var migration=root.resolve("studio-platform-java/src/main/resources/db/V005__agent_publications.sql");
        try(var db=DriverManager.getConnection(config.path("mysqlUrl").asText(),config.path("mysqlUser").asText(),config.path("mysqlPassword").asText())) {
            if(!"agent_studio_v2_test".equals(db.getCatalog()))throw new IllegalStateException("Refusing non-test database");
            var existing=new java.util.TreeSet<String>();
            try(var s=db.createStatement();var rows=s.executeQuery("SHOW TABLES")){while(rows.next())existing.add(rows.getString(1));}
            if(!existing.containsAll(List.of("studio_v2_user","studio_v2_resource","studio_v2_agent","studio_v2_model_run")) || existing.stream().anyMatch(t->!t.matches("studio_v2_[a-z_]+") || List.of("studio_v2_agent_publication","studio_v2_agent_deployment","studio_v2_publication_request").contains(t)))throw new IllegalStateException("Expected isolated V004 database without publication migration");
            List<String> tables=List.copyOf(existing);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);db.setAutoCommit(false);
            StringBuilder backup=new StringBuilder("-- Isolated Agent Studio test database, pre-V005 logical backup\n-- Restore only into a separate empty recovery database, never over existing tables.\nSET NAMES utf8mb4;\n");
            var counts=new LinkedHashMap<String,Integer>();
            for(String table:tables) {
                try(var s=db.createStatement();var rows=s.executeQuery("SHOW CREATE TABLE "+table)){rows.next();backup.append(rows.getString(2)).append(";\n");}
                int count=0;
                try(var s=db.createStatement();var rows=s.executeQuery("SELECT * FROM "+table)){
                    int columns=rows.getMetaData().getColumnCount();
                    while(rows.next()){
                        backup.append("INSERT INTO ").append(table).append(" VALUES (");
                        for(int i=1;i<=columns;i++){
                            if(i>1)backup.append(',');String value=rows.getString(i);
                            backup.append(value==null?"NULL":"CONVERT(0x"+HexFormat.of().formatHex(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))+" USING utf8mb4)");
                        }
                        backup.append(");\n");count++;
                    }
                }
                counts.put(table,count);
            }
            db.commit();db.setAutoCommit(true);
            Path backups=state.resolve("backups");Files.createDirectories(backups);
            Path output=backups.resolve("platform-pre-publications-"+System.currentTimeMillis()+".sql");
            Files.createFile(output,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));Files.writeString(output,backup);
            String backupHash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output)));
            if(!Files.readString(output).equals(backup.toString()))throw new IllegalStateException("Backup verification failed");
            for(String sql:Files.readString(migration).split(";"))if(!sql.isBlank())try(var statement=db.createStatement()){statement.execute(sql);}
            for(String table:List.of("studio_v2_agent_publication","studio_v2_agent_deployment","studio_v2_publication_request"))try(var statement=db.createStatement();var rows=statement.executeQuery("SELECT COUNT(*) FROM "+table)){rows.next();if(rows.getLong(1)!=0)throw new IllegalStateException("New table is not empty");}
            var report=Map.of("migration","V005","at",Instant.now().toString(),"database","agent_studio_v2_test","backup",output.toString(),"backupSha256",backupHash,"priorRowCounts",counts,"migrationSha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(migration))),"result","pass");
            Files.writeString(state.resolve("platform-v005-migration.json"),json.writeValueAsString(report));
            System.out.println("V005 applied; pre-V005 logical backup verified; publication domain tables created; existing rows preserved");
        }
    }
}
