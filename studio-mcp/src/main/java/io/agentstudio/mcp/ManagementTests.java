package io.agentstudio.mcp;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Scoped management receipts; the bounded fixed-width index never scans unrelated tenants' files. */
final class ManagementTests {
    record Binding(ResourceTestScope scope,URI endpoint,Gateway.Catalog catalog,Set<String> approvedTools,ToolSources.Source source){Binding(ResourceTestScope scope,URI endpoint,Gateway.Catalog catalog,Set<String> approvedTools){this(scope,endpoint,catalog,approvedTools,null);}}
    private static final ObjectMapper JSON=new ObjectMapper();
    private final Gateway gateway;private final Path root;
    private final Object[] locks=new Object[64];
    ManagementTests(Gateway gateway,Path root)throws Exception{this.gateway=gateway;this.root=root;Files.createDirectories(root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));Arrays.setAll(locks,i->new Object());}
    static void fields(JsonNode n,String...allowed){if(n==null||!n.isObject())throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");var permitted=Set.of(allowed);n.fieldNames().forEachRemaining(k->{if(!permitted.contains(k))throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");});}
    static ResourceTestScope scope(JsonNode input)throws Exception{fields(input.path("scope"),"tenantId","workspaceId","actorId","resourceId","revision","purpose");for(String key:List.of("tenantId","workspaceId","actorId","resourceId","revision","purpose"))if(!input.path("scope").path(key).isTextual())throw new Gateway.Failure("INVALID_SCOPE");try{return JSON.treeToValue(input.path("scope"),ResourceTestScope.class);}catch(Exception e){throw new Gateway.Failure("INVALID_SCOPE");}}
    private static Set<String> tools(JsonNode input){return tools(input,false);}
    private static Set<String> tools(JsonNode input,boolean allowEmpty){var n=input.path("approvedReadOnlyTools");if(!n.isArray()||!allowEmpty&&n.isEmpty()||n.size()>32)throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");var out=new HashSet<String>();for(var t:n)if(!t.isTextual()||!t.asText().matches("[a-zA-Z_][a-zA-Z0-9_.-]{0,79}")||!out.add(t.asText()))throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");return Set.copyOf(out);}
    private static URI endpoint(JsonNode input){try{if(!input.path("endpoint").isTextual())throw new IllegalArgumentException();return URI.create(input.path("endpoint").asText());}catch(Exception e){throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");}}
    private Path directory(ResourceTestScope scope)throws Exception{Path path=root.resolve(Gateway.hash(scope));Files.createDirectories(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));return path;}
    private Object lock(ResourceTestScope scope){return locks[(Gateway.hash(scope).hashCode()&Integer.MAX_VALUE)%locks.length];}
    Object discover(JsonNode input,Map<URI,Set<String>> policies)throws Exception{
        fields(input,"scope","endpoint","approvedReadOnlyTools","source","credentials");scope(input);var source=input.has("source")?gateway.sources.register(input.path("source"),input.path("credentials")):null;URI endpoint=source==null?endpoint(input):gateway.sources.endpoint(source);Set<String> desired=tools(input,true);var catalog=source==null?gateway.discover(endpoint,null):gateway.sources.discover(source);boolean permitted=true;try{approve(source,endpoint,desired,policies);}catch(Gateway.Failure denied){if(Set.of("MCP_GATEWAY_APPROVAL_REQUIRED","HTTP_TOOL_APPROVAL_REQUIRED","ENDPOINT_NOT_ALLOWED").contains(denied.code))permitted=false;else throw denied;}
        return Map.of("catalogHash",catalog.hash(),"tools",catalog.tools(),"approvedReadOnlyTools",permitted?desired.stream().sorted().toList():List.of(),"policyApproved",permitted,"connectionStatus",source!=null&&gateway.sources.isHttp(source)?"configuration_validated":"connected");
    }
    Object bind(JsonNode input,Map<URI,Set<String>> policies,ServiceCapabilities capabilities)throws Exception{
        fields(input,"scope","endpoint","approvedReadOnlyTools","catalogHash","source","credentials");var scope=scope(input);var source=input.has("source")?gateway.sources.register(input.path("source"),input.path("credentials")):null;URI endpoint=source==null?endpoint(input):gateway.sources.endpoint(source);Set<String> desired=tools(input);String expected=input.path("catalogHash").asText();if(!expected.matches("[a-f0-9]{64}"))throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");
        approve(source,endpoint,desired,policies);Binding binding;
        synchronized(lock(scope)){
            Path file=directory(scope).resolve("binding.json");
            if(Files.isRegularFile(file)){binding=JSON.readValue(Files.readAllBytes(file),Binding.class);if(!scope.equals(binding.scope())||!endpoint.equals(binding.endpoint())||!desired.equals(binding.approvedTools())||!expected.equals(binding.catalog().hash())||!Objects.equals(source,binding.source()))throw new Gateway.Failure("BINDING_VERSION_EXISTS");}
            else{var catalog=source==null?gateway.discover(endpoint,null):gateway.sources.discover(source);if(!expected.equals(catalog.hash()))throw new Gateway.Failure("CATALOG_DRIFT");var names=new HashSet<String>();catalog.tools().forEach(t->names.add(t.name()));if(!names.containsAll(desired))throw new Gateway.Failure("TOOL_NOT_IN_CATALOG");binding=new Binding(scope,endpoint,catalog,desired,source);Path temporary=Files.createTempFile(file.getParent(),"binding-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));try{Files.write(temporary,JSON.writeValueAsBytes(binding));Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE);}finally{Files.deleteIfExists(temporary);}}
        }
        String id=Gateway.hash(scope);return Map.of("bindingId",id,"scope",scope,"catalogHash",binding.catalog().hash(),"tools",binding.approvedTools().stream().sorted().toList(),"path","/v1/management-tests/"+id+"/calls","consumerToken",capabilities.issueTest(scope,id));
    }
    private void approve(ToolSources.Source source,URI endpoint,Set<String> desired,Map<URI,Set<String>> policies){if(source!=null)gateway.sources.approved(source,desired,policies);else if(!policies.getOrDefault(endpoint,Set.of()).containsAll(desired))throw new Gateway.Failure("MCP_GATEWAY_APPROVAL_REQUIRED");}
    Object call(ServiceCapabilities.TestConsumer principal,JsonNode input,Map<URI,Set<String>> policies)throws Exception{
        fields(input,"operationId","tool","arguments");if(!input.path("arguments").isObject()||!input.path("operationId").isTextual()||!input.path("tool").isTextual())throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");
        if(JSON.writeValueAsBytes(input.path("arguments")).length>32768)throw new Gateway.Failure("INVALID_TOOL_ARGUMENTS");
        var scope=principal.scope();if(!Gateway.hash(scope).equals(principal.bindingId()))throw new Gateway.Failure("FORBIDDEN_SCOPE");Path dir=directory(scope),file=dir.resolve("binding.json");if(!Files.isRegularFile(file))throw new Gateway.Failure("BINDING_NOT_FOUND");var binding=JSON.readValue(Files.readAllBytes(file),Binding.class);if(!binding.scope().equals(scope))throw new Gateway.Failure("FORBIDDEN_SCOPE");approve(binding.source(),binding.endpoint(),binding.approvedTools(),policies);
        String operation=input.path("operationId").asText();var journal=new OperationJournal(dir.resolve("operations"));
        gateway.testCall(scope,binding,operation,input.path("tool").asText(),JSON.convertValue(input.path("arguments"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}),journal,()->append(scope,dir,Gateway.hash(operation)));
        return receipt(journal.read(Gateway.hash(operation)),true);
    }
    private void append(ResourceTestScope scope,Path dir,String key){
        synchronized(lock(scope)){try(var channel=FileChannel.open(dir.resolve("index"),Set.of(StandardOpenOption.CREATE,StandardOpenOption.WRITE,StandardOpenOption.APPEND),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))){var bytes=ByteBuffer.wrap((key+"\n").getBytes(StandardCharsets.US_ASCII));while(bytes.hasRemaining())channel.write(bytes);channel.force(true);}catch(Exception e){throw new Gateway.Failure("JOURNAL_UNAVAILABLE");}}
    }
    Object query(JsonNode input)throws Exception{
        fields(input,"scope","operationId","cursor","limit");var scope=scope(input);if(input.has("cursor")&&!input.path("cursor").isTextual())throw new Gateway.Failure("INVALID_CURSOR");Path dir=root.resolve(Gateway.hash(scope));var journal=Files.isDirectory(dir.resolve("operations"))?new OperationJournal(dir.resolve("operations")):null;
        if(input.has("operationId")){if(input.has("cursor")||input.has("limit"))throw new Gateway.Failure("INVALID_MANAGEMENT_REQUEST");String op=input.path("operationId").asText();if(!input.path("operationId").isTextual()||!op.matches("[A-Za-z0-9_-]{1,128}"))throw new Gateway.Failure("INVALID_OPERATION_ID");var item=journal==null?null:journal.read(Gateway.hash(op));if(item==null)throw new Gateway.Failure("OPERATION_NOT_FOUND");if(!JSON.valueToTree(scope).equals(item.path("scope")))throw new Gateway.Failure("FORBIDDEN_SCOPE");return receipt(item,true);}
        long cursor=0;try{String raw=input.path("cursor").asText("0");if(!raw.matches("[0-9]{1,15}"))throw new IllegalArgumentException();cursor=Long.parseLong(raw);}catch(Exception e){throw new Gateway.Failure("INVALID_CURSOR");}
        int limit=input.path("limit").asInt(20);if(input.has("limit")&&(!input.path("limit").isIntegralNumber()||!input.path("limit").canConvertToInt())||limit<1||limit>50)throw new Gateway.Failure("INVALID_LIMIT");var items=new ArrayList<Object>();Path index=dir.resolve("index");long next=cursor;
        if(Files.isRegularFile(index))try(var channel=FileChannel.open(index,StandardOpenOption.READ)){
            long records=channel.size()/65;if(cursor>records)throw new Gateway.Failure("INVALID_CURSOR");channel.position(cursor*65);var bytes=ByteBuffer.allocate(65);
            while(next<records&&items.size()<limit){bytes.clear();while(bytes.hasRemaining()){if(channel.read(bytes)<0)throw new Gateway.Failure("JOURNAL_UNAVAILABLE");}String key=new String(bytes.array(),0,64,StandardCharsets.US_ASCII);if(!key.matches("[a-f0-9]{64}"))throw new Gateway.Failure("JOURNAL_UNAVAILABLE");var item=journal==null?null:journal.read(key);if(item==null||!JSON.valueToTree(scope).equals(item.path("scope")))throw new Gateway.Failure("JOURNAL_UNAVAILABLE");items.add(receipt(item,false));next++;}
            return Map.of("items",items,"nextCursor",next<records?Long.toString(next):"","scope",scope);
        }
        if(cursor!=0)throw new Gateway.Failure("INVALID_CURSOR");return Map.of("items",items,"nextCursor","","scope",scope);
    }
    private ObjectNode receipt(JsonNode record,boolean detail){var out=JSON.createObjectNode();for(String field:List.of("operationId","tool","catalogHash","startedAt","completedAt"))if(record.has(field))out.set(field,record.get(field));out.put("state",record.path("state").asText());out.put("purpose","management-test");if(detail){out.set("arguments",redact(record.path("arguments")));if(record.has("result"))out.set("result",redact(record.get("result")));}return out;}
    static JsonNode redact(JsonNode input){if(input.isObject()){var out=JSON.createObjectNode();input.fields().forEachRemaining(e->{String key=e.getKey().toLowerCase(Locale.ROOT).replaceAll("[_-]","");out.set(e.getKey(),key.matches(".*(password|secret|token|authorization|apikey|credential).*")?JSON.getNodeFactory().textNode("[REDACTED]"):redact(e.getValue()));});return out;}if(input.isArray()){var out=JSON.createArrayNode();input.forEach(n->out.add(redact(n)));return out;}if(input.isTextual())return JSON.getNodeFactory().textNode(input.asText().replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/-]+=*","Bearer [REDACTED]"));return input;}
}
