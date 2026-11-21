package com.nfu.pettravel.ai;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.CampRoute;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.PetInfoMapper;
import com.nfu.pettravel.utils.UserContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.*;

import static com.nfu.pettravel.ai.RouteRecommendationResponse.*;

@Service
public class AiRouteRecommendationService {
    private static final int CANDIDATE_LIMIT = 20;
    private static final int RESULT_LIMIT = 3;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final PetInfoMapper pets;
    private final CampRouteMapper routes;
    private final SpringAiRouteRankingModel model;

    public AiRouteRecommendationService(PetInfoMapper pets, CampRouteMapper routes, SpringAiRouteRankingModel model) {
        this.pets = pets;
        this.routes = routes;
        this.model = model;
    }

    public RouteRecommendationResponse recommend(RouteRecommendationRequest request) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        PetInfo pet = requirePet(userId, request.petId());
        List<Route> candidates = findCandidates(request.budget());
        if (candidates.isEmpty()) {
            return new RouteRecommendationResponse(Mode.NO_CANDIDATES, null, List.of());
        }
        if (!model.available()) {
            return fallback(candidates, FallbackReason.NOT_CONFIGURED);
        }
        final String payload;
        try {
            payload = JSON.writeValueAsString(new ModelInput(request.budget(), request.requirements(),
                    new PetFeatures(pet.getBreed(), pet.getAge(), pet.getVaccineStatus().getCode(),
                            pet.getCharacterTags()), candidates));
        } catch (JsonProcessingException encodingFailure) {
            throw new IllegalStateException("Unable to prepare recommendation input");
        }
        final String output;
        try {
            output = model.rank(payload);
        } catch (RuntimeException unavailable) {
            return fallback(candidates, isTimeout(unavailable)
                    ? FallbackReason.MODEL_TIMEOUT : FallbackReason.MODEL_UNAVAILABLE);
        }
        try {
            return new RouteRecommendationResponse(Mode.MODEL, null, validateOutput(output, candidates));
        } catch (JsonProcessingException | IllegalArgumentException invalidOutput) {
            return fallback(candidates, FallbackReason.INVALID_RESPONSE);
        }
    }

    @Transactional(readOnly = true, timeout = 2)
    public PetInfo requirePet(Long userId, Long petId) {
        PetInfo pet = pets.selectOne(Wrappers.<PetInfo>lambdaQuery()
                .eq(PetInfo::getId, petId).eq(PetInfo::getUserId, userId).eq(PetInfo::getIsDeleted, 0));
        if (pet == null) {
            throw new BusinessException(ErrorCode.PET_NOT_FOUND);
        }
        if (pet.getVaccineStatus() == null || !pet.getVaccineStatus().isEligible()) {
            throw new BusinessException(ErrorCode.PET_NOT_ELIGIBLE);
        }
        return pet;
    }

    @Transactional(readOnly = true, timeout = 2)
    public List<Route> findCandidates(BigDecimal budget) {
        // No DB transaction is held while waiting for the LLM.
        return routes.selectList(Wrappers.<CampRoute>lambdaQuery()
                        .select(CampRoute::getId, CampRoute::getTitle, CampRoute::getPrice)
                        .eq(CampRoute::getStatus, 1).eq(CampRoute::getIsDeleted, 0)
                        .gt(CampRoute::getAvailableStock, 0).ge(CampRoute::getPrice, BigDecimal.ZERO)
                        .le(CampRoute::getPrice, budget)
                        .orderByAsc(CampRoute::getPrice, CampRoute::getId).last("LIMIT " + CANDIDATE_LIMIT))
                .stream().map(route -> new Route(route.getId().toString(), route.getTitle(), route.getPrice())).toList();
    }

    List<Route> validateOutput(String output, List<Route> candidates) throws JsonProcessingException {
        if (output == null || output.length() > 4096) {
            throw new IllegalArgumentException("Invalid model response");
        }
        JsonNode root = JSON.readTree(output);
        if (root == null || !root.isObject() || root.size() != 1 || !root.has("routeIds")) {
            throw new IllegalArgumentException("Invalid response shape");
        }
        JsonNode ids = root.get("routeIds");
        if (!ids.isArray() || ids.isEmpty() || ids.size() > RESULT_LIMIT) {
            throw new IllegalArgumentException("Invalid result count");
        }
        Map<String, Route> known = new HashMap<>();
        candidates.forEach(route -> known.put(route.routeId(), route));
        Set<String> seen = new HashSet<>();
        List<Route> selected = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isTextual() || !known.containsKey(id.textValue()) || !seen.add(id.textValue())) {
                throw new IllegalArgumentException("Invalid candidate ID");
            }
            selected.add(known.get(id.textValue()));
        }
        return List.copyOf(selected);
    }

    RouteRecommendationResponse fallback(List<Route> candidates, FallbackReason reason) {
        return new RouteRecommendationResponse(Mode.RULE_FALLBACK, reason,
                candidates.stream().limit(RESULT_LIMIT).toList());
    }

    boolean isTimeout(Throwable failure) {
        for (int depth = 0; failure != null && depth < 10; depth++, failure = failure.getCause()) {
            if (failure instanceof SocketTimeoutException || failure instanceof HttpTimeoutException
                    || failure instanceof java.util.concurrent.TimeoutException
                    || failure instanceof java.sql.SQLTimeoutException
                    || failure instanceof org.springframework.dao.QueryTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private record PetFeatures(String breed, Integer ageMonths, Integer vaccineStatus, String selfReportedTags) { }
    private record ModelInput(BigDecimal budget, String requirements, PetFeatures pet, List<Route> candidates) { }
}
