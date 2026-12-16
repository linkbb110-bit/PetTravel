package com.nfu.pettravel.support;

import com.nfu.pettravel.ai.AiMetrics;
import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.utils.UserContext;
import io.micrometer.core.instrument.Measurement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;
import java.util.stream.StreamSupport;

@RestController
@Validated
class SupportController {
    private final SupportTickets tickets;
    private final JdbcTemplate jdbc;
    private final AiMetrics metrics;

    SupportController(SupportTickets tickets, JdbcTemplate jdbc, AiMetrics metrics) {
        this.tickets = tickets;
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    @GetMapping("/api/support/tickets")
    ApiResponse<List<SupportTickets.Ticket>> mine(@RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(tickets.mine(owner(), before));
    }

    @PostMapping("/api/support/tickets")
    ApiResponse<SupportTickets.Ticket> open(@Valid @RequestBody Open request) {
        Long order;
        try {
            order = request.orderId() == null ? null : Long.valueOf(request.orderId());
        } catch (NumberFormatException invalid) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT);
        }
        return ApiResponse.success(tickets.create(owner(), request.requestId(), order,
                request.subject().strip(), request.description().strip()));
    }

    @AdminOnly
    @GetMapping("/api/admin/support/tickets")
    ApiResponse<List<SupportTickets.Ticket>> queue(@RequestParam(defaultValue = "false") boolean resolved,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(tickets.queue(resolved, before));
    }

    @AdminOnly
    @PostMapping("/api/admin/support/tickets/{id}/reply")
    ApiResponse<SupportTickets.Ticket> reply(@PathVariable @Positive long id, @Valid @RequestBody Reply request) {
        return ApiResponse.success(tickets.reply(owner(), id, request.message().strip()));
    }

    @AdminOnly
    @GetMapping("/api/admin/support/ai-usage")
    ApiResponse<Usage> usage() {
        List<ToolCount> tools = jdbc.query("""
                SELECT tool,outcome,COUNT(*) FROM support_tool_audit
                WHERE created_at>=UTC_TIMESTAMP(6)-INTERVAL 24 HOUR GROUP BY tool,outcome ORDER BY tool,outcome
                """, (rs, row) -> new ToolCount(rs.getString(1), rs.getString(2), rs.getLong(3)));
        var meters = metrics.registry().getMeters().stream()
                .filter(meter -> List.of("pettravel.ai.chat", "pettravel.ai.tokens", "pettravel.ai.tool",
                        "pettravel.ai.result").contains(meter.getId().getName()))
                .flatMap(meter -> StreamSupport.stream(meter.measure().spliterator(), false)
                        .filter(measure -> List.of("COUNT", "TOTAL_TIME").contains(measure.getStatistic().name()))
                        .map(measure -> reading(meter.getId(), measure)))
                .toList();
        return ApiResponse.success(new Usage(tools, meters));
    }

    private MeterReading reading(io.micrometer.core.instrument.Meter.Id id, Measurement value) {
        return new MeterReading(id.getName(), id.getTag("scope"), id.getTag("outcome"), id.getTag("kind"),
                value.getStatistic().name(), value.getValue());
    }

    private long owner() {
        Long actor = UserContext.getUserId();
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return actor;
    }

    record Open(@NotNull UUID requestId, @Pattern(regexp = "[1-9][0-9]{0,18}") String orderId,
                @NotBlank @Size(max = 80) String subject, @NotBlank @Size(max = 1000) String description) { }
    record Reply(@NotBlank @Size(max = 1000) String message) { }
    record ToolCount(String tool, String outcome, long count) { }
    record MeterReading(String metric, String scope, String outcome, String kind, String statistic, double value) { }
    record Usage(List<ToolCount> last24Hours, List<MeterReading> sinceProcessStarted) { }
}
