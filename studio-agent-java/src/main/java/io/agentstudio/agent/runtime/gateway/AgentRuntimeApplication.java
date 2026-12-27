package io.agentstudio.agent.runtime.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.util.HashMap;
import java.util.Map;

/**
 * Spring Boot entry configuration for the standalone studio-agent-java multi-runtime gateway.
 * The primary JAR stays thin for AgentScope dataplane SPI loading; standalone execution boots here.
 */
@SpringBootApplication(proxyBeanMethods = false)
@EnableTransactionManagement
public class AgentRuntimeApplication {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRuntimeApplication.class);

    static SpringApplication application() {
        var app = new SpringApplication(AgentRuntimeApplication.class);
        app.setHeadless(true);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAddCommandLineProperties(false);
        return app;
    }

    public static ConfigurableApplicationContext start(String... args) {
        return application().run(args);
    }

    @Bean
    GatewayConfiguration gatewayConfiguration(ConfigurableEnvironment environment) {
        Map<String, String> values = new HashMap<>();
        for (var source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> entries)) continue;
            for (String name : entries.getPropertyNames()) {
                if (!name.startsWith("STUDIO_") || values.containsKey(name)) continue;
                Object value = entries.getProperty(name);
                if (value != null) values.put(name, value.toString());
            }
        }
        return GatewayConfiguration.load(values);
    }

    @Bean
    RuntimeConfig runtimeConfig(ApplicationArguments args, GatewayConfiguration settings) {
        return RuntimeConfig.from(args.getSourceArgs(), settings);
    }

    @Bean(destroyMethod = "close")
    MultiRuntimeHttpServer multiRuntimeHttpServer(RuntimeConfig config, GatewayConfiguration settings)
            throws Exception {
        return AgentRuntimeMain.createServer(config, settings, ProcessBuilder::start);
    }

    @Bean
    org.springframework.beans.factory.DisposableBean modelGatewayConnection() {
        return io.agentstudio.contracts.model.GatewayInterceptor.SHARED::close;
    }

    @Bean
    ApplicationRunner runtimeGatewayListener(MultiRuntimeHttpServer server, RuntimeConfig config) {
        return args -> {
            server.start();
            LOG.info(
                    "studio_agent_runtime_ready host={} port={} defaultRuntime={} enabledRuntimes={} springBoot={} pid={}",
                    config.host(),
                    server.port(),
                    config.defaultRuntime().id(),
                    config.enabledRuntimes().stream().map(r -> r.id()).toList(),
                    SpringBootVersion.getVersion(),
                    ProcessHandle.current().pid());
        };
    }
}
