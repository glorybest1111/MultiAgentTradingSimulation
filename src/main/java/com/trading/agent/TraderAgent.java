package com.trading.agent;

import com.trading.model.Decision;
import com.trading.model.Trade;

/**
 * 交易者统一接口：人类交易者、AI 策略、做市商都实现该接口。
 */
public interface TraderAgent {

    /** 交易者名称（用于账户归属与排名） */
    String getName();

    /**
     * 每个交易周期调用一次。
     * 通过 api 下单/撤单，返回本次决策记录（用于 AI 可解释日志）。
     */
    Decision onTick(MarketSnapshot snapshot, TradingApi api);

    /** 每笔归属本交易者的实际成交，包括挂单被动成交和部分成交。 */
    default void onFill(Trade trade) {
    }

    /**
     * 市场整体重置（v2.2 退出登录「不保留」）时调用：清除策略内部状态
     * （止损单引用、新闻记忆、硬负面待办等），使 AI 以干净状态重新开始。
     * 默认空实现：控制台旧策略不受影响。
     */
    default void reset() {
    }

}
