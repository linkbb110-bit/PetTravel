package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.InventoryCompensationTask;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface InventoryCompensationTaskMapper extends BaseMapper<InventoryCompensationTask> {
    int markSucceeded(@Param("orderId") long orderId, @Param("taskType") String taskType);

    List<InventoryCompensationTask> findDueTasks(
            @Param("now") LocalDateTime now, @Param("limit") int limit);

    int claim(@Param("id") long id);

    int complete(@Param("id") long id);

    int retry(@Param("id") long id,
              @Param("nextRetryTime") LocalDateTime nextRetryTime,
              @Param("lastError") String lastError,
              @Param("maxRetries") int maxRetries);

    int requeueStale(@Param("staleBefore") LocalDateTime staleBefore);

    long countBlockingByRoute(@Param("routeId") long routeId);

    int resetRouteReconciliation(@Param("routeId") long routeId,
                                 @Param("nextRetryTime") LocalDateTime nextRetryTime);

    List<Long> findNeedsReconcileRouteIds(@Param("limit") int limit);

    int markNeedsReconcileSucceeded(@Param("routeId") long routeId);

    /** 统计仍需保留 Redis 路线库存的历史任务。 */
    long countUnfinishedLegacyTasks(@Param("routeId") long routeId);

    /** 标记同一场次的指定任务成功。 */
    int markSessionTaskSucceeded(@Param("orderId") long orderId, @Param("sessionId") long sessionId,
                                 @Param("taskType") String taskType);

    /** 重置该场次的对账任务。 */
    int resetSessionReconciliation(@Param("sessionId") long sessionId,
                                   @Param("nextRetryTime") LocalDateTime nextRetryTime);

    /** 查询已用尽普通重试次数的场次。 */
    List<Long> findNeedsReconcileSessionIds(@Param("limit") int limit);

    /** 在绝对库存同步后结束同一场次的升级任务。 */
    int markSessionNeedsReconcileSucceeded(@Param("sessionId") long sessionId);
}
