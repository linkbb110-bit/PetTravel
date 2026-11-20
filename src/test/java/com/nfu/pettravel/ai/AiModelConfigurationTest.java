package com.nfu.pettravel.ai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiModelConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(AiModelConfiguration.class);

    @Test
    void disabledFeatureIgnoresEvenASuppliedModel() {
        ChatModel model = mock(ChatModel.class);
        context.withBean(ChatModel.class, () -> model)
                .withPropertyValues("pettravel.ai.enabled=false")
                .run(ctx -> assertThat(ctx.getBean(SpringAiRouteRankingModel.class).available()).isFalse());
        verifyNoInteractions(model);
    }

    @Test
    void unsupportedProviderCannotUseASuppliedModel() {
        ChatModel model = mock(ChatModel.class);
        context.withBean(ChatModel.class, () -> model)
                .withPropertyValues("pettravel.ai.enabled=true", "pettravel.ai.provider=unsupported")
                .run(ctx -> assertThat(ctx.getBean(SpringAiRouteRankingModel.class).available()).isFalse());
        verifyNoInteractions(model);
    }

    @Test
    void enabledSupportedProviderAcceptsTheTestModelWithoutCallingIt() {
        ChatModel model = mock(ChatModel.class);
        context.withBean(ChatModel.class, () -> model)
                .withPropertyValues("pettravel.ai.enabled=true")
                .run(ctx -> assertThat(ctx.getBean(SpringAiRouteRankingModel.class).available()).isTrue());
        verify(model).getDefaultOptions();
        verifyNoMoreInteractions(model);
    }

    @Test
    void enabledFeatureWithoutAModelNameStaysUnavailable() {
        context.withPropertyValues("pettravel.ai.enabled=true", "pettravel.ai.model=")
                .run(ctx -> assertThat(ctx.getBean(SpringAiRouteRankingModel.class).available()).isFalse());
    }
}
