package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.PaymentAttempt;

/**
 * 一次支付尝试。商户支付号在重试和查单时保持不变。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface PaymentAttemptMapper extends BaseMapper<PaymentAttempt> {
}
