package com.nfu.pettravel.ops;

import com.nfu.pettravel.common.ApiResponse;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.common.annotation.AdminOnly;
import com.nfu.pettravel.enums.UserRole;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.service.AppointmentOrderService;
import com.nfu.pettravel.utils.UserContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@Validated
class OperationsController {
    private final OperationsService operations;
    private final PetQualifications qualifications;
    private final OperationAudit audit;
    private final AppointmentOrderService orders;

    OperationsController(OperationsService operations, PetQualifications qualifications,
                         OperationAudit audit, AppointmentOrderService orders) {
        this.operations = operations;
        this.qualifications = qualifications;
        this.audit = audit;
        this.orders = orders;
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/dashboard")
    ApiResponse<OperationsService.Dashboard> dashboard(@RequestParam(defaultValue = "30") @Min(1) @Max(90) int days) {
        return ApiResponse.success(operations.dashboard(days));
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/users")
    ApiResponse<List<Map<String, Object>>> users(@RequestParam(defaultValue = "") @Size(max = 50) String search,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(operations.users(search, before));
    }

    @AdminOnly
    @PostMapping("/api/admin/operations/users/{id}")
    ApiResponse<Void> updateUser(@PathVariable @Positive long id, @Valid @RequestBody UserChange body) {
        operations.updateUser(actor(), id, body.enabled(), UserRole.fromCode(body.role()));
        return ApiResponse.success();
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/pets")
    ApiResponse<List<Map<String, Object>>> pets(@RequestParam(required = false) @Positive Long owner,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(operations.pets(owner, before));
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/routes")
    ApiResponse<List<Map<String, Object>>> routes(@RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(operations.routes(before));
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/orders")
    ApiResponse<List<Map<String, Object>>> orders(@RequestParam(required = false) @Positive Long session,
            @RequestParam(required = false) @Positive Long owner,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(operations.orders(session, owner, before));
    }

    @AdminOnly
    @PostMapping("/api/admin/operations/orders/{id}/complete")
    @Transactional(rollbackFor = Exception.class)
    public ApiResponse<Void> complete(@PathVariable @Positive long id) {
        orders.complete(id);
        audit.record(actor(), "ORDER_COMPLETE", id);
        return ApiResponse.success();
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/audit")
    ApiResponse<List<OperationAudit.Entry>> audit(@RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(audit.recent(before));
    }

    @GetMapping("/api/pets/{id}/qualification")
    ApiResponse<PetQualifications.Qualification> myQualification(@PathVariable @Positive long id) {
        return ApiResponse.success(qualifications.mine(actor(), id));
    }

    @PostMapping("/api/pets/{id}/qualification")
    ApiResponse<PetQualifications.Qualification> submit(@PathVariable @Positive long id, @Valid @RequestBody Evidence body) {
        return ApiResponse.success(qualifications.submit(actor(), id, body.note().strip(), body.fileId()));
    }

    @AdminOnly
    @GetMapping("/api/admin/operations/qualifications")
    ApiResponse<List<PetQualifications.Qualification>> pending(
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before) {
        return ApiResponse.success(qualifications.pending(before));
    }

    @AdminOnly
    @PostMapping("/api/admin/operations/qualifications/{id}/review")
    ApiResponse<PetQualifications.Qualification> review(@PathVariable @Positive long id, @Valid @RequestBody Review body) {
        return ApiResponse.success(qualifications.review(actor(), id, body.revision(), body.approve(), body.note().strip()));
    }

    private long actor() {
        Long owner = UserContext.getUserId();
        if (owner == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        return owner;
    }

    record UserChange(@NotNull Boolean enabled, @NotNull @Min(0) @Max(1) Integer role) { }
    record Evidence(@NotBlank @Size(max = 300) String note, UUID fileId) { }
    record Review(@Positive int revision, @NotNull Boolean approve, @NotBlank @Size(max = 300) String note) { }
}
