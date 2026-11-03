package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;
import java.util.*;

/** Presentation authority only. Source text always comes from the authenticated official run. */
final class ExperienceCardsApi {
    interface RunReader {JsonNode read(Accounts.Actor actor,String sessionId,String runId)throws Exception;}
    final Resources resources;final DesignDocumentsApi documents;final RunReader runs;
    ExperienceCardsApi(Resources resources,ConfigurationStore store,ExecutionLinks execution){this(resources,store,(a,s,r)->{if(execution==null)throw fail(503,"AGENT_RUNTIME_UNAVAILABLE");return new LegacyExecutionProjection(resources.db,store,execution).run(a,s,r);});}
    ExperienceCardsApi(Resources resources,ConfigurationStore store,RunReader reader){this.resources=resources;this.documents=new DesignDocumentsApi(resources,store);this.runs=reader;}
    static String trim(String value){return value.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$","");}
    static ArrayNode detect(String text){
        var empty=ConfigurationStore.JSON.createArrayNode();if(text==null||text.length()>200000)return empty;
        String source=trim(text).replaceFirst("(?s)^```(?:json)?\\s*\\n([\\s\\S]*?)\\n```$","$1");
        try{
            JsonNode value=ConfigurationStore.JSON.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(source);
            var cards=value!=null&&value.isArray()?(ArrayNode)value:ConfigurationStore.JSON.createArrayNode().add(value);
            if(cards.isEmpty()||cards.size()>8)return empty;var result=ConfigurationStore.JSON.createArrayNode();
            for(var c:cards){if(!c.isObject()||c.size()!=2||!c.path("cardId").isTextual()||!c.path("cardData").isObject())return empty;String id=trim(c.path("cardId").asText());if(id.isEmpty()||id.length()>120||!finite(c.path("cardData")))return empty;var card=result.addObject().put("cardId",id);card.set("cardData",c.path("cardData").deepCopy());}return result;
        }catch(Exception invalid){return empty;}
    }
    private static boolean finite(JsonNode node){if(node.isFloatingPointNumber()&&!Double.isFinite(node.doubleValue()))return false;if(node.isContainerNode())for(var item:node)if(!finite(item))return false;return true;}
    JsonNode resolve(Accounts.Actor actor,String sessionId,String runId)throws Exception{
        LegacyDefinitions.uuid(sessionId);LegacyDefinitions.uuid(runId);
        // This performs official-session and configuration scope checks, not a global run scan.
        var run=runs.read(actor,sessionId,runId);if(!run.path("id").asText().equals(runId)||!run.path("sessionId").asText().equals(sessionId))throw fail(404,"RUN_NOT_FOUND");
        String state=run.path("status").asText();if(state.equals("unknown"))throw fail(409,"CARD_RESULT_UNKNOWN");
        if(Set.of("failed","cancelled","timed_out").contains(state))throw fail(409,"CARD_RESULT_UNAVAILABLE");
        if(!state.equals("succeeded"))throw fail(409,"CARD_RESULT_PENDING");if(!run.at("/result/text").isTextual())throw fail(409,"CARD_RESULT_NOT_COLLECTED");
        long runTime;try{runTime=java.time.Instant.parse(run.path("createdAt").asText()).toEpochMilli();}catch(Exception missing){throw fail(409,"CARD_RUN_TIME_NOT_COLLECTED");}
        String text=run.at("/result/text").asText(),outputHash=ConfigurationStore.hash(text),scope=ConfigurationStore.hash("experience-cards:"+actor.tenantId()+":"+actor.spaceId()+":"+sessionId),key=runId;
        var detected=detect(text);
        return resources.db.tx(c->{
            resources.writeContext(c,actor);
            var cached=one(c,"SELECT digest,response_json FROM studio_v2_business_request WHERE actor_id=? AND scope_id=? AND request_key=?",actor.userId(),scope,key);
            if(cached!=null){String encoded=text(cached,"response_json");if(!Passwords.digest(encoded).equals(text(cached,"digest")))throw fail(409,"CARD_PRESENTATION_HASH_MISMATCH");var snapshot=ConfigurationStore.JSON.readTree(encoded);if(snapshot.path("runTime").asLong(Long.MIN_VALUE)!=runTime||!snapshot.path("outputHash").asText().equals(outputHash))throw fail(409,"CARD_RESULT_CHANGED");return snapshot.path("presentation").deepCopy();}
            var presentation=ConfigurationStore.JSON.createObjectNode();var items=presentation.putArray("items");var missing=presentation.putArray("missing");
            Set<String> wanted=new HashSet<>();for(var card:detected)wanted.add(card.path("cardId").asText());Map<String,JsonNode> published=new HashMap<>();
            if(!wanted.isEmpty())for(var row:rows(c,"SELECT r.id,v.body_json,v.content_hash,p.body_json AS published_json,p.content_hash AS published_hash,p.id AS published_id FROM studio_v2_resource r JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=(SELECT MAX(h.revision) FROM studio_v2_resource_version h WHERE h.resource_id=r.id AND h.created_at<=?) LEFT JOIN studio_v2_resource_version p ON p.resource_id=r.id AND p.id=JSON_VALUE(v.body_json,'$.publishedVersionId') WHERE r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.kind='result-card'",runTime,actor.tenantId(),actor.spaceId(),actor.userId())){
                String encoded=text(row,"body_json"),id=text(row,"id");if(!Passwords.digest(encoded).equals(text(row,"content_hash")))throw fail(409,"CARD_VERSION_HASH_MISMATCH");var wrapper=ConfigurationStore.JSON.readTree(encoded);if(!wrapper.path("publishedVersionId").isTextual())continue;
                String version=wrapper.path("publishedVersionId").asText();
                if(!version.equals(text(row,"published_id"))||!Passwords.digest(text(row,"published_json")).equals(text(row,"published_hash")))throw fail(409,"CARD_VERSION_HASH_MISMATCH");
                var doc=(ObjectNode)documents.validate(ConfigurationStore.JSON.readTree(text(row,"published_json")).path("document"));if(!doc.path("kind").asText().equals("result_card"))throw fail(409,"INVALID_PUBLISHED_CARD");String cardId=doc.path("cardId").asText(id);if(!wanted.contains(cardId))continue;doc.putObject("sampleData");
                var style=ConfigurationStore.JSON.createObjectNode().put("versionId",version);style.set("document",doc);if(published.putIfAbsent(cardId,style)!=null)throw fail(409,"CARD_ID_CONFLICT");
            }
            for(var card:detected){var style=published.get(card.path("cardId").asText());if(style==null)missing.add(card.path("cardId").asText());else{var item=(ObjectNode)card.deepCopy();item.setAll((ObjectNode)style);items.add(item);}}
            // Resolve the publication pointer at actual Run start, never today's pointer.
            // Missing styles are also immutable; a later publication cannot alter history.
            {var snapshot=ConfigurationStore.JSON.createObjectNode().put("runId",runId).put("sessionId",sessionId).put("outputHash",outputHash).put("runTime",runTime);snapshot.set("presentation",presentation);String encoded=json(snapshot);update(c,"INSERT INTO studio_v2_business_request VALUES (?,?,?,?,?)",actor.userId(),scope,key,Passwords.digest(encoded),encoded);audit(c,actor,"experience.cards.pinned",runId);}
            return presentation;
        });
    }
    AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
        String path=x.getRequestURI().getPath();if(!path.matches("/api/studio/experience/runs/[^/]+/cards"))return null;if(!x.getRequestMethod().equals("POST"))throw fail(405,"METHOD_NOT_ALLOWED");
        var query=AccountApi.query(x.getRequestURI().getRawQuery());if(query.size()!=1||!query.containsKey("sessionId"))throw fail(400,"SESSION_ID_REQUIRED");fields(PlatformServer.body(x));
        return AccountApi.ok(resolve(actor,query.get("sessionId"),path.split("/")[5]));
    }
}
