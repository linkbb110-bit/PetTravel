package com.nfu.pettravel.ai.knowledge;

import com.nfu.pettravel.ai.AiModelConfiguration;
import com.nfu.pettravel.ai.AiModelProperties;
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
class KnowledgeConfiguration {
    @Bean
    KnowledgeService knowledgeService(KnowledgeCorpus corpus, KnowledgeProperties properties, AiModelProperties ai,
                                      ObjectProvider<ChatModel> chats, ObjectProvider<EmbeddingModel> embeddings) {
        if (!properties.enabled() || !ai.enabled() || !"openai-compatible".equals(ai.provider())) {
            return new KnowledgeService(null, null, ai.requestTimeout());
        }
        var chat = chats.getIfAvailable();
        var embedding = embeddings.getIfAvailable();
        String chatKey = System.getenv("PETTRAVEL_AI_API_KEY");
        if (chat == null && StringUtils.hasText(chatKey) && StringUtils.hasText(ai.model())) {
            chat = AiModelConfiguration.createModel(ai, chatKey);
        }
        if (embedding == null && chat != null && StringUtils.hasText(properties.embeddingModel())) {
            String key = System.getenv("PETTRAVEL_AI_EMBEDDING_API_KEY");
            if (!StringUtils.hasText(key)) key = chatKey;
            if (StringUtils.hasText(key)) {
                embedding = createEmbedding(ai, properties, key);
            }
        }
        KnowledgeRetriever retriever = embedding == null ? null : new InMemoryKnowledgeRetriever(corpus, embedding, properties);
        return new KnowledgeService(retriever, chat, ai.requestTimeout());
    }

    static EmbeddingModel createEmbedding(AiModelProperties ai, KnowledgeProperties properties, String key) {
        OpenAiApi api = OpenAiApi.builder().baseUrl(ai.baseUrl()).apiKey(key)
                .embeddingsPath(properties.embeddingsPath())
                .restClientBuilder(AiModelConfiguration.providerRestClient(ai, ai::httpTimeout)).build();
        return new OpenAiEmbeddingModel(api, MetadataMode.NONE,
                OpenAiEmbeddingOptions.builder().model(properties.embeddingModel()).build(),
                RetryTemplate.builder().maxAttempts(1).noBackoff().build());
    }
}
