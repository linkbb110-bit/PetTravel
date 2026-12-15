package com.nfu.pettravel.ai.knowledge.managed;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "pettravel.ai.knowledge.managed", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ManagedKnowledgeProperties.class)
class ManagedKnowledgeConfiguration {
    @Bean
    LocalKnowledgeFiles localKnowledgeFiles(ManagedKnowledgeProperties properties) {
        return new LocalKnowledgeFiles(properties.directory());
    }

    @Bean
    KnowledgeFileParser knowledgeFileParser() {
        return new KnowledgeFileParser();
    }

    @Bean
    KnowledgeCatalog knowledgeCatalog(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                      LocalKnowledgeFiles files, KnowledgeFileParser parser) {
        return new KnowledgeCatalog(jdbc, transactions, files, parser);
    }

    @Bean
    QdrantKnowledgeStore knowledgeVectorStore(ManagedKnowledgeProperties properties) {
        String secret = System.getenv("PETTRAVEL_KB_QDRANT_API_KEY");
        return new QdrantKnowledgeStore(properties.qdrantUrl(), secret == null ? "" : secret);
    }
}
