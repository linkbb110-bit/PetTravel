package com.nfu.pettravel.ai;

import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "pettravel.ai.enabled=false")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AiRecommendationContractTest {
    private static final String URL = "/api/ai/routes/recommend";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    private String bearer;

    @BeforeEach
    void data() {
        jdbc.update("DELETE FROM sys_user");
        jdbc.update("DELETE FROM pet_info");
        jdbc.update("DELETE FROM camp_route");
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role_type,status,auth_version,create_time,update_time,is_deleted)
                VALUES(71,'ai-owner','unused',0,1,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO pet_info(id,user_id,name,breed,age,vaccine_status,create_time,update_time,is_deleted)
                VALUES(72,71,'private-pet-name','corgi',24,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (73,999,'other-private-pet','cat',12,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        jdbc.update("""
                INSERT INTO camp_route(id,title,price,total_stock,available_stock,version,status,create_time,update_time,is_deleted)
                VALUES(74,'真实路线',50,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (75,'预算外',1000,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (76,'未上线',30,5,3,0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (77,'无库存',20,5,0,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0),
                      (78,'已删除',10,5,3,0,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)
                """);
        bearer = "Bearer " + jwt.generateToken(71L, "ai-owner", UserRole.USER, 0);
    }

    @Test
    void missingModelConfigurationUsesExplicitRuleFallbackFromRealCandidates() throws Exception {
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":72,\"requirements\":\"希望轻松出游\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mode").value("RULE_FALLBACK"))
                .andExpect(jsonPath("$.data.fallbackReason").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.data.routes.length()").value(1))
                .andExpect(jsonPath("$.data.routes[0].routeId").value("74"))
                .andExpect(jsonPath("$.data.routes[0].title").value("真实路线"))
                .andExpect(jsonPath("$.data.routes[0].price").value(50));
    }

    @Test
    void noCandidatesReturnsAnEmptyResult() throws Exception {
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":0,\"petId\":72,\"requirements\":\"希望轻松出游\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.mode").value("NO_CANDIDATES"))
                .andExpect(jsonPath("$.data.routes.length()").value(0));
    }

    @Test
    void foreignAndMissingPetHaveTheSame404Response() throws Exception {
        for (long id : new long[]{73L, 9999L}) {
            mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"budget\":100,\"petId\":" + id + ",\"requirements\":\"散步\"}"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value(40401));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"budget\":-1,\"petId\":72,\"requirements\":\"散步\"}",
            "{\"budget\":1.001,\"petId\":72,\"requirements\":\"散步\"}",
            "{\"budget\":100,\"petId\":0,\"requirements\":\"散步\"}",
            "{\"budget\":100,\"petId\":72,\"requirements\":\" \"}",
            "{\"petId\":72,\"requirements\":\"散步\"}"
    })
    void invalidInputIs400(String input) throws Exception {
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"72.9", "72.0", "7.2e1", "\"72.9\""})
    void fractionalPetIdMustNotBeSilentlyCoercedToAnotherPet(String petId) throws Exception {
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":" + petId + ",\"requirements\":\"散步\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void jwtIsRequired() throws Exception {
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":72,\"requirements\":\"散步\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void revokedJwtCannotUseRecommendation() throws Exception {
        jdbc.update("UPDATE sys_user SET auth_version=1 WHERE id=71");
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":72,\"requirements\":\"散步\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void excessivelyLongRequirementsAreRejected() throws Exception {
        mvc.perform(post(URL).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"budget\":100,\"petId\":72,\"requirements\":\"" + "a".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void openApiEndpointRemainsCompatibleWithBoot35() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
    }
}
