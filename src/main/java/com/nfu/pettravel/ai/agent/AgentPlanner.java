package com.nfu.pettravel.ai.agent;

import com.nfu.pettravel.ai.AiRouteRecommendationService;
import com.nfu.pettravel.ai.RouteRecommendationResponse.Route;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.PetInfoService;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static com.nfu.pettravel.ai.agent.AgentSteps.Tool;
import static com.nfu.pettravel.ai.agent.AgentTypes.Requirements;

/** 固定工具图中只有候选排序可交给模型。模型不会收到实际身份，也无法注册写工具。 */
@Component
class AgentPlanner {
    private static final ZoneId TRIP_ZONE = ZoneId.of("Asia/Shanghai");
    private final PetInfoService pets;
    private final AiRouteRecommendationService routes;
    private final Clock clock;

    AgentPlanner(PetInfoService pets, AiRouteRecommendationService routes, ObjectProvider<Clock> clocks) {
        this.pets = pets;
        this.routes = routes;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    Plan plan(long user, String input, Requirements prior, String selectedPet, AgentSteps steps) {
        List<PetInfo> owned = steps.execute(Tool.GET_MY_PET_INFO, () -> pets.listForUser(user),
                list -> "已核对本人宠物档案");
        Requirements request = AgentRequirements.extract(input, prior, selectedPet, owned);
        List<String> missing = new ArrayList<>();
        if (request.petId() == null) {
            missing.add("本人宠物的名字或编号");
        }
        if (request.date() == null || request.date().isBefore(LocalDate.now(clock.withZone(TRIP_ZONE)))) {
            missing.add("有效的出发日期（YYYY-MM-DD，日期范围最多七天）");
        }
        if (request.budget() == null) {
            missing.add("预算（元）");
        }
        if (!missing.isEmpty()) {
            return new Plan(request, List.of(), null, "请补充" + String.join("、", missing));
        }
        if (request.restriction() != null && !"无".equals(request.restriction())) {
            return new Plan(request, List.of(), null, "暂时无法核实这项额外限制。请用日期、时段、地区或预算表达，"
                    + "或者确认可以移除该限制（限制：无）");
        }
        long petId = Long.parseLong(request.petId());
        PetInfo pet;
        try {
            pet = steps.execute(Tool.CHECK_ELIGIBILITY, () -> routes.requirePet(user, petId), row -> "宠物资质通过");
        } catch (BusinessException denied) {
            return new Plan(request, List.of(), null, "当前宠物无法预约，请核对本人宠物及疫苗资质");
        }
        // 可预约查询共用有效订单的重叠判定。金额、时间与余量均直接采用查询到的场次。
        List<Route> candidates = steps.execute(Tool.SEARCH_AVAILABLE_ROUTES,
                () -> routes.findTripCandidates(petId, request.date(), request.endDate(), request.budget(),
                        request.from(), request.until(), request.region()),
                list -> "符合预算、时段、库存和宠物冲突约束的候选数 " + list.size());
        if (candidates.isEmpty()) {
            return new Plan(request, candidates, pet, "暂无符合条件的场次，可以调整日期、预算或地区");
        }
        List<Route> ranked = request.preference() == null ? candidates : steps.execute(Tool.RANK_CANDIDATES,
                () -> routes.rankTripCandidates(request.preference(), candidates), list -> "已核对候选白名单");
        return new Plan(request, ranked, pet, null);
    }

    record Plan(Requirements requirements, List<Route> candidates, PetInfo pet, String followUp) {
    }
}
