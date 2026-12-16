package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.TradeOperation;

/**
 * 可恢复的外部交易命令。领取代次和可能已发送标记用于处理响应丢失。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface TradeOperationMapper extends BaseMapper<TradeOperation> {
}
