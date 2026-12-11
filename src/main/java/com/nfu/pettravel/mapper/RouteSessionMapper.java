package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nfu.pettravel.entity.RouteSession;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 场次持久层。
 *
 * @author Codex
 * @date 2026/12/11
 */
public interface RouteSessionMapper extends BaseMapper<RouteSession> {
    /**
     * 锁定当前场次，串行化预约、取消和库存恢复。
     */
    default RouteSession lockForInventory(long sessionId) {
        return selectOne(Wrappers.<RouteSession>lambdaQuery()
                .eq(RouteSession::getId, sessionId)
                .last("FOR UPDATE"));
    }

    /**
     * 回补一份已取消订单的场次名额。
     */
    @Update("""
            UPDATE route_session
            SET available_stock = available_stock + 1,
                version = version + 1, update_time = UTC_TIMESTAMP()
            WHERE id = #{sessionId} AND route_id = #{routeId} AND available_stock < total_stock
            """)
    int restoreStock(@Param("sessionId") long sessionId, @Param("routeId") long routeId);

    /**
     * 在 Redis 成功写入后记录场次库存已完成初始化。
     */
    @Update("""
            UPDATE route_session
            SET inventory_ready = 1, version = version + 1, update_time = UTC_TIMESTAMP()
            WHERE id = #{sessionId} AND inventory_ready = 0
            """)
    int markInventoryReady(@Param("sessionId") long sessionId);
}
