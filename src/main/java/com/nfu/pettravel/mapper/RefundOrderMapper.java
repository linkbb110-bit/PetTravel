package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.RefundOrder;

/**
 * 原支付的整单退款。退款重试继续使用已持久化的商户退款号。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface RefundOrderMapper extends BaseMapper<RefundOrder> {
}
