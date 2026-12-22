package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.A2uiCardsApi;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.applications.EvaluationAgent;
import io.agentstudio.platform.applications.AgentTestingApi;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.applications.ModelDefaultApi;
import io.agentstudio.platform.applications.PublicationApi;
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
import io.agentstudio.platform.execution.WorkbenchDispatch;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.evaluation.EvaluationApi;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.http.ConsumerRoutes;
import io.agentstudio.platform.http.DirectoryRoutes;
import io.agentstudio.platform.http.ResourceRoutes;
import io.agentstudio.platform.http.StudioDirectoryApi;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.identity.AccountApi;
import io.agentstudio.platform.identity.AccountAssets;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ArtifactApi;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.models.ModelAssets;
import io.agentstudio.platform.observability.ObservabilityApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.ExternalAgentConnectionsApi;
import io.agentstudio.platform.resources.InternalSkillAccess;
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
import io.agentstudio.platform.resources.SkillBuilderApi;
import io.agentstudio.platform.resources.SkillPackagesApi;
import io.agentstudio.platform.resources.SkillRuntimeFiles;
import io.agentstudio.platform.resources.SkillScripts;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.resources.SkillWorkspaceChecks;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.http.KnowledgeApi;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;

/** Owns the lifecycle of background tasks created by the workbench. */
record WorkbenchModules(
        WorkbenchApi api, AgentTestingApi testing, ModelApi models, StudioDirectoryApi directory,
        InternalSkillAccess skillAccess, SessionFiles sessionFiles, ThreadPoolExecutor maintenance, WorkbenchDispatch dispatch)
        implements AutoCloseable {

    static WorkbenchModules create(
            Accounts accounts,
            Resources resources,
            Set<String> origins,
            boolean secureCookie,
            ConfigurationStore store,
            ExecutionLinks execution,
            DefinitionCompiler compiler,
            JsonNode asset,
            PlatformMcpManagement management,
            PlatformConfiguration config)
            throws Exception {
        return create(
                accounts,
                resources,
                origins,
                secureCookie,
                store,
                execution,
                compiler,
                asset,
                management,
                config,
                StudioExecutors.from(config));
    }

    static WorkbenchModules create(
            Accounts accounts,
            Resources resources,
            Set<String> origins,
            boolean secureCookie,
            ConfigurationStore store,
            ExecutionLinks execution,
            DefinitionCompiler compiler,
            JsonNode asset,
            PlatformMcpManagement management,
            PlatformConfiguration config,
            StudioExecutors pools)
            throws Exception {
        boolean recoverModels = config.modelRecoveryEnabled();
        var scripts = SkillScripts.configured(config);
        var packages = packages(asset);
        var archive = new SkillPackagesApi(resources, packages, scripts);
        if (scripts != null && (compiler == null || packages == null || execution == null))
            throw new IllegalArgumentException("Skill scripts require storage and execution integration");
        var access = scripts == null ? null : new InternalSkillAccess(config, archive, scripts);
        if (access != null) execution.pythonAnalysis(access.python());
        String token = config.value("STUDIO_PLATFORM_RESOURCE_TOKEN");
        var files = config.origins().scopedSessions() && execution != null && packages != null
                && token != null && !token.isBlank()
                ? new SessionFiles(resources, packages, access != null, config.origins().sessionMode()) : null;
        if (files != null) {
            execution.sessionFiles(files);
            if (access != null) access.sessionFiles(files);
            if (config.enabled("STUDIO_AGENT_NATIVE_TOOLS")) execution.enableNativeTools(access);
        }
        if (compiler != null) compiler.skillScripts(scripts);
        var knowledge = new KnowledgeService(resources, packages,
                access == null ? null : access.knowledge(archive,scripts));
        store.knowledge(knowledge);
        if (compiler != null) compiler.knowledge(knowledge);
        store.freezeWith(new ExecutionResources(resources, scripts)::freezeDefinition);
        var avatars = avatars(accounts, asset);
        var publication =
                new PublicationApi(
                        store,
                        resources,
                        execution == null ? null : execution::prepareConfiguration);
        var published =
                new PublishedExecution(store, resources, execution, publication.publications);
        var mobile = new MobileExperienceApi(resources, published);
        var channels =
                channels(
                        accounts,
                        resources,
                        origins,
                        store,
                        execution,
                        publication,
                        mobile,
                        config);

        var skills = skills(resources, compiler, packages, config, scripts, access);
        boolean builderSandbox = config.enabled("STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED")
                || config.origins().isolatedSessions();
        var mcp =
                new McpWorkspaceApi(
                        new McpWorkspace(
                                resources,
                                management == null
                                        ? (PlatformMcpWorkspaceGateway) null
                                        : new PlatformMcpWorkspaceGateway(resources, management)));
        var documents = new DesignDocumentsApi(resources, store);
        var media = media(resources, asset, config);
        var models = new ModelApi(resources, accounts, pools);
        var testing = new AgentTestingApi(resources, store, execution, pools);
        var directory =
                new StudioDirectoryApi(
                        resources, store, execution, pools, config.value("STUDIO_PLATFORM_REDIS_FILE"));
        var applications = new AgentApplicationsApi(store, resources, execution, directory.historyReaders());
        var dispatch = new WorkbenchDispatch(resources.db, pools);
        if (execution != null) execution.workbenchDispatch(dispatch);
        var maintenance = pools.workers(StudioExecutors.Lane.CHALLENGE_CLEANUP);
        try {
            var identity = new AccountApi(accounts, origins, secureCookie, avatars, true, maintenance);
            models.models.setModelAssets(media);
            var pages =
                    new DirectoryRoutes(
                            resources,
                            applications,
                            publication,
                            documents,
                            directory,
                            mobile,
                            skills,
                            mcp,
                            new ResourceEntry(
                                    accounts, skills, mcp, mobile.homes::directoryRecord));
            var routes =
                    List.<WorkbenchApi.AuthenticatedRoute>of(
                            new KnowledgeApi(knowledge)::handle,
                            new ObservabilityApi(config)::handle,
                            new EvaluationApi(config, resources, new EvaluationAgent(testing, builderSandbox))::handle,
                            channels.routes.consumers()::handleManagement,
                            channels.routes.experience()::management,
                            channels.applications::handle,
                            new ExternalAgentConnectionsApi(resources)::handle,
                            new ModelDefaultApi(resources)::handle,
                            new AgentBuilderApi(applications, config.value("STUDIO_BUILDER_MODEL"), builderSandbox)
                                    ::handle,
                            new SkillBuilderApi(skills,
                                    SkillBuilderModel.agent(resources, execution, builderSandbox))
                                    ::handle,
                            new A2uiCardsApi(
                                            resources,
                                            SkillBuilderModel.agent(
                                                    resources, execution, builderSandbox))
                                    ::handle,
                            testing::handle,
                            (exchange, actor) -> SessionFiles.handle(exchange, actor, files),
                            new io.agentstudio.platform.models.AssetLibraryApi(models.models, config)::handle,
                            new ArtifactApi(media)::handle,
                            new AgentIconsApi(
                                            accounts,
                                            resources,
                                            avatars == null ? null : avatars.blobs)
                                    ::handle,
                            new McpManagementApi(resources, management)::handle,
                            new McpWorkspaceCredentialApi(resources, management)::handle,
                            mcp::handle,
                            new RuntimeResourcesApi(resources)::handle,
                            archive::handle,
                            skills::handle,
                            new PublishedChannelsApi(published)::handle,
                            channels.routes.mobile()::bootstrap);
            var api =
                    new WorkbenchApi(
                            identity,
                            pages,
                            new ResourceRoutes(accounts, resources),
                            channels.routes,
                            routes,
                            models,
                            new ExternalAgentApi(resources, published, accounts));
            if (recoverModels) models.models.recover();
            return new WorkbenchModules(api, testing, models, directory, access, files, maintenance, dispatch);
        } catch (Exception error) {
            dispatch.close();
            StudioExecutors.stop(maintenance);
            testing.close();
            models.close();
            directory.close();
            throw error;
        }
    }

    private record Channels(ConsumerRoutes routes, ExperienceApplicationsApi applications) {}

    private static Channels channels(
            Accounts accounts,
            Resources resources,
            Set<String> origins,
            ConfigurationStore store,
            ExecutionLinks execution,
            PublicationApi publication,
            MobileExperienceApi mobile,
            PlatformConfiguration config)
            throws Exception {
        var mobileOrigins = config.mobileOrigins();
        var channel = new MobileChannelApi(resources, mobile, origins, mobileOrigins);
        boolean ready = execution != null && !mobileOrigins.isEmpty();
        var experiences =
                new ExperienceApplications(
                        resources,
                        store,
                        config.value("STUDIO_MOBILE_PUBLIC_BASE_URL"),
                        () -> ready,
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
                                store,
                                execution == null
                                        ? null
                                        : new GrantedExperienceExecution(store, execution)),
                        channel);
        return new Channels(routes, new ExperienceApplicationsApi(experiences));
    }

    private static AccountAssets avatars(Accounts accounts, JsonNode asset) {
        if (asset == null) return null;
        return new AccountAssets(
                accounts,
                AccountAssets.minio(
                        asset.path("endpoint").asText(),
                        asset.path("accessKey").asText(),
                        asset.path("secretKey").asText(),
                        asset.path("bucket").asText()));
    }

    private static SkillPackagesApi.Blobs packages(JsonNode asset) {
        if (asset == null) return null;
        return SkillPackagesApi.minio(
                asset.path("endpoint").asText(),
                asset.path("accessKey").asText(),
                asset.path("secretKey").asText(),
                asset.path("bucket").asText());
    }

    private static SkillWorkspaceApi skills(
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

    private static ModelAssets media(
            Resources resources, JsonNode asset, PlatformConfiguration config) throws Exception {
        int imageLimit =
                (int)
                        config.assetLimit(
                                "STUDIO_ASSET_MAX_BYTES",
                                "ASSET_MAX_BYTES",
                                256L * 1024 * 1024,
                                1024L * 1024 * 1024);
        long accountLimit =
                config.assetLimit(
                        "STUDIO_ASSET_ACCOUNT_MAX_BYTES",
                        "ASSET_ACCOUNT_MAX_BYTES",
                        10L * 1024 * 1024 * 1024,
                        9007199254740991L);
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

    @Override
    public void close() {
        dispatch.close();
        StudioExecutors.stop(maintenance);
        testing.close();
        models.close();
        directory.close();
    }
}
