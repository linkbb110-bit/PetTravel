package com.nfu.pettravel.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nfu.pettravel.entity.TradeException;

/**
 * 需要核对或人工处置的交易异常。相同异常证据按业务键去重。
 *
 * @author Codex
 * @date 2026/12/13
 */
public interface TradeExceptionMapper extends BaseMapper<TradeException> {
}
