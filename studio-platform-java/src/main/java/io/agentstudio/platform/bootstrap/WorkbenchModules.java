package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentTestingApi;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.applications.PublicationApi;
import io.agentstudio.platform.channels.MobileExperienceApi;
import io.agentstudio.platform.channels.PublishedExecution;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.WorkbenchDispatch;
import io.agentstudio.platform.http.DirectoryRoutes;
import io.agentstudio.platform.http.StudioDirectoryApi;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.identity.AccountApi;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.McpDirectoryCache;
import io.agentstudio.platform.resources.McpWorkspace;
import io.agentstudio.platform.resources.McpWorkspaceApi;
import io.agentstudio.platform.resources.PlatformMcpManagement;
import io.agentstudio.platform.resources.PlatformMcpWorkspaceGateway;
import io.agentstudio.platform.resources.ResourceEntry;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;
import io.agentstudio.platform.resources.SkillScripts;

import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;

/** Non-Boot assembly helper for isolated tests; production lifecycle is owned by Spring Boot. */
record WorkbenchModules(
        WorkbenchApi api,
        AgentTestingApi testing,
        ModelApi models,
        StudioDirectoryApi directory,
        McpDirectoryCache mcpCache,
        InternalSkillAccess skillAccess,
        SessionFiles sessionFiles,
        ThreadPoolExecutor maintenance,
        io.agentstudio.platform.knowledge.KnowledgeService knowledge,
        WorkbenchDispatch dispatch)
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
        var packages = WorkbenchConfiguration.packages(asset);
        var archive = new SkillPackagesApi(resources, packages, scripts);
        var access =
                WorkbenchConfiguration.buildSkillAccess(
                        config, archive, packages, scripts, compiler, execution);
        var files =
                WorkbenchConfiguration.buildSessionFiles(
                        config, resources, packages, execution, access);
        if (compiler != null) compiler.skillScripts(scripts);
        var knowledge =
                WorkbenchConfiguration.buildKnowledge(
                        config,
                        store, resources, asset, archive, scripts, access, compiler);
        var avatars = WorkbenchConfiguration.avatars(accounts, asset);
        var publication = PublicationApi.connected(store, resources, execution);
        var published =
                new PublishedExecution(store, resources, execution, publication.publications);
        var mobile = new MobileExperienceApi(resources, published);
        var channels =
                WorkbenchConfiguration.channels(
                        accounts, resources, origins, store, execution, publication, mobile, avatars, config);
        var skills =
                WorkbenchConfiguration.skills(
                        resources, compiler, packages, config, scripts, access);
        var documents = new DesignDocumentsApi(resources, store);
        var media = WorkbenchConfiguration.media(resources, asset, config);
        var models = new ModelApi(resources, accounts, pools);
        var testing = new AgentTestingApi(resources, store, execution, pools, config);
        var directory = new StudioDirectoryApi(resources, store, execution, pools, config);
        var applications =
                new AgentApplicationsApi(store, resources, execution, directory.historyReaders());
        var dispatch = new WorkbenchDispatch(resources.db, pools);
        if (execution != null) execution.workbenchDispatch(dispatch);
        var maintenance = pools.workers(StudioExecutors.Lane.CHALLENGE_CLEANUP);
        McpDirectoryCache mcpCache = null;
        try {
            mcpCache = McpDirectoryCache.open(config);
            var mcp =
                    new McpWorkspaceApi(
                            new McpWorkspace(
                                    resources,
                                    management == null
                                            ? (PlatformMcpWorkspaceGateway) null
                                            : new PlatformMcpWorkspaceGateway(resources, management),
                                    mcpCache));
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
            var api =
                    WorkbenchConfiguration.buildWorkbenchApi(
                            config,
                            accounts,
                            resources,
                            execution,
                            management,
                            knowledge,
                            published,
                            channels,
                            archive,
                            skills,
                            WorkbenchConfiguration.skillBuilder(config, skills, execution),
                            files,
                            media,
                            models,
                            testing,
                            applications,
                            mcp,
                            identity,
                            pages,
                            scripts);
            if (recoverModels) models.models.recover();
            return new WorkbenchModules(
                    api, testing, models, directory, mcpCache, access, files, maintenance, knowledge, dispatch);
        } catch (Exception error) {
            knowledge.close();
            dispatch.close();
            pools.close(maintenance);
            testing.close();
            models.close();
            directory.close();
            if (mcpCache != null) mcpCache.close();
            throw error;
        }
    }

    @Override
    public void close() {
        knowledge.close();
        dispatch.close();
        StudioExecutors.stop(maintenance);
        testing.close();
        models.close();
        directory.close();
        if (mcpCache != null) mcpCache.close();
    }
}
