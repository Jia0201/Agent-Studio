package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.util.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;

/** Database-backed accounts. Authorization is read fresh; no timer or background SQL polling. */
final class Accounts {
 record Actor(String userId,String spaceId,String tenantId,String role,String tenantRole,boolean platformAdmin,String sessionHash,String displayName,String phone,String workspaceName){
  PlatformServer.Principal principal(){return new PlatformServer.Principal(tenantId,spaceId,userId);}
 }
 record Login(String token,Actor actor,java.util.List<Map<String,Object>> directory){ Login(String token,Actor actor){this(token,actor,java.util.List.of());} }
 record Challenge(String id,String browser,String image){}
 final Jdbc db;private final String dummy=Passwords.hash(Passwords.token());final boolean testCaptcha;
 private final boolean useMysqlLogin;
 Accounts(Jdbc db,boolean testCaptcha){this(db,testCaptcha,false);}
 Accounts(Jdbc db,boolean testCaptcha,boolean useMysqlLogin){
  this.db=db;this.testCaptcha=testCaptcha;this.useMysqlLogin=useMysqlLogin;
 }
 static String phone(String value){String v=value.replaceAll("[\\s-]","");if(v.startsWith("+86"))v=v.substring(3);if(!v.matches("1[0-9]{10}"))throw fail(400,"INVALID_PHONE");return "+86"+v;}
 static String role(JsonNode input){String role=input.path("role").asText("member");if(!Set.of("admin","member").contains(role))throw fail(400,"INVALID_ROLE");return role;}
 static Actor actor(Map<String,Object> r,String hash){return new Actor(text(r,"user_id"),text(r,"space_id"),text(r,"tenant_id"),text(r,"space_role"),text(r,"tenant_role"),yes(r,"platform_admin"),hash,text(r,"display_name"),text(r,"phone"),text(r,"space_name"));}
 static final String CONTEXT="SELECT u.id AS user_id,u.phone,u.display_name,u.platform_admin,s.id AS space_id,s.name AS space_name,t.id AS tenant_id,t.name AS tenant_name,tm.role AS tenant_role,sm.role AS space_role,s.is_default FROM studio_v2_user u JOIN studio_v2_space_member sm ON sm.user_id=u.id AND sm.enabled=TRUE JOIN studio_v2_space s ON s.id=sm.space_id AND s.enabled=TRUE JOIN studio_v2_tenant t ON t.id=s.tenant_id AND t.enabled=TRUE JOIN studio_v2_tenant_member tm ON tm.tenant_id=t.id AND tm.user_id=u.id AND tm.enabled=TRUE WHERE u.disabled=FALSE";
 static final long SESSION_IDLE_MS=1800000;
 static final String SESSION_CONTEXT=CONTEXT.replace("SELECT u.id", "SELECT ls.last_seen,u.id").replace(" WHERE u.disabled=FALSE", " JOIN studio_v2_login_session ls ON ls.user_id=u.id AND ls.space_id=s.id WHERE u.disabled=FALSE AND ls.token_hash=? AND ls.revoked=FALSE AND ls.expires_at>? AND ls.last_seen>?");
 static void touchSession(Connection c,String hash,long now,long lastSeen)throws Exception{
  if(now-lastSeen>=60000)update(c,"UPDATE studio_v2_login_session SET last_seen=? WHERE token_hash=? AND revoked=FALSE AND last_seen<=?",now,hash,now-60000);
 }
 Actor authenticate(String token)throws Exception{
  if(token==null||!token.matches("[a-f0-9]{64}"))return null;
  String hash=Passwords.digest(token);long now=System.currentTimeMillis();
  return db.read(c->{var row=one(c,SESSION_CONTEXT,hash,now,now-SESSION_IDLE_MS);if(row==null)return null;touchSession(c,hash,now,number(row,"last_seen"));return actor(row,hash);});
 }
 void rate(String key,int limit)throws Exception{
  long bucket=System.currentTimeMillis()/60000;String id=Passwords.digest(key);
  int hits=db.tx(c->{try{update(c,"INSERT INTO studio_v2_auth_rate VALUES (?,?,0)",id,bucket);}catch(java.sql.SQLIntegrityConstraintViolationException exists){}var row=one(c,"SELECT * FROM studio_v2_auth_rate WHERE id=? FOR UPDATE",id);int count=number(row,"bucket")==bucket?((Number)row.get("hits")).intValue()+1:1;update(c,"UPDATE studio_v2_auth_rate SET bucket=?,hits=? WHERE id=?",bucket,count,id);return count;});
  if(hits>limit)throw fail(429,"RATE_LIMITED");
 }
 Challenge captcha(String previous,String browser,String ip)throws Exception{
  rate("captcha:"+ip,30);String id=Passwords.token(),binding=browser!=null&&browser.matches("[a-f0-9]{64}")?browser:Passwords.token();
  String alphabet="23456789ABCDEFGHJKLMNPQRSTUVWXYZ",answer="";for(int i=0;i<4;i++)answer+=alphabet.charAt(Passwords.RANDOM.nextInt(alphabet.length()));if(testCaptcha)answer="T3ST";
  String finalAnswer=answer;db.tx(c->{if(previous!=null)update(c,"DELETE FROM studio_v2_challenge WHERE id=?",previous);update(c,"DELETE FROM studio_v2_challenge WHERE expires_at<?",System.currentTimeMillis());update(c,"INSERT INTO studio_v2_challenge VALUES (?,?,?,?)",id,Passwords.digest(id+":"+finalAnswer),Passwords.digest(binding),System.currentTimeMillis()+120000);return null;});
  BufferedImage image=new BufferedImage(130,42,BufferedImage.TYPE_INT_RGB);Graphics2D g=image.createGraphics();g.setColor(new Color(245,245,245));g.fillRect(0,0,130,42);g.setFont(new Font("SansSerif",Font.BOLD,25));for(int i=0;i<4;i++){g.setColor(new Color(35+Passwords.RANDOM.nextInt(60),40,40));g.drawString(answer.substring(i,i+1),12+i*28,29+Passwords.RANDOM.nextInt(5));}g.setColor(Color.GRAY);for(int i=0;i<5;i++)g.drawLine(Passwords.RANDOM.nextInt(130),Passwords.RANDOM.nextInt(42),Passwords.RANDOM.nextInt(130),Passwords.RANDOM.nextInt(42));g.dispose();var output=new ByteArrayOutputStream();ImageIO.write(image,"png",output);return new Challenge(id,binding,"data:image/png;base64,"+Base64.getEncoder().encodeToString(output.toByteArray()));
 }
 Login login(JsonNode body,String challengeCookie,String browser,String oldToken,String ip)throws Exception{
  return login(body,challengeCookie,browser,oldToken,ip,false);
 }
 Login login(JsonNode body,String challengeCookie,String browser,String oldToken,String ip,boolean includeDirectory)throws Exception{
  fields(body,"phone","password","challengeId","captcha");String phone=phone(required(body,"phone",24)),password=secret(body,"password",128),id=required(body,"challengeId",64),answer=required(body,"captcha",8).toUpperCase(Locale.ROOT);
  if(useMysqlLogin)return MysqlLogin.login(db,dummy,phone,password,id,answer,challengeCookie,browser,oldToken,ip,includeDirectory);
  rate("login-ip:"+ip,20);rate("login-phone:"+phone,8);
  var challenge=db.tx(c->{var r=one(c,"SELECT * FROM studio_v2_challenge WHERE id=? FOR UPDATE",id);if(r!=null)update(c,"DELETE FROM studio_v2_challenge WHERE id=?",id);return r;});
  if(challenge==null||!id.equals(challengeCookie)||number(challenge,"expires_at")<System.currentTimeMillis()||!text(challenge,"binding_hash").equals(Passwords.digest(browser==null?"":browser))||!text(challenge,"answer_hash").equals(Passwords.digest(id+":"+answer)))throw fail(400,"CAPTCHA_INVALID");
  var user=db.read(c->one(c,"SELECT * FROM studio_v2_user WHERE phone=?",phone));String expected=user==null?dummy:text(user,"password_hash");boolean valid=Passwords.verify(expected,password);
  if(!valid||user==null||yes(user,"disabled"))throw fail(401,"LOGIN_FAILED");
  return db.tx(c->{var locked=one(c,"SELECT * FROM studio_v2_user WHERE id=? FOR UPDATE",text(user,"id"));if(yes(locked,"disabled")||!text(locked,"password_hash").equals(expected))throw fail(401,"LOGIN_FAILED");var contexts=rows(c,CONTEXT+" AND u.id=? ORDER BY s.is_default DESC,s.created_at,s.id",text(user,"id"));if(contexts.isEmpty())throw fail(403,"NO_WORKSPACE_ACCESS");if(oldToken!=null)update(c,"UPDATE studio_v2_login_session SET revoked=TRUE WHERE token_hash=?",Passwords.digest(oldToken));return session(c,contexts.get(0));});
 }
 private Login session(Connection c,Map<String,Object> context)throws Exception{String token=Passwords.token();long now=System.currentTimeMillis();update(c,"INSERT INTO studio_v2_login_session VALUES (?,?,?,?,?,FALSE)",Passwords.digest(token),text(context,"user_id"),text(context,"space_id"),now+86400000,now);return new Login(token,actor(context,Passwords.digest(token)));}
 Map<String,Object> me(Actor a){return Map.of("userId",a.userId(),"workspaceId",a.spaceId(),"workspaceName",a.workspaceName(),"tenantId",a.tenantId(),"tenantRole",a.tenantRole(),"role",a.role(),"environment","test","mockEnabled",false);}
 Map<String,Object> profileRow(WorkspaceDirectory.Scope scope)throws Exception{
  return db.read(c->{
   long now=System.currentTimeMillis();var args=new ArrayList<Object>();
   String authority=scope.authority(args,now);
   var records=rows(c,"SELECT sc.*,u.avatar_json FROM ("+authority+") sc JOIN studio_v2_user u ON u.id=sc.user_id",args.toArray());
   scope.verify(c,records,now);return records.get(0);
  });
 }
 Object profile(Actor a)throws Exception{return profile(profileRow(WorkspaceDirectory.Scope.member(a)));}
 static Object profile(Map<String,Object> u)throws Exception{
  var a=actor(u,"");var out=new LinkedHashMap<String,Object>();out.put("id",a.userId());out.put("displayName",text(u,"display_name"));out.put("phone",text(u,"phone"));String avatar=text(u,"avatar_json");if(avatar.isEmpty())out.put("avatar",null);else{String id=ConfigurationStore.JSON.readTree(avatar).path("id").asText();out.put("avatar",Map.of("id",id,"url","/api/me/avatar?v="+id));}out.put("role",a.role());out.put("workspace",Map.of("id",a.spaceId(),"name",a.workspaceName()));return out;
 }

 Object contexts(Actor a)throws Exception{return db.read(c->Map.of("platformAdmin",a.platformAdmin(),"currentWorkspaceId",a.spaceId(),"items",rows(c,CONTEXT+" AND u.id=? ORDER BY t.name,s.name",a.userId()).stream().map(Accounts::context).toList()));}
 static Object context(Map<String,Object> r){return Map.of("workspaceId",text(r,"space_id"),"workspaceName",text(r,"space_name"),"workspaceRole",text(r,"space_role"),"tenantId",text(r,"tenant_id"),"tenantName",text(r,"tenant_name"),"tenantRole",text(r,"tenant_role"),"legacyUnassigned",false,"isDefaultWorkspace",yes(r,"is_default"));}
 Login switchSpace(Actor a,String space)throws Exception{return db.tx(c->{one(c,"SELECT id FROM studio_v2_user WHERE id=? FOR UPDATE",a.userId());var r=one(c,CONTEXT+" AND u.id=? AND s.id=?",a.userId(),space);if(r==null)throw fail(403,"WORKSPACE_FORBIDDEN");update(c,"UPDATE studio_v2_login_session SET revoked=TRUE WHERE token_hash=?",a.sessionHash());return session(c,r);});}
 void logout(Actor a)throws Exception{db.read(c->update(c,"UPDATE studio_v2_login_session SET revoked=TRUE WHERE token_hash=?",a.sessionHash()));}
 void rename(Actor a,JsonNode body)throws Exception{fields(body,"displayName");String name=required(body,"displayName",120);db.tx(c->{update(c,"UPDATE studio_v2_user SET display_name=? WHERE id=?",name,a.userId());audit(c,a,"profile.updated",a.userId());return null;});}
 Login password(Actor a,JsonNode body)throws Exception{fields(body,"currentPassword","newPassword","confirmPassword");String old=secret(body,"currentPassword",128),next=secret(body,"newPassword",128);Passwords.validate(next);if(!next.equals(body.path("confirmPassword").asText())||next.equals(old))throw fail(400,"PASSWORD_CONFIRMATION");rate("password:"+a.userId(),5);var user=db.read(c->one(c,"SELECT password_hash FROM studio_v2_user WHERE id=?",a.userId()));if(!Passwords.verify(text(user,"password_hash"),old))throw fail(400,"PASSWORD_INVALID");String hashed=Passwords.hash(next);return db.tx(c->{var locked=one(c,"SELECT password_hash FROM studio_v2_user WHERE id=? FOR UPDATE",a.userId());if(!text(locked,"password_hash").equals(text(user,"password_hash")))throw fail(409,"PASSWORD_CHANGED");update(c,"UPDATE studio_v2_user SET password_hash=? WHERE id=?",hashed,a.userId());update(c,"UPDATE studio_v2_login_session SET revoked=TRUE WHERE user_id=?",a.userId());var ctx=one(c,CONTEXT+" AND u.id=? AND s.id=?",a.userId(),a.spaceId());if(ctx==null)throw fail(403,"WORKSPACE_FORBIDDEN");audit(c,a,"password.changed",a.userId());return session(c,ctx);});}
 /** Explicit initialization only; never called by ordinary server startup. */
 Map<String,String> bootstrap(String phone,String password,String displayName)throws Exception{Passwords.validate(password);String normalized=phone(phone),hash=Passwords.hash(password);return db.tx(c->{if(one(c,"SELECT id FROM studio_v2_user WHERE phone=?",normalized)!=null)throw fail(409,"ACCOUNT_EXISTS");String u=id(),t=id(),s=id();long now=System.currentTimeMillis();update(c,"INSERT INTO studio_v2_user VALUES (?,?,?,?,FALSE,TRUE,NULL,?)",u,normalized,hash,displayName,now);update(c,"INSERT INTO studio_v2_tenant VALUES (?,?,TRUE,1,?)",t,"隔离测试租户",now);update(c,"INSERT INTO studio_v2_space VALUES (?,?,?,TRUE,TRUE,?)",s,t,"默认空间",now);update(c,"INSERT INTO studio_v2_tenant_member VALUES (?,?,'admin',TRUE)",t,u);update(c,"INSERT INTO studio_v2_space_member VALUES (?,?,'admin',TRUE)",s,u);return Map.of("userId",u,"tenantId",t,"workspaceId",s);});}
}
