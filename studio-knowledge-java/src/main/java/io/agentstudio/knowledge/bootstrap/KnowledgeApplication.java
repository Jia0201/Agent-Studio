package io.agentstudio.knowledge.bootstrap;

import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.knowledge.http.KnowledgeHttpHandler;
import io.agentstudio.knowledge.http.KnowledgeServer;
import io.agentstudio.knowledge.service.KnowledgeOperations;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;

import java.io.IOException;

@SpringBootApplication(proxyBeanMethods = false)
public class KnowledgeApplication {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeApplication.class);

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("Usage: studio-knowledge-java");
        start();
    }

    public static SpringApplication application() {
        SpringApplication application = new SpringApplication(KnowledgeApplication.class);
        application.setHeadless(true);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setAddCommandLineProperties(false);
        return application;
    }

    public static ConfigurableApplicationContext start(String... args) {
        return application().run(args);
    }

    @Bean
    KnowledgeProperties knowledgeProperties(ConfigurableEnvironment environment) {
        return new KnowledgeProperties(environment);
    }

    @Bean(destroyMethod = "close")
    KnowledgeOperations knowledgeOperations(KnowledgeProperties properties, KnowledgeElastic elastic) {
        return new KnowledgeOperations(properties.configuration(), elastic);
    }

    @Bean
    KnowledgeHttpHandler knowledgeHttpHandler(KnowledgeProperties properties, KnowledgeOperations operations) {
        return new KnowledgeHttpHandler(properties.token(), operations::handle);
    }

    @Bean(destroyMethod = "close")
    KnowledgeServer knowledgeServer(KnowledgeProperties properties, KnowledgeHttpHandler handler)
            throws IOException {
        return new KnowledgeServer(properties.bind(), properties.port(), handler);
    }

    @Bean
    ApplicationRunner knowledgeListener(KnowledgeServer server) {
        return args -> {
            server.start();
            LOG.info("studio_knowledge_ready port={}", server.port());
        };
    }
}
