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
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.HttpStatusCode;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClient;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

@Configuration
@EnableConfigurationProperties(AiModelProperties.class)
public class AiModelConfiguration {
    @Bean
    SpringAiRouteRankingModel routeRankingModel(AiModelProperties properties, ObjectProvider<ChatModel> models,
                                               ObjectProvider<AiMetrics> metrics) {
        if (!properties.enabled() || !"openai-compatible".equals(properties.provider())) {
            return new SpringAiRouteRankingModel(null);
        }
        ChatModel suppliedModel = models.getIfAvailable();
        if (suppliedModel != null) {
            return new SpringAiRouteRankingModel(suppliedModel, properties.httpTimeout(), properties.model(), metrics.getIfAvailable());
        }
        // Credentials are read only from this environment variable, never from requests or YAML values.
        String key = System.getenv("PETTRAVEL_AI_API_KEY");
        if (!StringUtils.hasText(key) || !StringUtils.hasText(properties.model())) {
            return new SpringAiRouteRankingModel(null);
        }
        return new SpringAiRouteRankingModel(createModel(properties, key), properties.httpTimeout(), properties.model(), metrics.getIfAvailable());
    }

    public static ChatModel createModel(AiModelProperties properties, String key) {
        return createModel(properties, key, properties::httpTimeout);
    }

    static ChatModel createModel(AiModelProperties properties, String key, Supplier<Duration> remainingBudget) {
        OpenAiApi api = OpenAiApi.builder().baseUrl(properties.baseUrl()).apiKey(key)
                .completionsPath(properties.completionsPath())
                .webClientBuilder(WebClient.builder().clientConnector(new JdkClientHttpConnector(providerHttpClient(properties))))
                .restClientBuilder(providerRestClient(properties, remainingBudget)).build();
        return OpenAiChatModel.builder().openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(properties.model()).temperature(0.0)
                        .maxTokens(256).internalToolExecutionEnabled(false).build())
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).noBackoff().build()).build();
    }

    public static RestClient.Builder providerRestClient(AiModelProperties properties, Supplier<Duration> remainingBudget) {
        HttpClient client = providerHttpClient(properties);
        return RestClient.builder()
                .requestFactory((uri, method) -> {
                    Duration remaining = remainingBudget.get();
                    JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
                    requests.setReadTimeout(remaining.compareTo(properties.httpTimeout()) < 0
                            ? remaining : properties.httpTimeout());
                    return requests.createRequest(uri, method);
                })
                .defaultStatusHandler(HttpStatusCode::is3xxRedirection, (request, response) -> {
                    throw new RestClientException("AI provider redirects are not allowed");
                });
    }

    private static HttpClient providerHttpClient(AiModelProperties properties) {
        return HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }
}
