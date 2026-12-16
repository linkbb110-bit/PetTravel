package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.TradeFact;

/**
 * 已验证的外部事实。事实字段供重放，处理状态和租约独立于原始证据。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface TradeFactMapper extends BaseMapper<TradeFact> {
}
