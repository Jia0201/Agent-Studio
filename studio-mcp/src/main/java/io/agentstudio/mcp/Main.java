package io.agentstudio.mcp;

import io.agentstudio.mcp.config.McpConfiguration;
import io.agentstudio.mcp.http.McpService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Spring Boot 4 entry point for studio-mcp.
 * Manages McpConfiguration and McpService lifecycle via Spring beans instead of manual hooks.
 */
@SpringBootApplication(proxyBeanMethods = false)
public class Main {
    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        start(args);
    }

    public static SpringApplication application() {
        SpringApplication app = new SpringApplication(Main.class);
        app.setHeadless(true);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAddCommandLineProperties(false);
        return app;
    }

    public static ConfigurableApplicationContext start(String... args) {
        return application().run(args);
    }

    @Bean
    public McpConfiguration mcpConfiguration(ConfigurableEnvironment environment) throws Exception {
        return McpConfiguration.load(environment);
    }

    @Bean(destroyMethod = "close")
    public McpService mcpService(McpConfiguration configuration) throws Exception {
        return configuration.createService();
    }

    @Bean
    ApplicationRunner mcpListener(McpConfiguration configuration, McpService service) {
        return args -> {
            service.start();
            LOG.info(
                    "studio_mcp_ready address={} port={} springBoot={} pid={}",
                    configuration.address(),
                    service.port(),
                    SpringBootVersion.getVersion(),
                    ProcessHandle.current().pid());
        };
    }
}
