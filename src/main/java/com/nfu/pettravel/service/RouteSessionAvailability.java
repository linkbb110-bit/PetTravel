package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 可售场次的数据库查询，供用户选场及推荐复用。下单仍必须通过库存事务重新校验。
 *
 * @author Codex
 * @date 2026/12/11
 */
@Service
public class RouteSessionAvailability {
    public static final int MAX_RESULTS = 50;
    private static final ZoneId TRAVEL_ZONE = ZoneId.of("Asia/Shanghai");

    private final RouteSessionMapper sessionMapper;
    private final SessionBookingMode bookingMode;
    private final Clock clock;

    public RouteSessionAvailability(
            RouteSessionMapper sessionMapper, SessionBookingMode bookingMode, ObjectProvider<Clock> clocks) {
        this.sessionMapper = sessionMapper;
        this.bookingMode = bookingMode;
        this.clock = clocks.getIfAvailable(Clock::systemUTC);
    }

    /**
     * 查询按出发时间排序的可售场次；日期按中国标准时间解释，写入及比较使用 UTC。
     *
     * @param routeId 路线范围，为空时不限定路线
     * @param date 出发日期，为空时查询下一批未来场次
     * @param maximumPrice 单场价格上限，为空时不限制价格
     * @param limit 返回条数，最大为 MAX_RESULTS
     * @return 当前 MySQL 可预约场次快照
     */
    public List<RouteSession> findAvailable(Long routeId, LocalDate date, BigDecimal maximumPrice, int limit) {
        if (date != null && (date.getYear() < 1000 || date.getYear() >= 9999)) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "出发日期超出支持范围");
        }
        if (!bookingMode.allowsSessionBooking()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime dayStart = date == null ? null : atStartOfDayUtc(date);
        LocalDateTime nextDay = date == null ? null : atStartOfDayUtc(date.plusDays(1));
        return sessionMapper.selectList(Wrappers.<RouteSession>lambdaQuery()
                .eq(routeId != null, RouteSession::getRouteId, routeId)
                .inSql(RouteSession::getRouteId, "SELECT id FROM camp_route WHERE status = 1 AND is_deleted = 0")
                .eq(RouteSession::getStatus, RouteSessionStatus.PUBLISHED)
                .eq(RouteSession::getInventoryReady, true)
                .gt(RouteSession::getStartsAt, now)
                .gt(RouteSession::getBookingDeadlineAt, now)
                .gt(RouteSession::getAvailableStock, 0)
                .ge(date != null, RouteSession::getStartsAt, dayStart)
                .lt(date != null, RouteSession::getStartsAt, nextDay)
                .le(maximumPrice != null, RouteSession::getPrice, maximumPrice)
                .orderByAsc(RouteSession::getStartsAt, RouteSession::getId)
                .last("LIMIT " + Math.max(1, Math.min(limit, MAX_RESULTS))));
    }

    private LocalDateTime atStartOfDayUtc(LocalDate date) {
        return LocalDateTime.ofInstant(date.atStartOfDay(TRAVEL_ZONE).toInstant(), ZoneOffset.UTC);
    }
}
