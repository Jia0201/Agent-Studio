package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.A2uiCardsApi;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.applications.AgentTestingApi;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.applications.EvaluationAgent;
import io.agentstudio.platform.applications.ModelDefaultApi;
import io.agentstudio.platform.applications.PublicationApi;
import io.agentstudio.platform.applications.SkillBuilderAgent;
import io.agentstudio.platform.applications.SkillBuilderApi;
import io.agentstudio.platform.applications.SkillBuilderService;
import io.agentstudio.platform.persistence.SkillBuilderStore;
import io.agentstudio.platform.applications.SkillBuilderModel;
import io.agentstudio.platform.channels.ExperienceApplications;
import io.agentstudio.platform.channels.ExperienceApplicationsApi;
import io.agentstudio.platform.channels.ExperienceChannelApi;
import io.agentstudio.platform.channels.ExperienceConsumerApi;
import io.agentstudio.platform.channels.ExperienceConsumers;
import io.agentstudio.platform.channels.ExperienceEntryApi;
import io.agentstudio.platform.channels.ExternalAgentApi;
import io.agentstudio.platform.channels.GrantedExperienceExecution;
import io.agentstudio.platform.channels.MobileChannelApi;
import io.agentstudio.platform.channels.MobileExperienceApi;
import io.agentstudio.platform.channels.PublishedChannelsApi;
import io.agentstudio.platform.channels.PublishedExecution;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.evaluation.EvaluationApi;
import io.agentstudio.platform.evaluation.EvaluationChecks;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.SandboxSettingsApi;
import io.agentstudio.platform.execution.WorkbenchDispatch;
import io.agentstudio.platform.http.AgentGatewaySettingsApi;
import io.agentstudio.platform.http.ModelGatewaySettingsApi;
import io.agentstudio.platform.http.ConsumerRoutes;
import io.agentstudio.platform.http.ContextCompactionApi;
import io.agentstudio.platform.http.DirectoryRoutes;
import io.agentstudio.platform.http.KnowledgeApi;
import io.agentstudio.platform.http.ResourceRoutes;
import io.agentstudio.platform.http.StudioDirectoryApi;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.identity.AccountApi;
import io.agentstudio.platform.identity.AccountAssets;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeClient;
import io.agentstudio.platform.models.ArtifactApi;
import io.agentstudio.platform.models.AssetLibraryApi;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.models.ModelAssets;
import io.agentstudio.platform.observability.ObservabilityApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.ExternalAgentConnectionsApi;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.McpDirectoryCache;
import io.agentstudio.platform.resources.McpGatewayPolicyApi;
import io.agentstudio.platform.resources.McpManagementApi;
import io.agentstudio.platform.resources.McpWorkspace;
import io.agentstudio.platform.resources.McpWorkspaceApi;
import io.agentstudio.platform.resources.McpWorkspaceCredentialApi;
import io.agentstudio.platform.resources.PlatformMcpManagement;
import io.agentstudio.platform.resources.PlatformMcpWorkspaceGateway;
import io.agentstudio.platform.resources.ResourceEntry;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.RuntimeResourcesApi;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;
import io.agentstudio.platform.resources.SkillRuntimeFiles;
import io.agentstudio.platform.resources.SkillScripts;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.resources.SkillWorkspaceChecks;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;

/** Spring-managed workbench services, caches, pools and HTTP route handlers. */
@Configuration(proxyBeanMethods = false)
public class WorkbenchConfiguration {

    static final class ChallengeCleanupPool implements AutoCloseable {
        final ThreadPoolExecutor executor;
        private final StudioExecutors pools;

        ChallengeCleanupPool(StudioExecutors pools) {
            this.pools = pools;
            this.executor = pools.workers(StudioExecutors.Lane.CHALLENGE_CLEANUP);
        }

        @Override
        public void close() {
            pools.close(executor);
        }
    }

    @Bean
    Accounts workbenchAccounts(Jdbc db, PlatformApplication.Inputs inputs) {
        if (inputs.account == null) return null;
        return new Accounts(db, false);
    }

    @Bean
    SkillScripts skillScripts(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<DefinitionCompiler> compiler)
            throws Exception {
        if (inputs.account == null) return null;
        var scripts = SkillScripts.configured(config);
        compiler.ifPresent(c -> c.skillScripts(scripts));
        return scripts;
    }

    @Bean
    SkillPackagesApi.Blobs skillPackageBlobs(PlatformApplication.Inputs inputs) {
        if (inputs.account == null) return null;
        return packages(inputs.assets);
    }

    @Bean
    SkillPackagesApi skillPackagesApi(
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<SkillPackagesApi.Blobs> packages,
            Optional<SkillScripts> scripts) {
        if (inputs.account == null) return null;
        return new SkillPackagesApi(resources.orElseThrow(), packages.orElse(null), scripts.orElse(null));
    }

    @Bean
    InternalSkillAccess internalSkillAccess(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<SkillPackagesApi> archive,
            Optional<SkillPackagesApi.Blobs> packages,
            Optional<SkillScripts> scripts,
            Optional<DefinitionCompiler> compiler,
            Optional<ExecutionLinks> execution) {
        if (inputs.account == null) return null;
        return buildSkillAccess(
                config,
                archive.orElseThrow(),
                packages.orElse(null),
                scripts.orElse(null),
                compiler.orElse(null),
                execution.orElse(null));
    }

    @Bean
    SessionFiles sessionFiles(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<SkillPackagesApi.Blobs> packages,
            Optional<ExecutionLinks> execution,
            Optional<InternalSkillAccess> access) {
        if (inputs.account == null) return null;
        return buildSessionFiles(
                config,
                resources.orElseThrow(),
                packages.orElse(null),
                execution.orElse(null),
                access.orElse(null));
    }

    @Bean
    KnowledgeService knowledgeService(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<SkillPackagesApi> archive,
            Optional<SkillScripts> scripts,
            Optional<InternalSkillAccess> access,
            Optional<DefinitionCompiler> compiler) {
        if (inputs.account == null) return null;
        return buildKnowledge(
                config,
                store,
                resources.orElseThrow(),
                inputs.assets,
                archive.orElseThrow(),
                scripts.orElse(null),
                access.orElse(null),
                compiler.orElse(null));
    }

    @Bean
    AccountAssets accountAssets(
            PlatformApplication.Inputs inputs, Optional<Accounts> accounts) {
        if (inputs.account == null) return null;
        return avatars(accounts.orElseThrow(), inputs.assets);
    }

    @Bean
    PublicationApi publicationApi(
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution) {
        if (inputs.account == null) return null;
        return PublicationApi.connected(store, resources.orElseThrow(), execution.orElse(null));
    }

    @Bean
    PublishedExecution publishedExecution(
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            Optional<PublicationApi> publication) {
        if (inputs.account == null) return null;
        return new PublishedExecution(
                store, resources.orElseThrow(), execution.orElse(null), publication.orElseThrow().publications);
    }

    @Bean
    MobileExperienceApi mobileExperienceApi(
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<PublishedExecution> published) {
        if (inputs.account == null) return null;
        return new MobileExperienceApi(resources.orElseThrow(), published.orElseThrow());
    }

    @Bean
    Channels workbenchChannels(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Accounts> accounts,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            Optional<PublicationApi> publication,
            Optional<MobileExperienceApi> mobile,
            Optional<AccountAssets> avatars)
            throws Exception {
        if (inputs.account == null) return null;
        return channels(
                accounts.orElseThrow(),
                resources.orElseThrow(),
                PlatformApplication.strings(inputs.account.path("origins")),
                store,
                execution.orElse(null),
                publication.orElseThrow(),
                mobile.orElseThrow(),
                avatars.orElse(null),
                config);
    }

    @Bean
    SkillWorkspaceApi skillWorkspaceApi(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<DefinitionCompiler> compiler,
            Optional<SkillPackagesApi.Blobs> packages,
            Optional<SkillScripts> scripts,
            Optional<InternalSkillAccess> access) {
        if (inputs.account == null) return null;
        return skills(
                resources.orElseThrow(),
                compiler.orElse(null),
                packages.orElse(null),
                config,
                scripts.orElse(null),
                access.orElse(null));
    }

    @Bean
    SkillBuilderApi skillBuilderApi(PlatformConfiguration config, Optional<SkillWorkspaceApi> skills,
            Optional<ExecutionLinks> execution) {
        return skills.map(workspace -> skillBuilder(config, workspace, execution.orElse(null))).orElse(null);
    }

    static SkillBuilderApi skillBuilder(PlatformConfiguration config, SkillWorkspaceApi skills,
            ExecutionLinks execution) {
        boolean isolated = config.enabled("STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED")
                || config.origins().isolatedSessions();
        var model = SkillBuilderModel.agent(skills.resources, execution, isolated);
        var service = new SkillBuilderService(skills, new SkillBuilderAgent(model),
                new SkillBuilderStore(skills.resources.db));
        return new SkillBuilderApi(service);
    }

    @Bean
    DesignDocumentsApi designDocumentsApi(
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources) {
        if (inputs.account == null) return null;
        return new DesignDocumentsApi(resources.orElseThrow(), store);
    }

    @Bean
    ModelAssets modelAssets(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources)
            throws Exception {
        if (inputs.account == null) return null;
        return media(resources.orElseThrow(), inputs.assets, config);
    }

    @Bean(destroyMethod = "close")
    ModelApi modelApi(
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<Accounts> accounts,
            Optional<ModelAssets> media,
            StudioExecutors pools) {
        if (inputs.account == null) return null;
        var models = new ModelApi(resources.orElseThrow(), accounts.orElseThrow(), pools);
        models.models.setModelAssets(media.orElseThrow());
        return models;
    }

    @Bean(destroyMethod = "close")
    AgentTestingApi agentTestingApi(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            StudioExecutors pools) {
        if (inputs.account == null) return null;
        return new AgentTestingApi(resources.orElseThrow(), store, execution.orElse(null), pools, config);
    }

    @Bean(destroyMethod = "close")
    StudioDirectoryApi studioDirectoryApi(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            StudioExecutors pools) {
        if (inputs.account == null) return null;
        return new StudioDirectoryApi(resources.orElseThrow(), store, execution.orElse(null), pools, config);
    }

    @Bean
    AgentApplicationsApi agentApplicationsApi(
            PlatformApplication.Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            Optional<StudioDirectoryApi> directory) {
        if (inputs.account == null) return null;
        return new AgentApplicationsApi(
                store, resources.orElseThrow(), execution.orElse(null), directory.orElseThrow().historyReaders());
    }

    @Bean(destroyMethod = "close")
    WorkbenchDispatch workbenchDispatch(
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            StudioExecutors pools) {
        if (inputs.account == null) return null;
        var dispatch = new WorkbenchDispatch(resources.orElseThrow().db, pools);
        execution.ifPresent(exec -> exec.workbenchDispatch(dispatch));
        return dispatch;
    }

    @Bean(destroyMethod = "close")
    ChallengeCleanupPool challengeCleanupPool(
            PlatformApplication.Inputs inputs, StudioExecutors pools) {
        if (inputs.account == null) return null;
        return new ChallengeCleanupPool(pools);
    }

    @Bean(destroyMethod = "close")
    McpDirectoryCache mcpDirectoryCache(
            PlatformConfiguration config, PlatformApplication.Inputs inputs) {
        if (inputs.account == null) return null;
        return McpDirectoryCache.open(config);
    }

    @Bean
    McpWorkspace mcpWorkspace(
            PlatformApplication.Inputs inputs,
            Optional<Resources> resources,
            Optional<McpDirectoryCache> mcpCache) {
        if (inputs.account == null) return null;
        var res = resources.orElseThrow();
        return new McpWorkspace(
                res,
                inputs.management == null
                        ? (PlatformMcpWorkspaceGateway) null
                        : new PlatformMcpWorkspaceGateway(res, inputs.management),
                mcpCache.orElse(null));
    }

    @Bean
    McpWorkspaceApi mcpWorkspaceApi(
            PlatformApplication.Inputs inputs, Optional<McpWorkspace> workspace) {
        if (inputs.account == null) return null;
        return new McpWorkspaceApi(workspace.orElseThrow());
    }

    @Bean
    AccountApi accountApi(
            PlatformApplication.Inputs inputs,
            Optional<Accounts> accounts,
            Optional<AccountAssets> avatars,
            Optional<ChallengeCleanupPool> cleanup) {
        if (inputs.account == null) return null;
        return new AccountApi(
                accounts.orElseThrow(),
                PlatformApplication.strings(inputs.account.path("origins")),
                inputs.account.path("secureCookie").asBoolean(true),
                avatars.orElse(null),
                true,
                cleanup.orElseThrow().executor);
    }

    @Bean
    DirectoryRoutes directoryRoutes(
            PlatformApplication.Inputs inputs,
            Optional<Accounts> accounts,
            Optional<Resources> resources,
            Optional<AgentApplicationsApi> applications,
            Optional<PublicationApi> publication,
            Optional<DesignDocumentsApi> documents,
            Optional<StudioDirectoryApi> directory,
            Optional<MobileExperienceApi> mobile,
            Optional<SkillWorkspaceApi> skills,
            Optional<McpWorkspaceApi> mcp) {
        if (inputs.account == null) return null;
        var mobileApi = mobile.orElseThrow();
        var skillsApi = skills.orElseThrow();
        var mcpApi = mcp.orElseThrow();
        return new DirectoryRoutes(
                resources.orElseThrow(),
                applications.orElseThrow(),
                publication.orElseThrow(),
                documents.orElseThrow(),
                directory.orElseThrow(),
                mobileApi,
                skillsApi,
                mcpApi,
                new ResourceEntry(
                        accounts.orElseThrow(), skillsApi, mcpApi, mobileApi.homes::directoryRecord));
    }

    @Bean
    WorkbenchApi workbenchApi(
            PlatformConfiguration config,
            PlatformApplication.Inputs inputs,
            Optional<Accounts> accounts,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            Optional<KnowledgeService> knowledge,
            Optional<PublishedExecution> published,
            Optional<Channels> channels,
            Optional<SkillPackagesApi> archive,
            Optional<SkillWorkspaceApi> skills,
            Optional<SkillBuilderApi> skillBuilder,
            Optional<SessionFiles> files,
            Optional<ModelAssets> media,
            Optional<ModelApi> models,
            Optional<AgentTestingApi> testing,
            Optional<AgentApplicationsApi> applications,
            Optional<McpWorkspaceApi> mcp,
            Optional<AccountApi> identity,
            Optional<DirectoryRoutes> pages,
            Optional<SkillScripts> scripts,
            Optional<WorkbenchDispatch> dispatch) {
        if (inputs.account == null) return null;
        return buildWorkbenchApi(
                config,
                accounts.orElseThrow(),
                resources.orElseThrow(),
                execution.orElse(null),
                inputs.management,
                knowledge.orElseThrow(),
                published.orElseThrow(),
                channels.orElseThrow(),
                archive.orElseThrow(),
                skills.orElseThrow(),
                skillBuilder.orElseThrow(),
                files.orElse(null),
                media.orElseThrow(),
                models.orElseThrow(),
                testing.orElseThrow(),
                applications.orElseThrow(),
                mcp.orElseThrow(),
                identity.orElseThrow(),
                pages.orElseThrow(),
                scripts.orElse(null));
    }

    @Bean
    ApplicationRunner preloadAgents(ConfigurationStore store, Optional<ExecutionLinks> execution,
            Optional<StudioDirectoryApi> directory, Optional<AgentApplicationsApi> applications,
            PlatformConfiguration config) {
        if (execution.isEmpty() || !execution.get().scopedSessions() || directory.isEmpty()) return args -> {};
        var loader = new AgentPreloader(store, execution.get(), directory.get().historyReaders());
        store.afterSave(loader::saved);
        return args -> {
            loader.start();
            applications.ifPresent(app -> app.builders.start(config.value("STUDIO_BUILDER_MODEL")));
        };
    }

    @Bean
    ApplicationRunner modelRecoveryRunner(
            PlatformConfiguration config, Optional<ModelApi> models) {
        return args -> {
            if (config.modelRecoveryEnabled() && models.isPresent()) models.get().models.recover();
        };
    }

    record Channels(ConsumerRoutes routes, ExperienceApplicationsApi applications, AgentIconsApi icons) {}

    static InternalSkillAccess buildSkillAccess(
            PlatformConfiguration config,
            SkillPackagesApi archive,
            SkillPackagesApi.Blobs packages,
            SkillScripts scripts,
            DefinitionCompiler compiler,
            ExecutionLinks execution) {
        if (scripts != null && (compiler == null || packages == null || execution == null))
            throw new IllegalArgumentException("Skill scripts require storage and execution integration");
        var access = scripts == null ? null : new InternalSkillAccess(config, archive, scripts);
        if (access != null) execution.pythonAnalysis(access.python());
        return access;
    }

    static SessionFiles buildSessionFiles(
            PlatformConfiguration config,
            Resources resources,
            SkillPackagesApi.Blobs packages,
            ExecutionLinks execution,
            InternalSkillAccess access) {
        String token = config.value("STUDIO_PLATFORM_RESOURCE_TOKEN");
        var files =
                config.origins().scopedSessions()
                                && execution != null
                                && packages != null
                                && token != null
                                && !token.isBlank()
                        ? new SessionFiles(
                                resources, packages, access != null, config.origins().sessionMode())
                        : null;
        if (files != null) {
            execution.sessionFiles(files);
            if (access != null) access.sessionFiles(files);
        }
        return files;
    }

    static KnowledgeService buildKnowledge(
            PlatformConfiguration config,
            ConfigurationStore store,
            Resources resources,
            JsonNode asset,
            SkillPackagesApi archive,
            SkillScripts scripts,
            InternalSkillAccess access,
            DefinitionCompiler compiler) {
        var knowledge =
                new KnowledgeService(
                        resources, knowledgeBlobs(config, asset),
                        access == null ? null : access.knowledge(archive, scripts),
                        KnowledgeModels.platform(resources), new KnowledgeClient(config));
        store.knowledge(knowledge);
        if (compiler != null) {
            compiler.knowledge(knowledge);
            store.staticMcp(compiler::hasStaticMcp);
        }
        store.freezeWith(new ExecutionResources(resources, scripts)::freezeDefinition);
        return knowledge;
    }

    static WorkbenchApi buildWorkbenchApi(
            PlatformConfiguration config,
            Accounts accounts,
            Resources resources,
            ExecutionLinks execution,
            PlatformMcpManagement management,
            KnowledgeService knowledge,
            PublishedExecution published,
            Channels channels,
            SkillPackagesApi archive,
            SkillWorkspaceApi skills,
            SkillBuilderApi skillBuilder,
            SessionFiles files,
            ModelAssets media,
            ModelApi models,
            AgentTestingApi testing,
            AgentApplicationsApi applications,
            McpWorkspaceApi mcp,
            AccountApi identity,
            DirectoryRoutes pages,
            SkillScripts scripts) {
        boolean builderSandbox =
                config.enabled("STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED")
                        || config.origins().isolatedSessions();
        var routes =
                List.<WorkbenchApi.AuthenticatedRoute>of(
                        new KnowledgeApi(knowledge)::handle,
                        new ObservabilityApi(config)::handle,
                        new EvaluationApi(
                                        config,
                                        resources,
                                        new EvaluationAgent(testing, builderSandbox, config.evaluation()),
                                        new EvaluationChecks(knowledge, skills))
                                ::handle,
                        channels.routes.consumers()::handleManagement,
                        channels.routes.experience()::management,
                        channels.applications::handle,
                        new ExternalAgentConnectionsApi(resources)::handle,
                        new ModelDefaultApi(resources, applications.builders)::handle,
                        new AgentGatewaySettingsApi(execution)::handle,
                        new ModelGatewaySettingsApi(resources.gatewayTraffic, resources.gatewayStore)::handle,
                        new ContextCompactionApi(execution, resources.db)::handle,
                        new SandboxSettingsApi(config.origins().sessionMode(), execution, scripts)::handle,
                        new McpGatewayPolicyApi(management)::handle,
                        new AgentBuilderApi(
                                        applications,
                                        config.value("STUDIO_BUILDER_MODEL"),
                                        builderSandbox,
                                        config.evaluation())
                                ::handle,
                        skillBuilder::handle,
                        new A2uiCardsApi(resources, execution, builderSandbox)::handle,
                        testing::handle,
                        (exchange, actor) -> SessionFiles.handle(exchange, actor, files),
                        new AssetLibraryApi(models.models, config)::handle,
                        new ArtifactApi(media)::handle,
                        channels.icons::handle,
                        new McpManagementApi(resources, management)::handle,
                        new McpWorkspaceCredentialApi(resources, management)::handle,
                        mcp::handle,
                        new RuntimeResourcesApi(resources)::handle,
                        archive::handle,
                        skills::handle,
                        new PublishedChannelsApi(published)::handle,
                        channels.routes.mobile()::bootstrap);
        return new WorkbenchApi(
                identity,
                pages,
                new ResourceRoutes(accounts, resources),
                channels.routes,
                routes,
                models,
                new ExternalAgentApi(resources, published, io.agentstudio.platform.config.ExternalStreamSettings.from(config)));
    }

    static Channels channels(
            Accounts accounts,
            Resources resources,
            Set<String> origins,
            ConfigurationStore store,
            ExecutionLinks execution,
            PublicationApi publication,
            MobileExperienceApi mobile,
            AccountAssets avatars,
            PlatformConfiguration config)
            throws Exception {
        var mobileOrigins = config.mobileOrigins();
        var icons = new AgentIconsApi(accounts, resources, avatars == null ? null : avatars.blobs);
        var channel = new MobileChannelApi(resources, mobile, origins, mobileOrigins, icons);
        boolean ready = execution != null && execution.executionGateway() && !mobileOrigins.isEmpty();
        var experiences =
                new ExperienceApplications(
                        resources,
                        store,
                        config.value("STUDIO_MOBILE_PUBLIC_BASE_URL"),
                        () -> ready,
                        () -> ready);
        var consumers = new ExperienceConsumers(resources, accounts, experiences, mobileOrigins);
        publication.publications.channels(execution != null, ready, execution != null);
        var routes =
                new ConsumerRoutes(
                        new ExperienceEntryApi(experiences),
                        new ExperienceConsumerApi(consumers),
                        new ExperienceChannelApi(
                                consumers,
                                execution == null
                                        ? null
                                        : new GrantedExperienceExecution(store, execution),
                                icons),
                        channel);
        return new Channels(routes, new ExperienceApplicationsApi(experiences), icons);
    }

    static AccountAssets avatars(Accounts accounts, JsonNode asset) {
        if (asset == null) return null;
        return new AccountAssets(
                accounts,
                AccountAssets.minio(
                        asset.path("endpoint").asText(),
                        asset.path("accessKey").asText(),
                        asset.path("secretKey").asText(),
                        asset.path("bucket").asText()));
    }

    static SkillPackagesApi.Blobs packages(JsonNode asset) {
        if (asset == null) return null;
        return blobs(asset, asset.path("bucket").asText());
    }

    static SkillPackagesApi.Blobs knowledgeBlobs(PlatformConfiguration config, JsonNode asset) {
        if (asset == null) return null;
        // Existing production installations without the knowledge service can still use assets.
        if (config.production() && config.value("STUDIO_KNOWLEDGE_SERVICE_TOKEN") == null
                && config.value("STUDIO_KNOWLEDGE_BUCKET") == null) return null;
        return blobs(asset, knowledgeBucket(config, asset));
    }

    static String knowledgeBucket(PlatformConfiguration config, JsonNode asset) {
        String bucket = config.production()
                ? config.required("STUDIO_KNOWLEDGE_BUCKET")
                : config.value("STUDIO_KNOWLEDGE_BUCKET");
        if (bucket == null) bucket = "ai-studio-knowledge-" + config.configured("STUDIO_ENV");
        if (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") || bucket.contains("..")
                || bucket.matches("[0-9]+([.][0-9]+){3}")
                || bucket.equalsIgnoreCase(asset.path("bucket").asText().strip()))
            throw new IllegalArgumentException("Invalid or shared STUDIO_KNOWLEDGE_BUCKET");
        return bucket;
    }

    private static SkillPackagesApi.Blobs blobs(JsonNode asset, String bucket) {
        return SkillPackagesApi.minio(
                asset.path("endpoint").asText(),
                asset.path("accessKey").asText(),
                asset.path("secretKey").asText(),
                bucket);
    }

    static SkillWorkspaceApi skills(
            Resources resources,
            DefinitionCompiler compiler,
            SkillPackagesApi.Blobs packages,
            PlatformConfiguration config,
            SkillScripts scripts,
            InternalSkillAccess access) {
        String ruffPath = config.value("STUDIO_SKILL_RUFF_PATH");
        boolean ready =
                config.enabled("STUDIO_SKILL_REFERENCES_ENABLED")
                        && compiler != null
                        && packages != null;
        if (ready) compiler.skillFiles(new SkillRuntimeFiles(resources, packages)::resolve);
        return new SkillWorkspaceApi(
                resources,
                packages,
                new SkillWorkspaceChecks(
                        ruffPath == null || ruffPath.isBlank() ? null : Path.of(ruffPath),
                        // Static checks must recognize the guest API even when no node is configured.
                        Set.of("STUDIO_INPUT", "STUDIO_ATTACHMENTS"),
                        ready),
                scripts,
                access);
    }

    static ModelAssets media(
            Resources resources, JsonNode asset, PlatformConfiguration config) throws Exception {
        int imageLimit = config.assetMaxBytes();
        long accountLimit = config.assetAccountMaxBytes();
        ModelAssets.Blobs imageBlobs = null;
        if (asset != null) {
            imageBlobs =
                    ModelAssets.minio(
                            asset.path("endpoint").asText(),
                            asset.path("accessKey").asText(),
                            asset.path("secretKey").asText(),
                            asset.path("bucket").asText(),
                            imageLimit);
        }
        String generatedDirectory = config.value("STUDIO_GENERATED_ASSET_DIRECTORY");
        return new ModelAssets(
                resources,
                imageBlobs,
                imageLimit,
                accountLimit,
                generatedDirectory == null || generatedDirectory.isBlank()
                        ? null
                        : Path.of(generatedDirectory));
    }
}
