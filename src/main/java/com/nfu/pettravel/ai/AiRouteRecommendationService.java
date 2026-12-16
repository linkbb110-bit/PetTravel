package com.nfu.pettravel.ai;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.CampRoute;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.CampRouteMapper;
import com.nfu.pettravel.mapper.PetInfoMapper;
import com.nfu.pettravel.service.RouteSessionAvailability;
import com.nfu.pettravel.service.SessionBookingMode;
import com.nfu.pettravel.utils.UserContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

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
    private final RouteSessionAvailability sessionAvailability;
    private final SessionBookingMode bookingMode;

    public AiRouteRecommendationService(PetInfoMapper pets, CampRouteMapper routes, SpringAiRouteRankingModel model,
                                        RouteSessionAvailability sessionAvailability, SessionBookingMode bookingMode) {
        this.pets = pets;
        this.routes = routes;
        this.model = model;
        this.sessionAvailability = sessionAvailability;
        this.bookingMode = bookingMode;
    }

    public RouteRecommendationResponse recommend(RouteRecommendationRequest request) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        PetInfo pet = requirePet(userId, request.petId());
        List<Route> candidates = findCandidates(request.budget(), pet.getId(), request.date());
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
                            pet.getCharacterTags()), candidates,
                    request.date() == null ? null : request.date().toString()));
        } catch (JsonProcessingException encodingFailure) {
            throw new IllegalStateException("Unable to prepare recommendation input");
        }
        final String output;
        try {
            output = model.rank(payload, hasSessionCandidates(candidates));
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
    public List<Route> findCandidates(BigDecimal budget, long petId, LocalDate date) {
        if (bookingMode.allowsSessionBooking()) {
            return findSessionCandidates(budget, petId, date);
        }
        // 旧库存没有可信的出发日期，只能回答未指定日期的请求。预约暂停时也不列可售候选。
        if (!bookingMode.allowsLegacyBooking() || date != null) {
            return List.of();
        }
        return routes.selectList(Wrappers.<CampRoute>lambdaQuery()
                        .select(CampRoute::getId, CampRoute::getTitle, CampRoute::getPrice)
                        .eq(CampRoute::getStatus, 1).eq(CampRoute::getIsDeleted, 0)
                        .gt(CampRoute::getAvailableStock, 0).ge(CampRoute::getPrice, BigDecimal.ZERO)
                        .le(CampRoute::getPrice, budget)
                        .orderByAsc(CampRoute::getPrice, CampRoute::getId).last("LIMIT " + CANDIDATE_LIMIT))
                .stream().map(route -> new Route(route.getId().toString(), route.getTitle(), route.getPrice())).toList();
    }

    private List<Route> findSessionCandidates(BigDecimal budget, long petId, LocalDate date) {
        List<RouteSession> sessions = sessionAvailability.findAvailableForPet(petId, date, budget, CANDIDATE_LIMIT);
        return sessionRoutes(sessions);
    }

    @Transactional(readOnly = true, timeout = 2)
    public List<Route> findTripCandidates(long petId, LocalDate date, LocalDate endDate, BigDecimal budget,
                                        LocalTime from, LocalTime until, String region) {
        return sessionRoutes(sessionAvailability.findAvailableForTrip(petId, date, endDate,
                budget, from, until, region, CANDIDATE_LIMIT));
    }

    /** 模型只可从现有组合白名单排序。非法结果与模型故障均使用服务端排序。 */
    public List<Route> rankTripCandidates(String preference, List<Route> candidates) {
        if (!model.available() || candidates.isEmpty()) {
            return candidates;
        }
        try {
            String payload = JSON.writeValueAsString(Map.of("preference", preference, "candidates", candidates));
            return validateOutput(model.rank(payload, true), candidates);
        } catch (JsonProcessingException | RuntimeException invalid) {
            return candidates;
        }
    }

    private List<Route> sessionRoutes(List<RouteSession> sessions) {
        if (sessions.isEmpty()) {
            return List.of();
        }
        List<Long> routeIds = sessions.stream().map(RouteSession::getRouteId).distinct().toList();
        Map<Long, String> titles = routes.selectList(Wrappers.<CampRoute>lambdaQuery()
                        .select(CampRoute::getId, CampRoute::getTitle)
                        .in(CampRoute::getId, routeIds)
                        .eq(CampRoute::getStatus, 1)
                        .eq(CampRoute::getIsDeleted, 0))
                .stream().collect(Collectors.toMap(CampRoute::getId, CampRoute::getTitle));
        // 列表来自数据库快照。场次定价和余量采用场次记录，不能被路线级字段覆盖。
        return sessions.stream().filter(session -> titles.containsKey(session.getRouteId()))
                .map(session -> new Route(session.getRouteId().toString(), titles.get(session.getRouteId()),
                        session.getPrice(), session.getId().toString(),
                        session.getStartsAt().toInstant(ZoneOffset.UTC).toString(),
                        session.getEndsAt().toInstant(ZoneOffset.UTC).toString(), session.getAvailableStock()))
                .toList();
    }

    List<Route> validateOutput(String output, List<Route> candidates) throws JsonProcessingException {
        if (output == null || output.length() > 4096) {
            throw new IllegalArgumentException("Invalid model response");
        }
        JsonNode root = JSON.readTree(output);
        boolean sessionMode = hasSessionCandidates(candidates);
        String field = sessionMode ? "sessions" : "routeIds";
        if (root == null || !root.isObject() || root.size() != 1 || !root.has(field)) {
            throw new IllegalArgumentException("Invalid response shape");
        }
        JsonNode ids = root.get(field);
        if (!ids.isArray() || ids.isEmpty() || ids.size() > RESULT_LIMIT) {
            throw new IllegalArgumentException("Invalid result count");
        }
        Map<CandidateKey, Route> known = new HashMap<>();
        candidates.forEach(route -> known.put(route.key(), route));
        Set<CandidateKey> seen = new HashSet<>();
        List<Route> selected = new ArrayList<>();
        for (JsonNode id : ids) {
            // 必须命中整组路线和场次，分别命中两个 ID 仍可能是模型拼出的错误关联。
            CandidateKey key = parseKey(id, sessionMode);
            Route candidate = known.get(key);
            if (candidate == null || !seen.add(key)) {
                throw new IllegalArgumentException("Invalid candidate ID");
            }
            selected.add(candidate);
        }
        return List.copyOf(selected);
    }

    private CandidateKey parseKey(JsonNode node, boolean sessionMode) {
        if (!sessionMode && node.isTextual()) {
            return new CandidateKey(node.textValue(), null);
        }
        if (sessionMode && node.isObject() && node.size() == 2
                && node.path("routeId").isTextual() && node.path("sessionId").isTextual()) {
            return new CandidateKey(node.get("routeId").textValue(), node.get("sessionId").textValue());
        }
        throw new IllegalArgumentException("Invalid candidate ID");
    }

    static boolean hasSessionCandidates(List<Route> candidates) {
        return !candidates.isEmpty() && candidates.get(0).sessionId() != null;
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
    private record ModelInput(BigDecimal budget, String requirements, PetFeatures pet, List<Route> candidates,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String date) { }
}
