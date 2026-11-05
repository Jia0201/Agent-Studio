package io.agentstudio.agent;

import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import okhttp3.*;

/** SDK HTTP seam only. Official AgentScope owns formatting, stream parsing and ReAct. */
final class AnthropicPinnedTransport implements HttpClient {
 private static final ObjectMapper JSON=new ObjectMapper();
 private final OkHttpClient client;private final String endpoint,key;private final JsonNode parameters;
 AnthropicPinnedTransport(String endpoint,String key,JsonNode parameters,Set<String> allowed,Duration timeout)throws Exception{
  this.endpoint=endpoint;this.key=key;this.parameters=parameters.deepCopy();
  if(!parameters.path("max_tokens").isIntegralNumber()||parameters.path("max_tokens").asLong()<=0)throw new IllegalArgumentException("ANTHROPIC_MAX_TOKENS_REQUIRED");
  var fields=parameters.fieldNames();while(fields.hasNext())if(!Set.of("temperature","top_p","top_k","max_tokens","thinking").contains(fields.next()))throw new IllegalArgumentException("ANTHROPIC_PARAMETER_NOT_SUPPORTED");
  client=PinnedModelTransport.client(endpoint,allowed,timeout,host->List.of(java.net.InetAddress.getAllByName(host)));
 }
 private Call call(HttpRequest request)throws IOException{
  String sdkBase=request.baseUrl();
  if(request.method()!=HttpMethod.POST||!(sdkBase==null||sdkBase.equals("https://adapter.invalid"))||!String.join("/",request.pathSegments()).equals("v1/messages")||!request.queryParams().isEmpty())throw new IOException("MODEL_OPERATION_NOT_ALLOWED");
  var bytes=new ByteArrayOutputStream();OutputStream bounded=new FilterOutputStream(bytes){int size;public void write(int b)throws IOException{if(++size>8*1024*1024)throw new IOException("MODEL_REQUEST_LIMIT");out.write(b);}public void write(byte[] b,int off,int len)throws IOException{if(len>8*1024*1024-size)throw new IOException("MODEL_REQUEST_LIMIT");size+=len;out.write(b,off,len);}};
  request.body().writeTo(bounded);JsonNode decoded=JSON.readTree(bytes.toByteArray());if(!(decoded instanceof ObjectNode body))throw new IOException("MODEL_REQUEST_INVALID");parameters.fields().forEachRemaining(e->body.set(e.getKey(),e.getValue()));
  if(body.path("system").isTextual()&&body.path("system").asText().isEmpty())body.remove("system");
  var builder=new Request.Builder().url(endpoint).post(RequestBody.create(JSON.writeValueAsBytes(body),MediaType.get("application/json")));
  for(String name:request.headers().names())if(!Set.of("host","content-length","transfer-encoding","authorization","x-api-key").contains(name.toLowerCase(Locale.ROOT)))for(String v:request.headers().values(name))builder.addHeader(name,v);
  builder.header("x-api-key",key).header("anthropic-version","2023-06-01");return client.newCall(builder.build());
 }
 private static HttpResponse wrap(Response response){return new HttpResponse(){
  public int statusCode(){return response.code();}
  public com.anthropic.core.http.Headers headers(){var headers=com.anthropic.core.http.Headers.builder();response.headers().toMultimap().forEach(headers::put);return headers.build();}
  public InputStream body(){return response.body()==null?InputStream.nullInputStream():response.body().byteStream();}
  public void close(){response.close();}
 };}
 public HttpResponse execute(HttpRequest request,RequestOptions options){try{return wrap(call(request).execute());}catch(IOException e){throw new UncheckedIOException(e);}}
 public CompletableFuture<HttpResponse> executeAsync(HttpRequest request,RequestOptions options){var future=new CompletableFuture<HttpResponse>();try{var call=call(request);future.whenComplete((value,error)->{if(future.isCancelled())call.cancel();});call.enqueue(new Callback(){public void onFailure(Call c,IOException e){future.completeExceptionally(e);}public void onResponse(Call c,Response r){if(!future.complete(wrap(r)))r.close();}});}catch(IOException e){future.completeExceptionally(e);}return future;}
 public void close(){client.dispatcher().cancelAll();client.connectionPool().evictAll();client.dispatcher().executorService().shutdown();}
}
