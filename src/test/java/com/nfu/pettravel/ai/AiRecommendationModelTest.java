package com.nfu.pettravel.ai;

import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "pettravel.ai.enabled=true")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AiRecommendationModelTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @MockBean ChatModel chatModel;
    private String bearer;

    @BeforeEach
    void dataAndMockModel() {
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,phone,role_type,status,auth_version,create_time,update_time,is_deleted)
                VALUES(71,'ai-owner','private-password','13800000000',0,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,character_tags,create_time,update_time,is_deleted)
                VALUES(72,71,'private-pet-name','corgi',24,1,'friendly',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (73,999,'foreign-private-pet','cat',12,1,'private',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                VALUES(74,'路线A',50,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (79,'路线B',80,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        bearer = "Bearer " + jwt.generateToken(71L, "ai-owner", UserRole.USER, 0);
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());
        answer("{\"routeIds\":[\"79\",\"74\"]}");
    }

    @Test
    void realChatClientUsesMockModelRankingAndReturnsOnlyCanonicalData() throws Exception {
        mvc.perform(post("/api/ai/routes/recommend").header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":72,\"requirements\":\"喜欢散步 {自然语言原样传递}\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("79"))
                .andExpect(jsonPath("$.data.routes[0].title").value("路线B"))
                .andExpect(jsonPath("$.data.routes[0].price").value(80))
                .andExpect(jsonPath("$.data.routes[1].routeId").value("74"));
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        String input = prompt.getValue().getContents();
        assertThat(input).contains("corgi", "friendly", "自然语言原样传递")
                .doesNotContain("private-pet-name", "foreign-private-pet", "private-password",
                        "13800000000", "ai-owner", "\"petId\"", "\"userId\"");
        assertThat(jdbc.queryForObject("SELECT available_stock FROM camp_route WHERE id=74", Integer.class))
                .isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"routeIds\":[\"999\"]}",
            "{\"routeIds\":[\"74\",\"74\"]}",
            "{\"routeIds\":[]}",
            "{\"routeIds\":[74]}",
            "{\"routeIds\":[\"74\"],\"location\":\"虚构地点\"}",
            "{\"routeIds\":[\"74\"]} trailing",
            "not-json",
            "null"
    })
    void untrustedModelResponseFallsBackWithoutReturningInventedData(String output) throws Exception {
        answer(output);
        perform().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value("INVALID_RESPONSE"))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("74"));
    }

    @Test
    void modelTimeoutHasExplicitFallback() throws Exception {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new ResourceAccessException("private provider diagnostic", new SocketTimeoutException()));
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value("MODEL_TIMEOUT"));
    }

    @Test
    void modelUnavailableDoesNotLeakExceptionDetails() throws Exception {
        when(chatModel.call(any(Prompt.class))).thenThrow(new IllegalStateException("private-provider-diagnostic"));
        var result = perform().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fallbackReason").value("MODEL_UNAVAILABLE")).andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("private-provider-diagnostic");
    }

    @Test
    void noCandidatesDoesNotCallModel() throws Exception {
        jdbc.update("UPDATE camp_route SET available_stock=0");
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("NO_CANDIDATES"));
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void foreignPetNeverReachesModel() throws Exception {
        mvc.perform(post("/api/ai/routes/recommend").header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":73,\"requirements\":\"散步\"}"))
                .andExpect(status().isNotFound());
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void ineligiblePetDoesNotCallModel() throws Exception {
        jdbc.update("UPDATE pet_info SET vaccine_status=0 WHERE id=72");
        perform().andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(40004));
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void candidatesAreBoundedAndAnExistingButExcludedIdIsRejected() throws Exception {
        for (int index = 0; index < 30; index++) {
            jdbc.update("""
                    INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                    VALUES(?,?,?,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                    """, 80 + index, "candidate-" + index, 1 + index);
        }
        answer("{\"routeIds\":[\"100\"]}");
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value("INVALID_RESPONSE"))
                .andExpect(jsonPath("$.data.routes.length()").value(3));
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        var input = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(prompt.getValue().getInstructions().get(1).getText());
        assertThat(input.get("candidates").size()).isEqualTo(20);
    }

    @Test
    void snowflakeIdsAreNeverRounded() throws Exception {
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                VALUES(9007199254740993,'large-id',10,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        answer("{\"routeIds\":[\"9007199254740993\"]}");
        perform().andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("MODEL"))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("9007199254740993"));
    }

    @Test
    void oversizedButOtherwiseValidJsonIsRejected() throws Exception {
        answer(" ".repeat(4097) + "{\"routeIds\":[\"74\"]}");
        perform().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fallbackReason").value("INVALID_RESPONSE"));
    }

    @Test
    void deletedPetNeverReachesTheModel() throws Exception {
        jdbc.update("UPDATE pet_info SET is_deleted=1 WHERE id=72");
        perform().andExpect(status().isNotFound());
        verify(chatModel, never()).call(any(Prompt.class));
    }

    private org.springframework.test.web.servlet.ResultActions perform() throws Exception {
        return mvc.perform(post("/api/ai/routes/recommend").header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"budget\":100,\"petId\":72,\"requirements\":\"希望轻松出游\"}"));
    }

    private void answer(String output) {
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(output)))));
    }
}
