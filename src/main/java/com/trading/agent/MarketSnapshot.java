package com.trading.agent;

import com.trading.market.NewsItem;
import com.trading.market.PriceHistory;

/**
 * 市场快照：每个交易周期传给各 Agent 的行情与账户状态。
 */
public class MarketSnapshot {

    private final String symbol;
    private final int tick;
    private final double price;
    private final double marketMood;     // -1..1 新闻情绪
    private final boolean sentimentEnabled;  // 情绪是否参与策略决策（可关闭做对照实验）
    private final boolean fearSizingEnabled;
    // Cohn et al. (2015), p. 876, second part of the induced-fear experiment.
    private static final double HIGH_TO_LOW_FEAR_ALLOCATION = 44.0 / 48.7;
    private final double bestBid;        // 无买单时 NaN
    private final double bestAsk;        // 无卖单时 NaN
    private final double spread;         // 无价差时 NaN
    private final PriceHistory history;
    private final double cash;
    private final int position;
    private final double avgCost;
    private final NewsItem latestNews;

    public MarketSnapshot(String symbol, int tick, double price, double marketMood,
                          double bestBid, double bestAsk, double spread,
                          PriceHistory history, double cash, int position, double avgCost,
                          NewsItem latestNews) {
        this(symbol, tick, price, marketMood, true, bestBid, bestAsk, spread,
                history, cash, position, avgCost, latestNews);
    }

    public MarketSnapshot(String symbol, int tick, double price, double marketMood,
                          boolean sentimentEnabled,
                          double bestBid, double bestAsk, double spread,
                          PriceHistory history, double cash, int position, double avgCost,
                          NewsItem latestNews) {
        this(symbol, tick, price, marketMood, sentimentEnabled, true, bestBid, bestAsk, spread,
                history, cash, position, avgCost, latestNews);
    }

    public MarketSnapshot(String symbol, int tick, double price, double marketMood,
                          boolean sentimentEnabled, boolean fearSizingEnabled,
                          double bestBid, double bestAsk, double spread,
                          PriceHistory history, double cash, int position, double avgCost,
                          NewsItem latestNews) {
        this.fearSizingEnabled = fearSizingEnabled;
        this.symbol = symbol;
        this.tick = tick;
        this.price = price;
        this.marketMood = marketMood;
        this.sentimentEnabled = sentimentEnabled;
        this.bestBid = bestBid;
        this.bestAsk = bestAsk;
        this.spread = spread;
        this.history = history;
        this.cash = cash;
        this.position = position;
        this.avgCost = avgCost;
        this.latestNews = latestNews;
    }

    public String getSymbol() {
        return symbol;
    }

    public int getTick() {
        return tick;
    }

    public double getPrice() {
        return price;
    }

    public double getMarketMood() {
        return marketMood;
    }

    /**
     * 供策略使用的情绪信号 [-1,1]。
     *
     * <p>与 {@link #getMarketMood()} 的区别：当实验关闭「情绪影响策略」时返回 0，
     * 使所有策略自动退化为纯技术面版本，无需在每个 Agent 里写开关判断。
     * 因此关闭情绪即可得到一个干净的对照组（原本只有 Bull/Bear 受情绪影响，
     * 其余三个策略完全不看新闻，README 的「情绪影响 Agent 决策」并不成立）。
     */
    public double getSentimentBias() {
        return sentimentEnabled ? marketMood : 0.0;
    }

    /** 负面新闻情绪是恐惧的代理量。线性插值是仿真假设，见 README-behavior.md。 */
    public double buyBudgetFactor() {
        double fear = Math.clamp(-getSentimentBias(), 0.0, 1.0);
        return fearSizingEnabled ? 1.0 - fear * (1.0 - HIGH_TO_LOW_FEAR_ALLOCATION) : 1.0;
    }

    /** 按实际委托价计算整股买量，受单票仓位上限和现金留存比例约束。 */
    public int sizedLimitBuy(double limitPrice, double orderFraction,
                             double positionLimit, double cashReserve) {
        double positionValue = position * price;
        double equity = cash + positionValue;
        double budget = equity * orderFraction * buyBudgetFactor();
        double available = Math.min(equity * positionLimit - positionValue, cash - equity * cashReserve);
        return (int) Math.max(0, Math.min(budget, available) / limitPrice);
    }

    /** 策略是否应参考最新新闻（与 getSentimentBias 同步开关） */
    public NewsItem getSentimentNews() {
        return sentimentEnabled ? latestNews : null;
    }

    public double getBestBid() {
        return bestBid;
    }

    public double getBestAsk() {
        return bestAsk;
    }

    public boolean hasBid() {
        return !Double.isNaN(bestBid);
    }

    public boolean hasAsk() {
        return !Double.isNaN(bestAsk);
    }

    public double getSpread() {
        return spread;
    }

    public PriceHistory getHistory() {
        return history;
    }

    public double getCash() {
        return cash;
    }

    public int getPosition() {
        return position;
    }

    public double getAvgCost() {
        return avgCost;
    }

    public NewsItem getLatestNews() {
        return latestNews;
    }

}
