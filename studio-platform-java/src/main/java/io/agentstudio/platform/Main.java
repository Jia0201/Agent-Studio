package io.agentstudio.platform;

import com.zaxxer.hikari.*;
import java.nio.file.*;
import java.util.*;

public final class Main {
    public static void main(String[] args) throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(required("STUDIO_MYSQL_URL")); config.setUsername(required("STUDIO_MYSQL_USER")); config.setPassword(required("STUDIO_MYSQL_PASSWORD"));
        config.addDataSourceProperty("useLocalSessionState","true"); config.addDataSourceProperty("elideSetAutoCommits","true");
        String networkInterface=System.getenv("STUDIO_MYSQL_NETWORK_INTERFACE");
        if(networkInterface!=null && !networkInterface.isBlank()){
            var network=java.net.NetworkInterface.getByName(networkInterface);
            if(network==null || !network.isUp())throw new IllegalStateException("Configured MySQL network interface is unavailable");
            var address=network.inetAddresses().filter(java.net.Inet4Address.class::isInstance)
                .findFirst().orElseThrow(()->new IllegalStateException("Configured MySQL network interface has no IPv4 address"));
            config.addDataSourceProperty("socketFactory",DirectMysqlSocketFactory.class.getName());
            config.addDataSourceProperty("localSocketAddress",address.getHostAddress());
        }
        boolean mysqlLogin = Boolean.parseBoolean(System.getenv("STUDIO_MYSQL_LOGIN_V1"));
        config.setMaximumPoolSize(8); config.setMinimumIdle(mysqlLogin ? 1 : 0); config.setConnectionTimeout(5000); config.setValidationTimeout(2000); config.setInitializationFailTimeout(5000); config.setPoolName("studio-platform");
        if (!config.getJdbcUrl().startsWith("jdbc:mysql:")) throw new IllegalArgumentException("Platform requires MySQL");
        // Explicit bootstrap identities for the isolated development slice. No arbitrary identity headers.
        // Existing production account integration must be completed before exposing this listener.
        var principals = new HashMap<String,PlatformServer.Principal>();
        String principalsFile=System.getenv("STUDIO_PRINCIPALS_FILE");
        var configured = principalsFile==null ? ConfigurationStore.JSON.createArrayNode() : ConfigurationStore.JSON.readTree(Files.readString(Path.of(principalsFile)));
        for (var entry : configured) {
            String token = entry.path("token").asText(); if (token.length() < 32) throw new IllegalArgumentException("Invalid bootstrap token");
            if (principals.put(token,new PlatformServer.Principal(entry.path("tenantId").asText(),entry.path("workspaceId").asText(),entry.path("userId").asText())) != null) throw new IllegalArgumentException("Duplicate bootstrap token");
        }
        var pool = new HikariDataSource(config);
        var store=new ConfigurationStore(pool);
        AccountApi accountApi=null;
        String accountFile=System.getenv("STUDIO_ACCOUNT_CONFIG_FILE");
        if(accountFile!=null&&!accountFile.isBlank()){
            var account=ConfigurationStore.JSON.readTree(Files.readString(Path.of(accountFile)));
            var db=new Jdbc(pool);
            var origins=new HashSet<String>();account.path("origins").forEach(v->origins.add(v.asText()));
            var allowed=new HashSet<String>();account.path("testEndpoints").forEach(v->allowed.add(v.asText()));
            accountApi=new AccountApi(new Accounts(db,false,mysqlLogin),new Resources(db,Base64.getDecoder().decode(account.path("encryptionKey").asText()),allowed),origins,account.path("secureCookie").asBoolean(true));
        }
        if(accountApi==null && principals.isEmpty())throw new IllegalArgumentException("Configure account authentication or explicit isolated test identities");
        String assetFile=System.getenv("STUDIO_ASSET_CONFIG_FILE");
        if(accountApi!=null&&assetFile!=null){var asset=ConfigurationStore.JSON.readTree(Files.readString(Path.of(assetFile)));accountApi.assets=new AccountAssets(accountApi.accounts,AccountAssets.minio(asset.path("endpoint").asText(),asset.path("accessKey").asText(),asset.path("secretKey").asText(),asset.path("bucket").asText()));}
        ExecutionLinks execution=null;
        DefinitionCompiler compiler=null;
        String integrationFile=System.getenv("STUDIO_OFFICIAL_INTEGRATION_FILE");
        if(integrationFile!=null && !integrationFile.isBlank()) {
            var integration=ConfigurationStore.JSON.readTree(Files.readString(Path.of(integrationFile)));
            compiler=new DefinitionCompiler(integration.path("resources"),Path.of(required("STUDIO_MODEL_PIN_DIRECTORY")),accountApi==null?null:accountApi.resources)
                .fixedTeams("true".equals(System.getenv("STUDIO_FIXED_TEAM_ENABLED")))
                .fixedMemory("true".equals(System.getenv("STUDIO_FIXED_MEMORY_ENABLED")));
            String mcpUrl=System.getenv("STUDIO_MCP_MANAGEMENT_URL"),mcpToken=System.getenv("STUDIO_MCP_PLATFORM_TOKEN");
            if(mcpUrl!=null&&mcpToken!=null){var mcp=new PlatformMcpBindings(java.net.URI.create(mcpUrl),mcpToken,accountApi==null?null:accountApi.resources);compiler.mcpResolver(mcp::resolve);}
            var official=new OfficialServiceClient(java.net.URI.create(integration.path("baseUrl").asText()),integration.path("token").asText(),integration.path("scopes")).dynamicScopes("default").runtime(java.net.URI.create(integration.path("runtimeBaseUrl").asText()),integration.path("internalToken").asText());
            execution=new ExecutionLinks(pool,store,compiler,official);
            if("true".equals(System.getenv("STUDIO_FIXED_MEMORY_ENABLED")))execution.memoryProjection(new OfficialMemoryProjection(pool,official));
        }
        if(accountApi!=null)store.freezeWith(new ExecutionResources(accountApi.resources)::freezeDefinition);
        if(accountApi!=null)accountApi.agentApplications=new AgentApplicationsApi(store,accountApi.resources,execution);
        if(accountApi!=null)accountApi.publications=new PublicationApi(store,accountApi.resources,execution==null?null:execution::prepareConfiguration);
        if(accountApi!=null)accountApi.mobileExperience=new MobileExperienceApi(accountApi.resources,new PublishedExecution(store,accountApi.resources,execution,accountApi.publications.publications));
        if(accountApi!=null){
            accountApi.experienceCards=new ExperienceCardsApi(accountApi.resources,store,execution);
            accountApi.agentTesting=new AgentTestingApi(accountApi.resources,store,execution);
            accountApi.publishedChannels=new PublishedChannelsApi(accountApi.resources,accountApi.mobileExperience.execution);
            accountApi.externalAgents=new ExternalAgentApi(accountApi.resources,accountApi.mobileExperience.execution,accountApi.accounts);
            accountApi.runtimeResources=new RuntimeResourcesApi(accountApi.resources);
            String managementUrl=System.getenv("STUDIO_MCP_MANAGEMENT_URL"),managementToken=System.getenv("STUDIO_MCP_PLATFORM_TOKEN");
            accountApi.mcpManagement=new McpManagementApi(accountApi.resources,managementUrl==null||managementToken==null?null:new PlatformMcpManagement(java.net.URI.create(managementUrl),managementToken));
            PlatformMcpManagement management=managementUrl==null||managementToken==null?null:new PlatformMcpManagement(java.net.URI.create(managementUrl),managementToken);
            accountApi.mcpCredentials=new McpWorkspaceCredentialApi(accountApi.resources,management);
            accountApi.mcpWorkspaces=new McpWorkspaceApi(new McpWorkspace(accountApi.resources,management==null?(PlatformMcpWorkspaceGateway)null:new PlatformMcpWorkspaceGateway(accountApi.resources,java.net.URI.create(managementUrl),managementToken)));
            accountApi.agentIcons=new AgentIconsApi(accountApi.accounts,accountApi.resources,accountApi.assets==null?null:accountApi.assets.blobs);
            SkillPackagesApi.Blobs packages=null;
            if(assetFile!=null){var asset=ConfigurationStore.JSON.readTree(Files.readString(Path.of(assetFile)));packages=SkillPackagesApi.minio(asset.path("endpoint").asText(),asset.path("accessKey").asText(),asset.path("secretKey").asText(),asset.path("bucket").asText());}
            accountApi.skillPackages=new SkillPackagesApi(accountApi.resources,packages,List.of());
            String ruffPath=System.getenv("STUDIO_SKILL_RUFF_PATH");
            // Enable only after the matching official data-plane resource adapter has been loaded.
            boolean skillReferencesReady="true".equals(System.getenv("STUDIO_SKILL_REFERENCES_ENABLED"))&&compiler!=null&&packages!=null;
            if(skillReferencesReady)compiler.skillFiles(new SkillRuntimeFiles(accountApi.resources,packages)::resolve);
            accountApi.skillWorkspaces=new SkillWorkspaceApi(accountApi.resources,packages,new SkillWorkspaceChecks(ruffPath==null||ruffPath.isBlank()?null:Path.of(ruffPath),Set.of(),skillReferencesReady));
        }
        if(accountApi!=null)accountApi.studioDirectory=new StudioDirectoryApi(accountApi.resources,store,execution);
        if(accountApi!=null){
            accountApi.designDocuments=new DesignDocumentsApi(accountApi.resources,store);
            var mobileOrigins=new HashSet<String>();
            for(String origin:System.getenv().getOrDefault("STUDIO_MOBILE_AUDIENCE_ORIGINS","").split(","))if(!origin.isBlank())mobileOrigins.add(origin.trim());
            accountApi.mobileChannel=new MobileChannelApi(accountApi.resources,accountApi.mobileExperience,accountApi.origins,mobileOrigins);
            accountApi.mobileChannel.cards=accountApi.experienceCards;
            boolean experienceReady=execution!=null&&!mobileOrigins.isEmpty();
            var experiences=new ExperienceApplications(accountApi.resources,store,System.getenv("STUDIO_MOBILE_PUBLIC_BASE_URL"),()->experienceReady,()->experienceReady,()->experienceReady);
            var consumers=new ExperienceConsumers(accountApi.resources,accountApi.accounts,experiences,mobileOrigins);
            accountApi.experienceApplications=new ExperienceApplicationsApi(experiences);
            accountApi.experienceConsumer=new ExperienceConsumerApi(consumers);
            accountApi.experienceEntry=new ExperienceEntryApi(experiences);
            accountApi.experienceChannel=new ExperienceChannelApi(consumers,store,execution==null?null:new GrantedExperienceExecution(store,execution));
            accountApi.publications.publications.channels(execution!=null,execution!=null&&!mobileOrigins.isEmpty(),execution!=null);
        }
        if(accountApi!=null){accountApi.modelApi=new ModelApi(accountApi.resources,accountApi.accounts);}
        if(accountApi!=null){
            int imageLimit=(int)assetLimit("STUDIO_ASSET_MAX_BYTES","ASSET_MAX_BYTES",256L*1024*1024,1024L*1024*1024);
            long accountLimit=assetLimit("STUDIO_ASSET_ACCOUNT_MAX_BYTES","ASSET_ACCOUNT_MAX_BYTES",10L*1024*1024*1024,9007199254740991L);
            ModelAssets.Blobs imageBlobs=null;
            if(assetFile!=null){var asset=ConfigurationStore.JSON.readTree(Files.readString(Path.of(assetFile)));imageBlobs=ModelAssets.minio(asset.path("endpoint").asText(),asset.path("accessKey").asText(),asset.path("secretKey").asText(),asset.path("bucket").asText(),imageLimit);}
            String generatedDirectory=System.getenv("STUDIO_GENERATED_ASSET_DIRECTORY");
            var modelAssets=new ModelAssets(accountApi.resources,imageBlobs,imageLimit,accountLimit,
                generatedDirectory==null||generatedDirectory.isBlank()?null:Path.of(generatedDirectory));
            accountApi.artifacts=new ArtifactApi(modelAssets);
            accountApi.modelApi.models.modelAssets=modelAssets;
            accountApi.modelApi.models.recover();
        }
        var server = new PlatformServer(Integer.parseInt(System.getenv().getOrDefault("STUDIO_PLATFORM_PORT","18100")),store,principals,execution,accountApi);
        if(accountApi!=null&&System.getenv("STUDIO_PLATFORM_RESOURCE_TOKEN")!=null)server.modelCredentials(new InternalModelAccess(accountApi.resources,Path.of(required("STUDIO_MODEL_PIN_DIRECTORY")),required("STUDIO_PLATFORM_RESOURCE_TOKEN")));
        final AccountApi services=accountApi;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.close(); if(services!=null&&services.agentTesting!=null)services.agentTesting.close(); if(services!=null&&services.modelApi!=null)services.modelApi.close(); if(services!=null&&services.studioDirectory!=null)services.studioDirectory.close(); pool.close(); }));
        server.start(); System.out.println("studio-platform-java listening on 127.0.0.1:" + server.port());
    }
    private static String required(String name) { String value = System.getenv(name); if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name); return value; }
    static long assetLimit(String primary,String legacy,long fallback,long maximum){String value=System.getenv(primary);if(value==null)value=System.getenv(legacy);if(value==null)return fallback;try{long parsed=Long.parseLong(value);if(parsed<1024||parsed>maximum)throw new NumberFormatException();return parsed;}catch(NumberFormatException invalid){throw new IllegalArgumentException("Invalid media limit: "+primary);}}

}
