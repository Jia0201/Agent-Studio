package io.agentstudio.platform;
import static io.agentstudio.platform.Jdbc.*;
import com.sun.net.httpserver.HttpExchange;
import java.util.*;

final class ExperienceApplicationsApi {
    final ExperienceApplications experiences;
    ExperienceApplicationsApi(ExperienceApplications experiences){this.experiences=experiences;}
    static int positive(String value){if(value==null||!value.matches("[1-9][0-9]{0,5}"))throw fail(400,"INVALID_EXPERIENCE_PAGE");return Integer.parseInt(value);}
    AccountApi.Result handle(HttpExchange x,Accounts.Actor actor)throws Exception{
        String path=x.getRequestURI().getPath(),method=x.getRequestMethod(),key=x.getRequestHeaders().getFirst("Idempotency-Key");var q=AccountApi.query(x.getRequestURI().getRawQuery());
        if(path.equals("/api/studio/experiences")){
            if(method.equals("GET")){if(!Set.of("search","page","pageSize").containsAll(q.keySet()))throw fail(400,"INVALID_EXPERIENCE_QUERY");return AccountApi.ok(experiences.list(actor,q.getOrDefault("search",""),positive(q.getOrDefault("page","1")),positive(q.getOrDefault("pageSize","12"))));}
            if(method.equals("POST"))return new AccountApi.Result(201,experiences.create(actor,PlatformServer.body(x),key));
            throw fail(405,"METHOD_NOT_ALLOWED");
        }
        if(!path.startsWith("/api/studio/experiences/"))return null;String[] p=path.split("/");if(p.length<5)throw fail(404,"EXPERIENCE_NOT_FOUND");String id=LegacyDefinitions.uuid(p[4]);if(!q.isEmpty())throw fail(400,"INVALID_EXPERIENCE_QUERY");
        if(p.length==5&&method.equals("GET"))return AccountApi.ok(experiences.detail(actor,id));
        if(p.length==6&&p[5].equals("draft")&&method.equals("PATCH"))return AccountApi.ok(experiences.saveDraft(actor,id,AgentApplicationsApi.revision(x.getRequestHeaders().getFirst("If-Match")),PlatformServer.body(x),key));
        if(p.length==6&&p[5].equals("publish")&&method.equals("POST"))return AccountApi.ok(experiences.publish(actor,id,PlatformServer.body(x),key));
        if(p.length==6&&p[5].equals("unpublish")&&method.equals("POST"))return AccountApi.ok(experiences.unpublish(actor,id,PlatformServer.body(x),key));
        throw fail(405,"METHOD_NOT_ALLOWED");
    }
}
