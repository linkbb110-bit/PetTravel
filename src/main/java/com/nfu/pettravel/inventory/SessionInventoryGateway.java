package com.nfu.pettravel.inventory;

import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 按场次隔离库存、预扣记录和对账锁。
 */
@Component
public class SessionInventoryGateway {
    private final StringRedisTemplate redisTemplate;
    private final RedisInventoryGateway inventoryGateway;
    private final long retentionSeconds;
    private final DefaultRedisScript<Long> checkScript = RedisInventoryGateway.script("lua/session_inventory_check.lua");
    private final DefaultRedisScript<Long> resolveScript = RedisInventoryGateway.script("lua/session_inventory_resolve.lua");

    public SessionInventoryGateway(
            StringRedisTemplate redisTemplate,
            @Value("${pettravel.inventory.reservation-retention:7d}") Duration reservationRetention,
            @Value("${pettravel.inventory.reservation-timeout:2m}") Duration reservationTimeout) {
        this.redisTemplate = redisTemplate;
        this.retentionSeconds = reservationRetention.toSeconds();
        this.inventoryGateway = new RedisInventoryGateway(redisTemplate, reservationRetention,
                reservationTimeout, "pettravel:session-inventory", true);
    }

    /**
     * @return 以场次编号为库存主键的 Redis 操作入口
     */
    public InventoryGateway gateway() {
        return inventoryGateway;
    }

    /**
     * 检查该预扣是否仍记录在当前可用的场次库存中。
     */
    public boolean isReserved(long sessionId, long orderId) {
        return execute(checkScript, sessionId, orderId, Long.toString(orderId));
    }

    /**
     * 按持有场次行锁时得到的订单结果关闭预扣。
     *
     * @return Redis 已处理该预扣且库存仍可信时为 true
     */
    public boolean resolvePending(long sessionId, long orderId, boolean orderCommitted) {
        return execute(resolveScript, sessionId, orderId, Long.toString(orderId),
                Long.toString(retentionSeconds), orderCommitted ? "CONFIRMED" : "COMPENSATED");
    }

    private boolean execute(DefaultRedisScript<Long> script, long sessionId, long orderId, String... args) {
        Long result = redisTemplate.execute(script,
                List.of(inventoryGateway.stockKey(sessionId), inventoryGateway.pendingCountKey(sessionId),
                        inventoryGateway.pendingSetKey(sessionId), inventoryGateway.reservationKey(sessionId, orderId)),
                (Object[]) args);
        if (result == null) {
            throw new BusinessException(ErrorCode.INVENTORY_OPERATION_FAILED);
        }
        return result == 1;
    }
}
