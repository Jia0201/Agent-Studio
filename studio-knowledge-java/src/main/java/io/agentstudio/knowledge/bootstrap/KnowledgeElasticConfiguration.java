package io.agentstudio.knowledge.bootstrap;

import io.agentstudio.knowledge.elastic.ElasticClientFactory;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;

import org.elasticsearch.client.RestClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

/** The knowledge application scans this configuration. A disabled ES backend needs no client. */
@Configuration(proxyBeanMethods = false)
class KnowledgeElasticConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "STUDIO_KNOWLEDGE_ES_URL")
    RestClient knowledgeRestClient(KnowledgeProperties properties) {
        return ElasticClientFactory.create(properties.configuration());
    }

    @Bean(destroyMethod = "close")
    KnowledgeElastic knowledgeElastic(KnowledgeProperties properties, Optional<RestClient> client) {
        return ElasticClientFactory.index(properties.configuration(), client);
    }
}
