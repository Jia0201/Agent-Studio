package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;

/** Explicit read-only directory probe. No redirects, retries, generation, or response-body disclosure. */
final class CredentialProbe {
 static boolean publicAddress(InetAddress a){byte[] b=a.getAddress();return !a.isAnyLocalAddress()&&!a.isLoopbackAddress()&&!a.isLinkLocalAddress()&&!a.isSiteLocalAddress()&&!a.isMulticastAddress()&&!(b.length==4&&((b[0]&255)==0||(b[0]&255)>=224||(b[0]&255)==100&&(b[1]&255)>=64&&(b[1]&255)<=127))&&!(b.length==16&&(b[0]&254)==252);}
 static Object test(Resources r,Accounts.Actor a,String id)throws Exception{
  var pair=r.db.read(c->{var credential=r.get(c,a,"credential",id,null,false);if(!credential.path("enabled").asBoolean()||credential.path("revoked").asBoolean())throw fail(404,"CREDENTIAL_UNAVAILABLE");return List.of(credential,r.get(c,a,"provider",credential.path("providerId").asText(),null,false));});
  var credential=pair.get(0);var provider=pair.get(1);String base=provider.path("baseUrl").asText();r.endpoint(base);URI uri=URI.create(base);boolean controlled=r.testEndpoints.contains(base);
  String secret=r.decrypt(credential.path("ciphertext").asText(),a.tenantId()+":"+a.spaceId()+":"+a.userId()+":"+provider.path("id").asText());
  var client=new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(10,TimeUnit.SECONDS).dns(host->{if(!host.equals(uri.getHost()))throw new UnknownHostException("Host mismatch");var addresses=List.of(InetAddress.getAllByName(host));if(!controlled&&addresses.stream().anyMatch(v->!publicAddress(v)))throw new UnknownHostException("Non-public endpoint rejected");return addresses;}).build();
  var request=new Request.Builder().url(base.replaceAll("/$","")+"/models").get();switch(provider.path("protocol").asText()){case "anthropic"->request.header("x-api-key",secret).header("anthropic-version","2023-06-01");case "gemini"->request.header("x-goog-api-key",secret);default->request.header("Authorization","Bearer "+secret);}
  int status;try(var response=client.newCall(request.build()).execute()){status=response.code();}catch(java.io.IOException e){throw fail(502,"CREDENTIAL_PROBE_UNAVAILABLE");}finally{client.connectionPool().evictAll();client.dispatcher().executorService().shutdown();}
  r.db.tx(c->{audit(c,a,"credential.probed",id);return null;});return Map.of("ok",status>=200&&status<300,"message",status>=200&&status<300?"模型目录接口连接成功；不代表所有模型能力已验证":"连接测试返回 HTTP "+status);
 }
}
