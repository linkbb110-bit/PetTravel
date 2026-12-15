package com.nfu.pettravel.ai.knowledge;

import com.nfu.pettravel.ai.AiModelConfiguration;
import com.nfu.pettravel.ai.AiMetrics;
import com.nfu.pettravel.ai.AiModelProperties;
import com.nfu.pettravel.ai.knowledge.managed.ManagedRetrieval;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KnowledgeProperties.class)
public class KnowledgeConfiguration {
    @Bean
    KnowledgeService knowledgeService(KnowledgeCorpus corpus, KnowledgeProperties properties, AiModelProperties ai,
                                      ObjectProvider<ChatModel> chats, ObjectProvider<EmbeddingModel> embeddings,
                                      ObjectProvider<ManagedRetrieval> managed, AiMetrics metrics) {
        var managedRetriever = managed.getIfAvailable();
        if (!properties.enabled() || !ai.enabled() || !"openai-compatible".equals(ai.provider())) {
            return new KnowledgeService(managedRetriever, null, ai.requestTimeout(), metrics);
        }
        var chat = chats.getIfAvailable();
        var embedding = embeddings.getIfAvailable();
        String identity = null;
        String chatKey = System.getenv("PETTRAVEL_AI_API_KEY");
        if (chat == null && StringUtils.hasText(chatKey) && StringUtils.hasText(ai.model())) {
            chat = AiModelConfiguration.createModel(ai, chatKey);
        }
        if (managedRetriever != null) {
            return new KnowledgeService(managedRetriever, chat, ai.requestTimeout(), metrics);
        }
        if (embedding == null && chat != null && StringUtils.hasText(properties.embeddingModel())) {
            String key = embeddingKey(embeddingBaseUrl(ai, properties), ai.baseUrl(),
                    System.getenv("PETTRAVEL_AI_EMBEDDING_API_KEY"), chatKey);
            if (StringUtils.hasText(key)) {
                embedding = createEmbedding(ai, properties, key);
                identity = KnowledgeCorpus.JSON.createArrayNode().add(ai.provider())
                        .add(embeddingBaseUrl(ai, properties)).add(properties.embeddingsPath())
                        .add(properties.embeddingModel()).toString();
            }
        }
        KnowledgeRetriever retriever = embedding == null || chat == null ? null
                : new InMemoryKnowledgeRetriever(corpus, embedding, properties, identity, metrics);
        return new KnowledgeService(retriever, chat, ai.requestTimeout(), metrics);
    }

    public static EmbeddingModel createEmbedding(AiModelProperties ai, KnowledgeProperties properties, String key) {
        OpenAiApi api = OpenAiApi.builder().baseUrl(embeddingBaseUrl(ai, properties)).apiKey(key)
                .embeddingsPath(properties.embeddingsPath())
                .restClientBuilder(AiModelConfiguration.providerRestClient(ai, ai::httpTimeout)).build();
        return new OpenAiEmbeddingModel(api, MetadataMode.NONE,
                OpenAiEmbeddingOptions.builder().model(properties.embeddingModel()).build(),
                RetryTemplate.builder().maxAttempts(1).noBackoff().build());
    }

    public static String embeddingBaseUrl(AiModelProperties ai, KnowledgeProperties properties) {
        return StringUtils.hasText(properties.embeddingBaseUrl()) ? properties.embeddingBaseUrl() : ai.baseUrl();
    }

    public static String embeddingKey(String embeddingBase, String chatBase, String dedicatedKey, String chatKey) {
        if (StringUtils.hasText(dedicatedKey)) return dedicatedKey;
        return embeddingBase.equals(chatBase) ? chatKey : null;
    }
}
