package io.agentstudio.eval.bootstrap;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.http.EvalServer;
import io.agentstudio.eval.persistence.EvalSchemaInitializer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * Standalone Spring Boot 4 + MyBatis-Plus 3.5 entry point for studio-eval-java.
 * Mirrors studio-platform-java's PlatformApplication (WebApplicationType.NONE + embedded HttpServer).
 */
@SpringBootApplication(proxyBeanMethods = false)
@Import(EvalModuleConfiguration.class)
public class EvalApplication {
    private static final Logger LOG = LoggerFactory.getLogger(EvalApplication.class);

    public static void main(String[] args) {
        if (args.length == 1 && "--init-schema".equals(args[0])) {
            try {
                EvalSchemaInitializer.initializeEmpty(new EvalProperties(System.getenv()));
                System.out.println("Evaluation schema initialized and verified");
            } catch (Exception failure) {
                // The driver can include a JDBC URL or account information in the cause.
                System.err.println("Evaluation initialization stopped. Check explicit environment,"
                        + " dedicated empty schema, MySQL 8, TLS and initialization privileges.");
                System.exit(1);
            }
            return;
        }
        if (args.length != 0) {
            throw new IllegalArgumentException("Usage: studio-eval-java [--init-schema]");
        }
        start(args);
    }

    public static SpringApplication application() {
        SpringApplication app = new SpringApplication(EvalApplication.class);
        app.setHeadless(true);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAddCommandLineProperties(false);
        return app;
    }

    public static ConfigurableApplicationContext start(String... args) {
        return application().run(args);
    }

    @Bean
    ApplicationRunner evalHttpListener(EvalServer server, EvalProperties props) {
        return args -> {
            server.start();
            // Safe startup summary: EvalProperties.toString() NEVER emits secrets or credentials
            LOG.info(
                    "studio_eval_ready port={} config={} springBoot={} pid={}",
                    server.port(),
                    props,
                    SpringBootVersion.getVersion(),
                    ProcessHandle.current().pid());
        };
    }
}
