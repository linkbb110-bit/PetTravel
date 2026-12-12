package com.nfu.pettravel.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 管理员可编辑的场次定义。创建时必须给全，编辑时只提交变动字段。
 *
 * @author Codex
 * @date 2026/12/11
 */
public record RouteSessionWriteRequest(
        OffsetDateTime startsAt,
        OffsetDateTime endsAt,
        OffsetDateTime bookingDeadlineAt,
        @PositiveOrZero @Digits(integer = 8, fraction = 2) BigDecimal price,
        @PositiveOrZero @Digits(integer = 10, fraction = 0)
        @DecimalMax("2147483647") BigDecimal totalStock) {

    @JsonAnySetter
    private void rejectReadOnlyField(String field, JsonNode value) {
        throw new IllegalArgumentException("包含不可编辑的场次字段");
    }
}
