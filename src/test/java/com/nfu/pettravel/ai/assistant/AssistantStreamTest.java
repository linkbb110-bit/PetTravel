package com.nfu.pettravel.ai.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.ai.AiToolRecommendationService;
import com.nfu.pettravel.ai.knowledge.KnowledgeService;
import com.nfu.pettravel.service.PetInfoService;
import com.nfu.pettravel.ai.AiModelProperties;
import com.nfu.pettravel.exception.GlobalExceptionHandler;
import com.nfu.pettravel.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AssistantStreamTest {
    private static final String ID = "7aef483f-0e68-4468-b251-326141257a5d";
    private static final String REQUEST = "bcc2bcde-0581-400e-b468-26b9c3f4480b";
    private static final String BASE = "/api/ai/assistant/conversations/" + ID;
    private final AssistantHistory history = mock(AssistantHistory.class);
    private final AssistantChat chat = mock(AssistantChat.class);
    private AssistantStream service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        build(Duration.ofSeconds(5));
        UserContext.setUserId(801L);
        when(history.start(801, ID, REQUEST, "你好")).thenReturn(new AssistantHistory.Turn(
                message(AssistantHistory.Status.GENERATING, "", null), false));
        when(history.context(801, ID, 11)).thenReturn(List.of());
        when(history.complete(eq(801L), eq(ID), eq(REQUEST), any(), anyString(), isNull(), nullable(String.class)))
                .thenAnswer(call -> message(call.getArgument(3), call.getArgument(4), call.getArgument(6)));
    }

    @AfterEach
    void tearDown() {
        UserContext.removeUserId();
        service.shutdown();
    }

    @Test
    void assistantPostStartsAnAsyncServletStream() throws Exception {
        when(chat.stream(any(), eq("你好"))).thenReturn(Flux.just("第一段", "第二段").delayElements(Duration.ofMillis(20)));
        var result = send();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .containsSubsequence("event:started", "event:delta", "第一段", "第二段", "event:done", "COMPLETED");
        verify(history).complete(801, ID, REQUEST, AssistantHistory.Status.COMPLETED, "第一段第二段", null, null);
    }

    @Test
    void explicitStopDisposesSubscriptionAndKeepsPartialOutput() throws Exception {
        var subscribed = new CountDownLatch(1);
        var disposed = new CountDownLatch(1);
        when(chat.stream(any(), eq("你好"))).thenReturn(Flux.just("收到").concatWith(Flux.never())
                .doOnSubscribe(ignored -> subscribed.countDown()).doOnCancel(disposed::countDown));
        var result = send();
        assertThat(subscribed.await(2, TimeUnit.SECONDS)).isTrue();
        mvc.perform(post(BASE + "/requests/" + REQUEST + "/stop"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));
        assertThat(disposed.await(2, TimeUnit.SECONDS)).isTrue();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        assertThat(result.getResponse().getContentAsString()).contains("event:done", "CANCELLED");
    }

    @Test
    void upstreamFailureDoesNotExposeRawException() throws Exception {
        when(chat.stream(any(), eq("你好"))).thenReturn(Flux.error(new IllegalStateException("not-for-client")));
        var result = send();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        assertThat(result.getResponse().getContentAsString()).contains("event:error", "MODEL_ERROR", "FAILED")
                .doesNotContain("not-for-client");
    }

    @Test
    void deadlineInterruptsSilentModelAndPersistsFailure() throws Exception {
        service.shutdown();
        build(Duration.ofMillis(500));
        var disposed = new CountDownLatch(1);
        when(chat.stream(any(), eq("你好"))).thenReturn(Flux.<String>never().doOnCancel(disposed::countDown));
        var result = send();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        assertThat(disposed.await(2, TimeUnit.SECONDS)).isTrue();
        verify(history).complete(801, ID, REQUEST, AssistantHistory.Status.FAILED, "", null, "TIMEOUT");
    }

    @Test
    void recommendationWithoutBudgetAsksForItBeforeCallingTheModel() throws Exception {
        String question = "帮我推荐路线";
        when(history.start(801, ID, REQUEST, question)).thenReturn(new AssistantHistory.Turn(
                message(AssistantHistory.Status.GENERATING, "", null), false));
        when(chat.stream(any(), eq(question))).thenReturn(Flux.just("一般对话"));
        var result = mvc.perform(post(BASE + "/stream").contentType("application/json")
                .content("""
                        {"requestId":"bcc2bcde-0581-400e-b468-26b9c3f4480b","message":"帮我推荐路线"}
                        """)).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("预算");
        verifyNoInteractions(chat);
    }

    private void build(Duration timeout) {
        var properties = new AiModelProperties(true, "openai-compatible", "http://127.0.0.1", "fixture",
                "/v1/chat/completions", Duration.ofSeconds(1), Duration.ofSeconds(1), timeout);
        var skills = new AssistantSkills(mock(AiToolRecommendationService.class), mock(KnowledgeService.class),
                mock(PetInfoService.class));
        service = new AssistantStream(history, chat, properties, skills, new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(new AssistantController(history, service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private MvcResult send() throws Exception {
        return mvc.perform(post(BASE + "/stream").contentType("application/json")
                .accept("text/event-stream, application/json").content("""
                        {"requestId":"bcc2bcde-0581-400e-b468-26b9c3f4480b","message":"你好"}
                        """)).andExpect(request().asyncStarted()).andReturn();
    }

    private static AssistantHistory.Message message(AssistantHistory.Status status, String text, String error) {
        return new AssistantHistory.Message(11, REQUEST, "ASSISTANT", status, text, null, error, Instant.EPOCH);
    }
}
