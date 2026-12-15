package com.nfu.pettravel.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.entity.RouteSession;
import com.nfu.pettravel.enums.OrderStatus;
import com.nfu.pettravel.enums.RouteSessionStatus;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.mapper.RouteSessionMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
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
        return queryAvailable(routeId, date, date, maximumPrice, null, null, null, null, limit);
    }

    /**
     * 为已验证归属及疫苗资质的宠物查询可预约场次。结果用于推荐，提交预约时仍须锁内重验。
     *
     * @param petId 已通过权限校验的宠物编号
     * @param date 期望出发日期，可空
     * @param maximumPrice 用户预算上限
     * @param limit 最大候选数
     * @return 过滤冲突预约后的候选场次
     */
    public List<RouteSession> findAvailableForPet(long petId, LocalDate date, BigDecimal maximumPrice, int limit) {
        return queryAvailable(null, date, date, maximumPrice, petId, null, null, null, limit);
    }

    /** 查询已验证宠物的场次。地区以路线标题匹配，开始与结束时段使用中国标准时间。 */
    public List<RouteSession> findAvailableForTrip(long petId, LocalDate date, LocalDate endDate,
            BigDecimal budget, LocalTime from, LocalTime until, String region, int limit) {
        return queryAvailable(null, date, endDate, budget, petId, from, until, region, limit);
    }

    private List<RouteSession> queryAvailable(Long routeId, LocalDate date, LocalDate endDate,
            BigDecimal maximumPrice, Long petId, LocalTime from, LocalTime until, String region, int limit) {
        if (date != null && (date.getYear() < 1000 || date.getYear() >= 9999)) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "出发日期超出支持范围");
        }
        if (!bookingMode.allowsSessionBooking()) {
            return List.of();
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime dayStart = date == null ? null : atStartOfDayUtc(date);
        LocalDateTime nextDay = date == null ? null : atStartOfDayUtc(endDate.plusDays(1));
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
                .apply(from != null, "TIME(DATE_ADD(starts_at, INTERVAL 8 HOUR)) >= {0}", from)
                .apply(until != null, """
                        DATE(DATE_ADD(starts_at, INTERVAL 8 HOUR)) = DATE(DATE_ADD(ends_at, INTERVAL 8 HOUR))
                        AND TIME(DATE_ADD(ends_at, INTERVAL 8 HOUR)) <= {0}
                        """, until)
                .apply(region != null, """
                        EXISTS (SELECT 1 FROM camp_route r WHERE r.id=route_session.route_id
                                AND LOCATE({0}, r.title)>0)
                        """, region)
                // 先按与预约一致的半开时段过滤，再截取候选。历史路线订单没有场次时段。
                .apply(petId != null, """
                        NOT EXISTS (
                            SELECT 1 FROM appointment_order booked
                            WHERE booked.pet_id = {0} AND booked.is_deleted = 0
                              AND booked.order_status IN ({1}, {2}, {3})
                              AND booked.session_id IS NOT NULL
                              AND booked.session_starts_at < route_session.ends_at
                              AND booked.session_ends_at > route_session.starts_at
                        )
                        """, petId, OrderStatus.WAIT_PAY.getCode(), OrderStatus.PAID.getCode(),
                        OrderStatus.COMPLETED.getCode())
                .orderByAsc(RouteSession::getStartsAt, RouteSession::getId)
                .last("LIMIT " + Math.max(1, Math.min(limit, MAX_RESULTS))));
    }

    private LocalDateTime atStartOfDayUtc(LocalDate date) {
        return LocalDateTime.ofInstant(date.atStartOfDay(TRAVEL_ZONE).toInstant(), ZoneOffset.UTC);
    }
}
