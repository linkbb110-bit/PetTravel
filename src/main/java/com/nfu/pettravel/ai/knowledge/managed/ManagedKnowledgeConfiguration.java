package com.nfu.pettravel.ai.knowledge.managed;

import com.nfu.pettravel.ai.AiModelProperties;
import com.nfu.pettravel.ai.knowledge.KnowledgeConfiguration;
import com.nfu.pettravel.ai.knowledge.KnowledgeCorpus;
import com.nfu.pettravel.ai.knowledge.KnowledgeProperties;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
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

    @Bean
    ManagedEmbedding managedEmbeddings(ManagedKnowledgeProperties settings, KnowledgeProperties knowledge,
                                       AiModelProperties ai) {
        if (settings.deterministic()) return ManagedEmbedding.deterministic(settings.deterministicDimensions());
        if (settings.embeddingRevision().isBlank() || knowledge.embeddingModel().isBlank()) {
            throw new IllegalArgumentException("A pinned Embedding revision and model are required");
        }
        String base = KnowledgeConfiguration.embeddingBaseUrl(ai, knowledge);
        String key = KnowledgeConfiguration.embeddingKey(base, ai.baseUrl(),
                System.getenv("PETTRAVEL_AI_EMBEDDING_API_KEY"), System.getenv("PETTRAVEL_AI_API_KEY"));
        EmbeddingModel model = ai.enabled() && "openai-compatible".equals(ai.provider()) && key != null && !key.isBlank()
                ? KnowledgeConfiguration.createEmbedding(ai, knowledge, key) : null;
        String identity = ai.provider() + ":" + base + knowledge.embeddingsPath()
                + ":" + knowledge.embeddingModel() + ":" + settings.embeddingRevision();
        if (identity.length() > 300) throw new IllegalArgumentException("Embedding identity is too long");
        return ManagedEmbedding.configured(identity, knowledge.dimensions(), model);
    }

    @Bean(destroyMethod = "close")
    KnowledgeIndexWorker knowledgeIndexWorker(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            KnowledgeCatalog catalog, LocalKnowledgeFiles files, KnowledgeFileParser parser, KnowledgeCorpus corpus,
            ManagedEmbedding embedding, QdrantKnowledgeStore vectors,
            @Value("${pettravel.ai.knowledge.managed.work-initial-delay:1500}") long workInitial,
            @Value("${pettravel.ai.knowledge.managed.maintenance-initial-delay:60000}") long maintenanceInitial) {
        var worker = new KnowledgeIndexWorker(jdbc, transactions, catalog, files, parser, corpus::splitBody, embedding, vectors);
        worker.launch(workInitial, maintenanceInitial);
        return worker;
    }

    @Bean
    ManagedRetrieval managedRetrieval(JdbcTemplate jdbc, QdrantKnowledgeStore vectors, ManagedEmbedding embedding,
                                      ManagedKnowledgeProperties properties, ObjectProvider<ManagedReranker> reranker) {
        return new ManagedRetrieval(jdbc, vectors, embedding, properties, reranker.getIfAvailable());
    }
}
