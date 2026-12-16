package io.agentstudio.platform.http;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.channels.*;
import io.agentstudio.platform.identity.*;
import io.agentstudio.platform.models.ArtifactApi;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.resources.*;
import io.agentstudio.platform.resources.Resources;

import java.util.ArrayList;
import java.util.Set;

/** Select only the handlers a test exercises, using the production dispatch and authorization. */
public final class WorkbenchFixture implements AutoCloseable {
    private final Accounts accounts;
    private final Resources resources;
    private final Set<String> origins;
    private final boolean secure;
    public AccountAssets assets;
    public AgentApplicationsApi agentApplications;
    public io.agentstudio.platform.applications.AgentBuilderApi builder;
    private DesignDocumentsApi documents;
    private StudioDirectoryApi directory;
    private MobileExperienceApi mobile;
    private ResourceEntry entry;
    public ExperienceEntryApi experienceEntry;
    public ExperienceConsumerApi experienceConsumer;
    public ExperienceChannelApi experienceChannel;
    public ExperienceApplicationsApi experienceApplications;
    public MobileChannelApi mobileChannel;
    public PublishedChannelsApi publishedChannels;
    public ExternalAgentApi externalAgents;
    public McpWorkspaceApi mcpWorkspaces;
    public McpWorkspaceCredentialApi mcpCredentials;
    public RuntimeResourcesApi runtimeResources;
    public SkillWorkspaceApi skillWorkspaces;
    public ModelApi modelApi;
    public volatile ArtifactApi artifacts;

    public WorkbenchFixture(
            Accounts accounts, Resources resources, Set<String> origins, boolean secure) {
        this.accounts = accounts;
        this.resources = resources;
        this.origins = origins;
        this.secure = secure;
    }

    public WorkbenchApi build() {
        return build(modelApi);
    }

    /** Include the navigation queries the real workbench sends alongside the editor.
     * Only the MySQL fixture supplies the SQL functions used by the resource directory. */
    public void creationDirectories(ConfigurationStore store) {
        documents = new DesignDocumentsApi(resources, store);
        directory = new StudioDirectoryApi(resources, store, null);
        mobile = new MobileExperienceApi(resources, null);
        skillWorkspaces = new SkillWorkspaceApi(resources, null,
                new SkillWorkspaceChecks(null, Set.of(), false));
        mcpWorkspaces = new McpWorkspaceApi(new McpWorkspace(resources, null));
        entry = new ResourceEntry(accounts, skillWorkspaces, mcpWorkspaces, mobile.homes::directoryRecord);
    }

    @Override public void close() {
        if (directory != null) directory.close();
    }

    public WorkbenchApi build(ModelApi models) {
        var routes = new ArrayList<WorkbenchApi.AuthenticatedRoute>();
        if (builder != null) routes.add(builder::handle);
        if (experienceConsumer != null) routes.add(experienceConsumer::handleManagement);
        if (experienceChannel != null) routes.add(experienceChannel::management);
        if (experienceApplications != null) routes.add(experienceApplications::handle);
        if (artifacts != null) routes.add((x, a) -> artifacts.handle(x, a));
        if (mcpCredentials != null) routes.add(mcpCredentials::handle);
        if (mcpWorkspaces != null) routes.add(mcpWorkspaces::handle);
        if (runtimeResources != null) routes.add(runtimeResources::handle);
        if (skillWorkspaces != null) routes.add(skillWorkspaces::handle);
        if (publishedChannels != null) routes.add(publishedChannels::handle);
        if (mobileChannel != null) routes.add(mobileChannel::bootstrap);
        return new WorkbenchApi(
                new AccountApi(accounts, origins, secure, assets, false, Runnable::run),
                new DirectoryRoutes(
                        resources,
                        agentApplications,
                        null,
                        documents,
                        directory,
                        mobile,
                        skillWorkspaces,
                        mcpWorkspaces,
                        entry),
                new ResourceRoutes(accounts, resources),
                new ConsumerRoutes(
                        experienceEntry, experienceConsumer, experienceChannel, mobileChannel),
                routes,
                models,
                externalAgents);
    }
}
