package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Base64;

/** Resolves only a fixed, owner-authorized Skill archive. No filesystem or script execution. */
final class SkillRuntimeFiles {
    static final int MAX_DEFINITION_BYTES=8*1024*1024;
    static long putFile(ObjectNode files,String path,String content,long used)throws Exception{
        long next=used+ConfigurationStore.JSON.writeValueAsBytes(java.util.Map.of(path,content)).length-2+(files.isEmpty()?0:1);
        if(next>MAX_DEFINITION_BYTES)throw fail(413,"SKILL_DEFINITION_BUDGET_EXCEEDED");
        files.put(path,content);return next;
    }
    static void definitionBudget(JsonNode definition)throws Exception{
        if(ConfigurationStore.JSON.writeValueAsBytes(definition.path("definitionFiles")).length>MAX_DEFINITION_BYTES)
            throw fail(413,"SKILL_DEFINITION_BUDGET_EXCEEDED");
    }
    /** CP publication excludes these paths; reject before publishing rather than silently lose files. */
    static void path(String path){
        SkillPackagesApi.path(path);
        String lower=path.toLowerCase(java.util.Locale.ROOT);
        if(path.contains("..")||lower.endsWith(".log.jsonl"))throw fail(422,"SKILL_OFFICIAL_PATH_RESERVED");
        var reserved=java.util.Set.of("sessions","memory","logs","artifacts","inputs","outputs",".git");
        for(String segment:lower.split("/"))if(reserved.contains(segment))throw fail(422,"SKILL_OFFICIAL_PATH_RESERVED");
    }
    private final ExecutionResources resources;
    private final SkillPackagesApi.Blobs blobs;
    SkillRuntimeFiles(Resources resources,SkillPackagesApi.Blobs blobs){this.resources=new ExecutionResources(resources);this.blobs=blobs;}

    ObjectNode resolve(PlatformServer.Principal principal,JsonNode supplied)throws Exception {
        var pin=node(java.util.Map.of("id",supplied.path("id").asText(),"revision",supplied.path("revision").asText()));
        var fixed=resources.resource(principal,"agent-resource",pin);
        var payload=(ObjectNode)fixed.deepCopy();Resources.strip(payload);
        if(!Passwords.digest(json(payload)).equals(fixed.path("contentHash").asText()))throw fail(409,"SKILL_RESOURCE_HASH_MISMATCH");
        var manifest=fixed.path("manifest");
        if(!manifest.equals(supplied.path("manifest")))throw fail(409,"SKILL_RESOURCE_SNAPSHOT_MISMATCH");
        if(!fixed.path("type").asText().equals("skill")||!manifest.path("executionMode").asText().equals("instruction_only")||manifest.path("scriptsDeclared").asBoolean())throw fail(422,"SKILL_EXECUTION_MODE_NOT_AUTHORIZED");
        var result=ConfigurationStore.JSON.createObjectNode();
        if(!manifest.has("workspaceArchiveHash"))return result; // Original instruction-only records.
        String hash=manifest.path("workspaceArchiveHash").asText();
        if(!hash.matches("[a-f0-9]{64}"))throw fail(409,"SKILL_ARCHIVE_MISMATCH");
        if(blobs==null)throw fail(503,"SKILL_STORAGE_NOT_CONFIGURED");
        String key="skill-workspaces/"+principal.tenantId()+"/"+principal.workspaceId()+"/"+principal.userId()+"/"+hash+".json";
        byte[] archive;
        try{archive=blobs.get(key);}catch(Exception unavailable){throw fail(503,"SKILL_ARCHIVE_UNAVAILABLE");}
        if(archive==null||archive.length>SkillWorkspaceFiles.MAX_WIRE||!SkillPackagesApi.digest(archive).equals(hash))throw fail(409,"SKILL_ARCHIVE_MISMATCH");
        var files=SkillWorkspaceFiles.normalize(ConfigurationStore.JSON.readTree(archive));
        if(!SkillWorkspaceFiles.index(files).equals(manifest.path("files")))throw fail(409,"SKILL_FILE_INDEX_MISMATCH");
        boolean instructions=false;
        for(var file:files){
            String path=file.path("path").asText();path(path);byte[] bytes=SkillWorkspaceFiles.bytes(file);
            if(path.equals("SKILL.md")){
                if(!SkillWorkspaceFiles.text(bytes).equals(manifest.path("instructions").asText()))throw fail(409,"SKILL_INSTRUCTIONS_MISMATCH");
                instructions=true;continue; // Compiler generates the official front matter.
            }
            String content;
            try{content=SkillWorkspaceFiles.text(bytes);}catch(ConfigurationStore.Failure binary){
                if(!binary.getMessage().equals("SKILL_TEXT_ENCODING_INVALID"))throw binary;
                content="base64:"+Base64.getEncoder().encodeToString(bytes);
            }
            result.put(path,content);
        }
        if(!instructions)throw fail(409,"SKILL_INSTRUCTIONS_MISMATCH");
        return result;
    }
}
