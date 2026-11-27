package com.trading.market;

import java.time.LocalDateTime;

/**
 * 市场新闻：标题 + 冲击力度（-1..1，正=利好，负=利空）。
 * symbol 为 null 表示市场级新闻（作用于全部标的）；非 null 表示单标的消息（v2.0 三AI磋商模式）。
 */
public class NewsItem {

    private final String headline;
    private final double impact;
    private final LocalDateTime time;
    private final String symbol;

    public NewsItem(String headline, double impact) {
        this(headline, impact, null);
    }

    public NewsItem(String headline, double impact, String symbol) {
        this.headline = headline;
        this.impact = Math.max(-1, Math.min(1, impact));
        this.time = LocalDateTime.now();
        this.symbol = symbol;
    }

    public String getHeadline() {
        return headline;
    }

    /** 关联标的（市场级新闻为 null） */
    public String getSymbol() {
        return symbol;
    }

    public double getImpact() {
        return impact;
    }

    public LocalDateTime getTime() {
        return time;
    }

    @Override
    public String toString() {
        return "News{headline='" + headline + "', impact=" + String.format("%+.2f", impact) + "}";
    }

}
