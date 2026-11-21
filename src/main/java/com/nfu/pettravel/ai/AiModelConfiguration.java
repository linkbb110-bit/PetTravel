package com.nfu.pettravel.ai;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import java.net.http.HttpClient;

@Configuration
@EnableConfigurationProperties(AiModelProperties.class)
public class AiModelConfiguration {
    @Bean
    SpringAiRouteRankingModel routeRankingModel(AiModelProperties properties, ObjectProvider<ChatModel> models) {
        if (!properties.enabled() || !"openai-compatible".equals(properties.provider())) {
            return new SpringAiRouteRankingModel(null);
        }
        ChatModel suppliedModel = models.getIfAvailable();
        if (suppliedModel != null) {
            return new SpringAiRouteRankingModel(suppliedModel, properties.httpTimeout(), properties.model());
        }
        // Credentials are read only from this environment variable, never from requests or YAML values.
        String key = System.getenv("PETTRAVEL_AI_API_KEY");
        if (!StringUtils.hasText(key) || !StringUtils.hasText(properties.model())) {
            return new SpringAiRouteRankingModel(null);
        }
        return new SpringAiRouteRankingModel(createModel(properties, key), properties.httpTimeout(), properties.model());
    }

    static ChatModel createModel(AiModelProperties properties, String key) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        // Spring 6.2 cancels the exchange AND closes an unfinished body at this absolute deadline.
        requests.setReadTimeout(properties.httpTimeout());
        OpenAiApi api = OpenAiApi.builder().baseUrl(properties.baseUrl()).apiKey(key)
                .completionsPath(properties.completionsPath())
                .restClientBuilder(RestClient.builder().requestFactory(requests)
                        .defaultStatusHandler(HttpStatusCode::is3xxRedirection, (request, response) -> {
                            throw new RestClientException("AI provider redirects are not allowed");
                        })).build();
        return OpenAiChatModel.builder().openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(properties.model()).temperature(0.0)
                        .maxTokens(256).internalToolExecutionEnabled(false).build())
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).noBackoff().build()).build();
    }
}
