package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.contracts.model.ModelGatewayFactory;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.DeploymentSecurity;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.config.GatewaySocketSettings;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.PlatformSettings;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.DebugRunAssociations;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.execution.OfficialMemoryProjection;
import io.agentstudio.platform.execution.OfficialRunExport;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.migration.PlatformMaintenance;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.StudioIds;
import io.agentstudio.platform.persistence.shard.ModelEventShards;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.PlatformMcpBindings;
import io.agentstudio.platform.resources.PlatformMcpManagement;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;

import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.net.URI;
import java.util.*;

/** Spring owns application lifetimes. The model gateway has a separate loopback listener. */
@SpringBootApplication(proxyBeanMethods = false)
@EnableAspectJAutoProxy(proxyTargetClass = true)
@EnableTransactionManagement
public class PlatformApplication {
    private static final Logger LOG = LoggerFactory.getLogger(PlatformApplication.class);

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            if (!Set.of("schema-ddl", "shard-ddl", "model-snapshots", "skill-archives",
                    "credential-masks", "snapshot-headers")
                    .contains(args[0]))
                throw new IllegalArgumentException("Unknown platform command");
            PlatformMaintenance.main(args);
            return;
        }
        start(args);
    }

    static SpringApplication application() {
        var application = new SpringApplication(PlatformApplication.class);
        application.setHeadless(true);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setAddCommandLineProperties(false);
        return application;
    }

    public static ConfigurableApplicationContext start(String... args) {
        return application().run(args);
    }

    @Bean
    BusinessTiming businessTiming() {
        return new BusinessTiming();
    }

    @Bean
    PlatformSettings platformSettings(PlatformConfiguration config) {
        return config.settings();
    }

    @Bean
    EvaluationConfiguration evaluationConfiguration(PlatformConfiguration config) {
        return config.evaluation();
    }

    @Bean
    PlatformConfiguration platformConfiguration(ConfigurableEnvironment environment) {
        // Retain the first (highest priority) value and do not expand placeholders in credentials.
        Map<String, String> values = new HashMap<>();
        for (var source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> available)) continue;
            for (var key : available.getPropertyNames()) {
                if (!(key.startsWith("STUDIO_")
                                || key.equals("SKILL_SANDBOX_URL")
                                || key.equals("SKILL_SANDBOX_AUTH_KEY")
                                || key.equals("ASSET_MAX_BYTES")
                                || key.equals("ASSET_ACCOUNT_MAX_BYTES"))
                        || values.containsKey(key)) continue;
                Object value = available.getProperty(key);
                if (value != null) values.put(key, value.toString());
            }
        }
        var config = new PlatformConfiguration(values);
        StudioIds.configure(Integer.parseInt(config.required("STUDIO_SNOWFLAKE_NODE")));
        return config;
    }

    /** Never log a default record representation containing identity or integration secrets. */
    static final class Inputs {
        final Map<String, WorkspacePrincipal> principals;
        final JsonNode account;
        final JsonNode integration;
        final JsonNode assets;
        final PlatformMcpManagement management;

        Inputs(PlatformConfiguration config) throws Exception {
            principals = principals(config.document("STUDIO_PRINCIPALS_FILE"));
            account = config.document("STUDIO_ACCOUNT_CONFIG_FILE");
            DeploymentSecurity.account(config, account);
            if (account == null && principals.isEmpty())
                throw new IllegalArgumentException(
                        "Configure account authentication or explicit isolated test identities");
            integration = config.document("STUDIO_OFFICIAL_INTEGRATION_FILE");
            assets = account == null ? null : config.document("STUDIO_ASSET_CONFIG_FILE");
            management = management(config);
        }
    }

    @Bean
    Inputs platformInputs(PlatformConfiguration config) throws Exception {
        try {
            return new Inputs(config);
        } catch (Exception error) {
            // A parser failure can carry source text, paths or URLs in its message.
            LOG.error("platform_configuration_invalid type={}", error.getClass().getSimpleName());
            throw new IllegalArgumentException("Invalid platform configuration documents");
        }
    }

    @Bean
    StudioExecutors studioExecutors(PlatformConfiguration config) {
        return StudioExecutors.from(config);
    }

    @Bean(destroyMethod = "close")
    HikariDataSource platformDataSource(PlatformConfiguration config, Inputs inputs)
            throws Exception {
        return new HikariDataSource(config.database());
    }

    @Bean
    PlatformSchema platformSchema(HikariDataSource pool) throws Exception {
        var schema = PlatformSchema.check(pool);
        try (var connection = pool.getConnection()) {
            ModelEventShards.check(connection);
        }
        return schema;
    }

    @Bean
    javax.sql.DataSource observedDataSource(HikariDataSource pool) {
        return JdbcTiming.wrap(pool);
    }

    @Bean
    PlatformTransactionManager platformTransactionManager(
            @Qualifier("observedDataSource") javax.sql.DataSource observedDataSource) {
        return new DataSourceTransactionManager(observedDataSource);
    }

    @Bean
    SqlSessionFactory platformSqlSessionFactory(
            @Qualifier("observedDataSource") javax.sql.DataSource observedDataSource,
            PlatformSettings settings) {
        Jdbc.configureTimeouts(settings.mysqlQueryTimeoutSeconds(), settings.mysqlSlowQueryMs());
        return PlatformOrm.buildSessionFactory(
                observedDataSource, settings.mysqlQueryTimeoutSeconds());
    }

    @Bean
    SqlSessionTemplate platformSqlSessionTemplate(SqlSessionFactory factory) {
        return new SqlSessionTemplate(factory);
    }

    @Bean
    Jdbc jdbc(
            HikariDataSource pool,
            PlatformSchema schema,
            PlatformTransactionManager transactionManager,
            SqlSessionTemplate sessions) {
        return new Jdbc(pool, schema, transactionManager, sessions);
    }

    @Bean
    ConfigurationStore configurationStore(Jdbc db) {
        return new ConfigurationStore(db);
    }

    @Bean
    Resources resources(Jdbc db, Inputs inputs, PlatformConfiguration config) throws Exception {
        if (inputs.account == null) return null;
        return new Resources(
                db,
                DeploymentSecurity.resourceKey(config, inputs.account),
                strings(inputs.account.path("testEndpoints")),
                DeploymentSecurity.modelOrigins(config),
                config.origins().sessionMode());
    }

    @Bean(destroyMethod = "close")
    AutoCloseable modelGateway(PlatformConfiguration config, Optional<Resources> resources) throws Exception {
        if (resources.isEmpty()) return null;
        var secret = GatewayEndpoint.serviceToken();
        if (secret == null && !config.production()) return null;
        int port = Integer.parseInt(config.configured(GatewayEndpoint.PORT_ENV));
        if (port != GatewayEndpoint.port())
            throw new IllegalArgumentException("Set STUDIO_MODEL_GATEWAY_PORT consistently for all services");
        var listener = new ModelGatewayFactory.Listener(port,
                Integer.parseInt(config.configured("STUDIO_MODEL_GATEWAY_THREADS")),
                Integer.parseInt(config.configured("STUDIO_MODEL_GATEWAY_QUEUE")),
                Integer.parseInt(config.configured("STUDIO_MODEL_GATEWAY_KEEPALIVE_SECONDS")),
                Integer.parseInt(config.configured("STUDIO_MODEL_GATEWAY_MAX_REQUEST_BYTES")));
        var model = resources.get();
        model.gatewayTraffic.settings(null);
        var approved = new HashSet<>(model.testEndpoints);
        String endpoints = config.value("STUDIO_MODEL_ALLOWED_ENDPOINTS");
        if (endpoints != null) {
            for (var endpoint : endpoints.split(",")) approved.add(endpoint.strip());
        }
        var server = ModelGatewayFactory.installed().listen(listener, secret,
                model.gatewayTraffic, approved, DeploymentSecurity.modelOrigins(config));
        return () -> {
            io.agentstudio.contracts.model.GatewayInterceptor.SHARED.close();
            server.close();
        };
    }

    @Bean
    DefinitionCompiler definitionCompiler(
            PlatformConfiguration config, Inputs inputs, Optional<Resources> resources)
            throws Exception {
        return compiler(config, inputs.integration, resources.orElse(null), inputs.management);
    }

    @Bean(destroyMethod = "close")
    OfficialRunExport officialRunExport(PlatformConfiguration config, StudioExecutors pools) {
        return config.enabled("STUDIO_OBS_RUN_EXPORT_ENABLED")
                ? new OfficialRunExport(config, pools)
                : null;
    }

    @Bean(destroyMethod = "close")
    DebugRunAssociations debugRunAssociations(Jdbc db, StudioExecutors pools) {
        return new DebugRunAssociations(db, pools);
    }

    @Bean
    ExecutionLinks executionLinks(
            DebugRunAssociations debugRuns,
            PlatformConfiguration config,
            Inputs inputs,
            Jdbc db,
            ConfigurationStore store,
            Optional<DefinitionCompiler> compiler,
            Optional<OfficialRunExport> observations)
            throws Exception {
        var links = execution(config, inputs, db, store, compiler.orElse(null));
        if (links != null) {
            links.debugRuns(debugRuns);
            observations.ifPresent(links::observations);
        }
        return links;
    }

    @Bean(destroyMethod = "close")
    PlatformServer platformServer(
            PlatformConfiguration config,
            Inputs inputs,
            ConfigurationStore store,
            Optional<Resources> resources,
            Optional<ExecutionLinks> execution,
            Optional<WorkbenchApi> workbenchApi,
            Optional<SessionFiles> sessionFiles,
            Optional<InternalSkillAccess> skillAccess,
            Optional<KnowledgeService> knowledge,
            StudioExecutors pools)
            throws Exception {
        // Validate internal access configuration before binding a socket.
        var access =
                resources.isPresent() && config.value("STUDIO_PLATFORM_RESOURCE_TOKEN") != null
                        ? new InternalModelAccess(
                                resources.get(),
                                config.required("STUDIO_PLATFORM_RESOURCE_TOKEN"),
                                config.origins())
                        : null;
        var server =
                new PlatformServer(
                        config.bindAddress(),
                        config.port(),
                        store,
                        inputs.principals,
                        execution.orElse(null),
                        workbenchApi.orElse(null),
                        pools,
                        config.slowRequestMillis(),
                        DeploymentSecurity.ingress(config));
        if (access != null) server.modelCredentials(access.knowledge(execution.orElse(null))
                .sessionFiles(sessionFiles.orElse(null)));
        skillAccess.ifPresent(server::skillExecution);
        knowledge.map(KnowledgeService::client).ifPresent(server::knowledgeCallbacks);
        return server;
    }

    @Bean
    ApplicationRunner httpListener(PlatformServer server, PlatformSchema schema) {
        return args -> {
            server.start();
            LOG.info(
                    "platform_ready port={} schema={} springBoot={} pid={} headless={}",
                    server.port(),
                    schema,
                    org.springframework.boot.SpringBootVersion.getVersion(),
                    ProcessHandle.current().pid(),
                    java.awt.GraphicsEnvironment.isHeadless());
        };
    }

    static Set<String> strings(JsonNode values) {
        var result = new HashSet<String>();
        values.forEach(v -> result.add(v.asText()));
        return Set.copyOf(result);
    }

    private static Map<String, WorkspacePrincipal> principals(JsonNode configured) {
        if (configured == null) return Map.of();
        if (!configured.isArray())
            throw new IllegalArgumentException("Expected an array of test identities");
        var principals = new HashMap<String, WorkspacePrincipal>();
        for (var entry : configured) {
            String token = entry.path("token").asText();
            if (token.length() < 32) throw new IllegalArgumentException("Invalid bootstrap token");
            if (principals.put(
                            token,
                            new WorkspacePrincipal(
                                    entry.path("tenantId").asText(),
                                    entry.path("workspaceId").asText(),
                                    entry.path("userId").asText()))
                    != null) throw new IllegalArgumentException("Duplicate bootstrap token");
        }
        return principals;
    }

    private static PlatformMcpManagement management(PlatformConfiguration config) {
        String url = config.value("STUDIO_MCP_MANAGEMENT_URL");
        String token = config.value("STUDIO_MCP_PLATFORM_TOKEN");
        if (url == null && token == null) return null;
        return new PlatformMcpManagement(
                URI.create(config.required("STUDIO_MCP_MANAGEMENT_URL")),
                config.required("STUDIO_MCP_PLATFORM_TOKEN"),
                config.mcpManagementTimeout(),
                config.origins());
    }

    private static DefinitionCompiler compiler(
            PlatformConfiguration config,
            JsonNode integration,
            Resources resources,
            PlatformMcpManagement management)
            throws Exception {
        if (integration == null) return null;
        if (resources == null)
            throw new IllegalStateException("Platform resources required");
        config.required("STUDIO_PLATFORM_RESOURCE_TOKEN");
        var compiler =
                new DefinitionCompiler(integration.path("resources"), resources)
                        .fixedTeams(config.enabled("STUDIO_FIXED_TEAM_ENABLED"))
                        .executionStrategies(config.enabled("STUDIO_EXECUTION_STRATEGIES_ENABLED"))
                        .confirmTeamDelegation(config.enabled("STUDIO_CONFIRM_TEAM_DELEGATION"))
                        .fixedMemory(config.enabled("STUDIO_FIXED_MEMORY_ENABLED"));
        if (management != null)
            compiler.mcpResolver(new PlatformMcpBindings(management, resources)::resolve);
        return compiler;
    }

    private static ExecutionLinks execution(
            PlatformConfiguration config,
            Inputs inputs,
            Jdbc db,
            ConfigurationStore store,
            DefinitionCompiler compiler)
            throws Exception {
        JsonNode integration = inputs.integration;
        if (integration == null) return null;
        var official =
                new OfficialServiceClient(
                                URI.create(integration.path("baseUrl").asText()),
                                integration.path("token").asText(),
                                integration.path("scopes"),
                                config.officialClientMaxScopes(),
                                config.origins())
                        .dynamicScopes(config.officialDynamicTenant())
                        .eventSettings(GatewaySocketSettings.from(config))
                        .runtime(
                                URI.create(integration.path("runtimeBaseUrl").asText()),
                                integration.path("internalToken").asText());
        var links = new ExecutionLinks(db, store, compiler, official);
        // WorkbenchConfiguration queues complete revisions after commit. Session open remains authoritative.
        if (config.enabled("STUDIO_FIXED_MEMORY_ENABLED") && !config.origins().scopedSessions())
            links.memoryProjection(new OfficialMemoryProjection(db, official));
        return links;
    }
}
