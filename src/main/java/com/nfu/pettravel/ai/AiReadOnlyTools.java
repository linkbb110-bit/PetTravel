package com.nfu.pettravel.ai;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import java.math.BigDecimal;
import java.util.List;
import static com.nfu.pettravel.ai.RouteRecommendationResponse.Route;

/** Not a Spring bean: callbacks exist only for the tool-enabled request. */
public final class AiReadOnlyTools {
    private final AiRouteRecommendationService data;
    private final AiMetrics metrics;

    public AiReadOnlyTools(AiRouteRecommendationService data, AiMetrics metrics) {
        this.data = data;
        this.metrics = metrics;
    }

    @Tool(name = "getMyPetInfo", description = "Read only the authenticated user's requested pet. Returns breed, age in months, vaccine status and self-reported tags. No owner ID or private name.")
    public PetView getMyPetInfo(@ToolParam(description = "Positive integer pet ID as a string; must equal the request petId") String petId,
                               ToolContext context) {
        return metrics.measure("tool", "getMyPetInfo", () -> readPet(petId, context));
    }

    private PetView readPet(String petId, ToolContext context) {
        AiToolSession session = session(context);
        session.enter();
        if (petId == null || !petId.matches("[1-9][0-9]{0,18}") || Long.parseLong(petId) != session.petId)
            throw new IllegalArgumentException("Pet access denied");
        var pet = data.requirePet(session.userId, session.petId);
        session.check();
        return new PetView(pet.getBreed(), pet.getAge(), pet.getVaccineStatus().getCode(), pet.getCharacterTags());
    }

    @Tool(name = "searchAvailableRoutes", description = "Read up to 20 eligible candidates within the authenticated request scope. Session booking returns route and session IDs, UTC times, session price and stock. Legacy booking returns route IDs and route prices without dates. The stock snapshot is not a booking guarantee.")
    public List<Route> searchAvailableRoutes(@ToolParam(description = "Nonnegative plain decimal budget string, at most 2 fraction digits, no greater than the request budget") String budget,
                                            ToolContext context) {
        return metrics.measure("tool", "searchAvailableRoutes", () -> search(budget, context));
    }

    private List<Route> search(String budget, ToolContext context) {
        AiToolSession session = session(context);
        session.enter();
        if (budget == null || !budget.matches("(?:0|[1-9][0-9]{0,6})(?:\\.[0-9]{1,2})?"))
            throw new IllegalArgumentException("Invalid budget");
        BigDecimal amount = new BigDecimal(budget);
        if (amount.compareTo(session.budget) > 0) throw new IllegalArgumentException("Budget exceeds request");
        // 日期与具备资格的宠物来自经过鉴权的请求上下文，模型只允许缩小预算。
        return session.record(data.findCandidates(amount, session.petId, session.date));
    }

    private AiToolSession session(ToolContext context) {
        if (context == null || !(context.getContext().get(AiToolSession.CONTEXT_KEY) instanceof AiToolSession session))
            throw new IllegalArgumentException("Verified tool context required");
        return session;
    }

    public record PetView(String breed, Integer ageMonths, Integer vaccineStatus, String selfReportedTags) { }
}
