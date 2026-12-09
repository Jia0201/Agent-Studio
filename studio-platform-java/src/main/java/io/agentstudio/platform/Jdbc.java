package io.agentstudio.platform;

import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import com.fasterxml.jackson.databind.JsonNode;

final class Jdbc {
    interface Work<T>{T run(Connection c)throws Exception;}
    final DataSource source;
    Jdbc(DataSource source){this.source=source;}
    <T>T read(Work<T> work)throws Exception{try(var c=source.getConnection()){return work.run(c);}}
    <T>T tx(Work<T> work)throws Exception{try(var c=source.getConnection()){c.setAutoCommit(false);try{T value=work.run(c);c.commit();return value;}catch(Exception e){c.rollback();throw e;}}}
    static PreparedStatement statement(Connection c,String sql,Object...args)throws SQLException{var s=c.prepareStatement(sql);s.setQueryTimeout(10);for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);return s;}
    static int update(Connection c,String sql,Object...args)throws SQLException{try(var s=statement(c,sql,args)){return s.executeUpdate();}}
    static List<Map<String,Object>> rows(Connection c,String sql,Object...args)throws SQLException{try(var s=statement(c,sql,args);var r=s.executeQuery()){return rows(r);}}
    static List<Map<String,Object>> rows(ResultSet r)throws SQLException{var out=new ArrayList<Map<String,Object>>();var md=r.getMetaData();while(r.next()){var row=new LinkedHashMap<String,Object>();for(int i=1;i<=md.getColumnCount();i++)row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT),r.getObject(i));out.add(row);}return out;}
    static Map<String,Object> one(Connection c,String sql,Object...args)throws SQLException{var rows=rows(c,sql,args);return rows.isEmpty()?null:rows.get(0);}
    static String text(Map<String,Object> row,String key){return row==null||row.get(key)==null?"":row.get(key).toString();}
    static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    static boolean yes(Map<String,Object> row,String key){var v=row.get(key);return Boolean.TRUE.equals(v)||v instanceof Number&&((Number)v).intValue()!=0;}
    static String id(){return UUID.randomUUID().toString();}
    static String json(Object value)throws Exception{return ConfigurationStore.JSON.writeValueAsString(value);}
    static JsonNode node(Object value){return ConfigurationStore.JSON.valueToTree(value);}
    static void audit(Connection c,Accounts.Actor a,String action,String target)throws Exception{update(c,"INSERT INTO studio_v2_account_audit VALUES (?,?,?,?,?,?,?)",id(),a.tenantId(),a.spaceId(),a.userId(),action,target,System.currentTimeMillis());}
    static ConfigurationStore.Failure fail(int status,String code){return new ConfigurationStore.Failure(status,code);}
    static String required(JsonNode n,String key,int max){if(!n.path(key).isTextual()||n.path(key).asText().isBlank()||n.path(key).asText().length()>max)throw fail(400,"INVALID_"+key.toUpperCase(Locale.ROOT));return n.path(key).asText().trim();}
    static String secret(JsonNode n,String key,int max){if(!n.path(key).isTextual()||n.path(key).asText().isEmpty()||n.path(key).asText().length()>max)throw fail(400,"INVALID_"+key.toUpperCase(Locale.ROOT));return n.path(key).asText();}
    static void fields(JsonNode n,String...allowed){if(!n.isObject())throw fail(400,"INVALID_JSON_OBJECT");Set<String> keys=Set.of(allowed);n.fieldNames().forEachRemaining(k->{if(!keys.contains(k))throw fail(400,"UNEXPECTED_FIELD");});}
}
