package io.agentstudio.agent;

import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.OkHttpTransport;
import okhttp3.OkHttpClient;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Official transport adapter: pin the checked DNS result through the actual connection. */
final class PinnedModelTransport {
    @FunctionalInterface interface Lookup { List<InetAddress> resolve(String host)throws UnknownHostException; }
    static OkHttpTransport create(String endpoint,Set<String> approvedEndpoints,Duration timeout)throws UnknownHostException {
        return new OkHttpTransport(client(endpoint,approvedEndpoints,timeout,host->List.of(InetAddress.getAllByName(host))),HttpTransportConfig.defaults());
    }
    static OkHttpTransport exact(String requestUrl,Set<String> approvedEndpoints,Duration timeout)throws UnknownHostException {
        var pinned=client(requestUrl,approvedEndpoints,timeout,host->List.of(InetAddress.getAllByName(host)));
        var rewritten=pinned.newBuilder().addInterceptor(chain->{
            var request=chain.request();
            if(!request.method().equals("POST")||!request.url().host().equals("adapter.invalid")||!request.url().encodedPath().equals("/v1/chat/completions")||request.url().query()!=null)
                throw new java.io.IOException("MODEL_OPERATION_NOT_ALLOWED");
            return chain.proceed(request.newBuilder().url(requestUrl).build());
        }).build();
        return new OkHttpTransport(rewritten,HttpTransportConfig.defaults());
    }
    static OkHttpTransport configured(String base,String exact,Set<String> approved,Duration timeout,com.fasterxml.jackson.databind.JsonNode parameters)throws Exception {
        String target=exact==null?base.replaceAll("/$","")+"/chat/completions":exact;
        Set<String> permitted=approved;if(exact==null&&approved.contains(base)){var copy=new HashSet<>(approved);copy.add(target);permitted=copy;}
        var names=parameters.fieldNames();while(names.hasNext())if(!Set.of("temperature","top_p","top_k","max_tokens","max_completion_tokens","reasoning_effort","thinking","enable_thinking","parallel_tool_calls").contains(names.next()))throw new IllegalArgumentException("MODEL_PARAMETER_NOT_SUPPORTED");
        var http=client(target,permitted,timeout,host->List.of(InetAddress.getAllByName(host)));
        var expected=okhttp3.HttpUrl.get(exact==null?target:"https://adapter.invalid/v1/chat/completions");
        var rewritten=http.newBuilder().addInterceptor(chain->{
            var request=chain.request();if(!request.method().equals("POST")||!request.url().equals(expected))throw new java.io.IOException("MODEL_OPERATION_NOT_ALLOWED");
            var bytes=new java.io.ByteArrayOutputStream();var limited=new java.io.FilterOutputStream(bytes){int size;public void write(int b)throws java.io.IOException{if(++size>8*1024*1024)throw new java.io.IOException("MODEL_REQUEST_LIMIT");out.write(b);}public void write(byte[] b,int off,int length)throws java.io.IOException{if(length>8*1024*1024-size)throw new java.io.IOException("MODEL_REQUEST_LIMIT");size+=length;out.write(b,off,length);}};
            try(var sink=okio.Okio.buffer(okio.Okio.sink(limited))){request.body().writeTo(sink);}
            var json=new com.fasterxml.jackson.databind.ObjectMapper();var parsed=json.readTree(bytes.toByteArray());if(!(parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode body))throw new java.io.IOException("MODEL_REQUEST_INVALID");parameters.fields().forEachRemaining(e->body.set(e.getKey(),e.getValue()));
            return chain.proceed(request.newBuilder().url(target).post(okhttp3.RequestBody.create(json.writeValueAsBytes(body),okhttp3.MediaType.get("application/json"))).build());
        }).build();return new OkHttpTransport(rewritten,HttpTransportConfig.defaults());
    }
    static OkHttpClient client(String endpoint,Set<String> approvedEndpoints,Duration timeout,Lookup lookup)throws UnknownHostException {
        URI uri=URI.create(endpoint);boolean controlled=approvedEndpoints.contains(endpoint);
        if(uri.getHost()==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||!("https".equals(uri.getScheme())||controlled&&"http".equals(uri.getScheme())))throw new IllegalArgumentException("Model endpoint not allowed");
        if(timeout.toMillis()<1||timeout.toMillis()>300000)throw new IllegalArgumentException("Invalid model request timeout");
        String host=uri.getHost();List<InetAddress> addresses=List.copyOf(lookup.resolve(host));
        if(addresses.isEmpty()||!controlled&&addresses.stream().anyMatch(a->!publicAddress(a)))throw new UnknownHostException("Non-public model endpoint rejected");
        return new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(Math.min(10000,timeout.toMillis()),TimeUnit.MILLISECONDS).readTimeout(timeout.toMillis(),TimeUnit.MILLISECONDS)
            .writeTimeout(Math.min(30000,timeout.toMillis()),TimeUnit.MILLISECONDS).callTimeout(timeout.toMillis(),TimeUnit.MILLISECONDS)
            .dns(requested->{if(!host.equals(requested))throw new UnknownHostException("Unpinned model hostname");return addresses;}).build();
    }
    static boolean publicAddress(InetAddress address){
        if(address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()||address.isSiteLocalAddress()||address.isMulticastAddress())return false;
        byte[] b=address.getAddress();
        if(b.length==4){int first=b[0]&255,second=b[1]&255;return first!=0&&first<224&&!(first==100&&second>=64&&second<=127)&&!(first==198&&(second==18||second==19));}
        return b.length==16&&(b[0]&254)!=252;
    }
}
