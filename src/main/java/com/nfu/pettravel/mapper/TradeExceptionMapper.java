package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.TradeException;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 需要核对或人工处置的交易异常。相同异常证据按业务键去重。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface TradeExceptionMapper extends BaseMapper<TradeException> {
    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM payment_attempt p
                JOIN trade_fact_inbox f ON f.channel = p.channel AND f.provider_account = p.provider_account
                    AND f.merchant_payment_no = p.merchant_payment_no
                JOIN trade_exception x ON x.fact_id = f.id
                WHERE p.order_id = #{orderId} AND x.status != 'RESOLVED'
                  AND x.exception_type IN ('FACT_CONFLICT', 'INCOMPATIBLE_PAYMENT_EVENT')
            )
            """)
    boolean hasCorrelatedEvidenceConflict(@Param("orderId") long orderId);
}
