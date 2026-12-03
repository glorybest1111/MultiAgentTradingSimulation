package com.trading.behavior;

import com.trading.agent.MarketSnapshot;
import com.trading.agent.PersonalityUtils;
import com.trading.agent.TraderAgent;
import com.trading.agent.TradingApi;
import com.trading.market.NewsItem;
import com.trading.market.PriceHistory;
import com.trading.model.Action;
import com.trading.model.Decision;
import com.trading.model.Order;
import com.trading.model.OrderType;
import com.trading.model.Side;
import com.trading.model.Trade;

import java.util.List;
import java.util.Random;

/**
 * 完全由 {@link BehaviorProfile} 驱动的交易者。
 *
 * <p>与现有 ConservativeAgent / AggressiveAgent / PreferenceAgent / MomentumTrader
 * 等共用市场和买入预算规则。四类画像通过
 * {@link BehaviorProfile.Archetype} 在关键决策点差异化分派：
 *
 * <table>
 *   <tr><th>Archetype</th><th>硬负面处置</th><th>卖盈</th><th>扛亏</th><th>摊平</th><th>换手</th></tr>
 *   <tr><td>OVERCONFIDENT</td><td>减半仓</td><td>早（4%）</td><td>强</td><td>是</td><td>高</td></tr>
 *   <tr><td>LOSS_AVERSE</td><td>扛单不动</td><td>早（10%）</td><td>极强</td><td>否</td><td>极低</td></tr>
 *   <tr><td>GAMBLER</td><td>反手加仓</td><td>早（5%）</td><td>中</td><td>是</td><td>中高</td></tr>
 *   <tr><td>CONTRARIAN</td><td>立即清仓</td><td>晚（15%）</td><td>弱</td><td>否</td><td>低</td></tr>
 * </table>
 *
 * <p>本类<b>只依赖 MarketSnapshot + TradingApi</b>，不依赖 SessionMarket，
 * 因此可在命令行 / GUI / 平行实验入口任何场景直接构造。
 * 昨开价锚定用首期价格近似；放量信号不用（以价格信号为主）。
 */
public final class BehaviorDrivenAgent implements TraderAgent {

    private final String name;
    private final BehaviorProfile profile;
    private final Random rng;

    // ---- 状态（全部来自 MarketSnapshot，本类不自记账本） ----
    private double firstSeenPrice = Double.NaN;
    private Order stopOrder;
    private NewsItem lastNewsSeen;
    private double lastFair = Double.NaN;
    private double tradedNotional = 0.0;
    private int ticksSeen = 0;

    public BehaviorDrivenAgent(String name, BehaviorProfile profile) {
        this(name, profile, 0x9E3779B97F4A7C15L ^ name.hashCode());
    }

    public BehaviorDrivenAgent(String name, BehaviorProfile profile, long rngSeed) {
        this.name = name;
        this.profile = profile;
        this.rng = new Random(rngSeed);
    }

    @Override public String getName() { return name; }
    public BehaviorProfile getProfile() { return profile; }
    public double getTradedNotional() { return tradedNotional; }

    @Override
    public void onFill(Trade trade) {
        tradedNotional += trade.getQuantity() * trade.getPrice();
    }

    @Override
    public void reset() {
        firstSeenPrice = Double.NaN;
        stopOrder = null;
        lastNewsSeen = null;
        lastFair = Double.NaN;
        tradedNotional = 0;
        ticksSeen = 0;
    }

    @Override
    public Decision onTick(MarketSnapshot s, TradingApi api) {
        ticksSeen++;
        if (Double.isNaN(firstSeenPrice)) firstSeenPrice = s.getPrice();

        // 撤销自己的旧挂单（止损单单独跟踪）
        for (Order order : api.openOrders()) {
            if (!order.equals(stopOrder)) api.cancelOrder(order);
        }

        double price = s.getPrice();
        double equity = s.getCash() + s.getPosition() * price;
        PriceHistory history = s.getHistory();
        double gapPct = (price - firstSeenPrice) / firstSeenPrice;
        double rsi = PersonalityUtils.rsi(history, 14);
        double momentum = history.momentum(10);
        if (Double.isNaN(momentum)) momentum = 0;

        NewsItem news = s.getSentimentNews();
        PersonalityUtils.NewsClass newsClass = PersonalityUtils.classify(news);
        boolean freshNews = news != null && news != lastNewsSeen;
        if (freshNews) lastNewsSeen = news;

        // ========================================================
        // 规则 1：硬负面新闻按画像差异化处置（决策质量的关键分水岭）
        // ========================================================
        if (newsClass == PersonalityUtils.NewsClass.HARD_NEGATIVE
                && freshNews && s.getPosition() > 0) {
            Decision d = reactToHardNegative(s, api, price);
            if (d != null) return d;
        }

        // ========================================================
        // 规则 2：处置效应（盈利了结 / 亏损扛单）
        // ========================================================
        if (s.getPosition() > 0 && s.getAvgCost() > 0) {
            double unrealized = (price - s.getAvgCost()) / s.getAvgCost();

            // 卖盈：处置效应越强，越早离场
            double gainThreshold = profile.realizeGainThreshold
                    * (1.0 - 0.4 * profile.dispositionStrength);
            if (unrealized >= gainThreshold) {
                Decision d = sellAll(s, api, price, 0.80, String.format(
                        "take-gain %.2f%% >= %.2f%% (disposition=%.2f, archetype=%s)",
                        unrealized * 100, gainThreshold * 100,
                        profile.dispositionStrength, profile.archetype));
                if (d != null) return d;
            }

            // 扛亏：亏损超过"正常止损 × (1 + reluctance)"才离场
            double stopLevel = -0.10 * (1.0 + profile.realizeLossReluctance);
            if (unrealized < stopLevel) {
                Decision d = sellAll(s, api, price, 0.75, String.format(
                        "loss-stop at %.2f%% < %.2f%% (reluctance=%.2f, archetype=%s)",
                        unrealized * 100, stopLevel * 100,
                        profile.realizeLossReluctance, profile.archetype));
                if (d != null) return d;
            }
        }

        // ========================================================
        // 规则 3：信号合成（新闻 × 方向偏置 + 动量 × 均值回归锚）
        // ========================================================
        double newsSignal = computeNewsSignal(newsClass, freshNews);
        double priceSignal = computePriceSignal(momentum, gapPct, rsi);
        double combinedSignal = newsSignal + priceSignal;

        // 换手率闸门：已成交额不得超过月目标 × 周期完成度
        double budgetFraction = ticksSeen / (double) Math.max(1, profile.ticksPerMonth);
        double targetNotional = equity * profile.monthlyTurnoverTarget * budgetFraction;
        boolean turnoverAllowed = tradedNotional < targetNotional;

        // ========================================================
        // 规则 4：入场（0 仓 → 试仓；已有仓 → 满足条件加仓）
        // ========================================================
        double buyPrice = PersonalityUtils.round2(price * 1.004);
        if (s.getPosition() == 0) {
            boolean confirmed = priceConfirmed(history, profile.entryConfirmationBars);
            if (combinedSignal > 0.002 && confirmed && turnoverAllowed
                    && s.getCash() > price * 2) {
                int qty = sizeEntry(s, buyPrice, 0.5);
                if (qty > 0) {
                    Decision d = buyWithStop(s, api, price, qty, Math.min(1.0, 0.5 + Math.abs(combinedSignal) * 100),
                            String.format("entry: newsSignal=%+.4f priceSignal=%+.4f combined=%+.4f confirm=%d bars",
                                    newsSignal, priceSignal, combinedSignal, profile.entryConfirmationBars));
                    if (d != null) return d;
                }
            }
        } else if (combinedSignal > 0.003 && turnoverAllowed && s.getAvgCost() > 0
                && price > s.getAvgCost() && s.getCash() > price * 2) {
            int qty = sizeEntry(s, buyPrice, 0.3);
            if (qty > 0) {
                Decision d = buyWithStop(s, api, price, qty, 0.70, String.format(
                        "add-on: price above avg cost, combinedSignal=%+.4f", combinedSignal));
                if (d != null) return d;
            }
        }

        // ========================================================
        // 规则 5：亏损摊平（仅 OVERCONFIDENT / GAMBLER）
        // ========================================================
        if (profile.downsideAveraging && s.getPosition() > 0
                && s.getAvgCost() > 0 && price < s.getAvgCost()
                && s.getCash() > price * 2) {
            double lossPct = (s.getAvgCost() - price) / s.getAvgCost();
            // 只在"浅套"区间摊平（5% ~ 15%），深套不再加
            if (lossPct > 0.05 && lossPct < 0.15) {
                int qty = sizeEntry(s, buyPrice, 0.3);
                if (qty > 0) {
                    Decision d = buyWithStop(s, api, price, qty, 0.55, String.format(
                            "downside averaging: lossPct=%.2f%% (archetype=%s, lotteryPref=%.2f)",
                            lossPct * 100, profile.archetype, profile.lotteryPreference));
                    if (d != null) return d;
                }
            }
        }

        // ========================================================
        // 规则 6：信号转负 → 减仓
        // ========================================================
        if (s.getPosition() > 0 && combinedSignal < -0.004) {
            int qty = Math.max(1, Math.min(s.getPosition(), (int) (equity * 0.04 / price)));
            api.placeOrder(new Order(s.getSymbol(), Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), qty, name));
            return Decision.trade(name, Action.SELL, qty, 0.65, String.format(
                    "trim: combinedSignal=%+.4f < -0.004", combinedSignal));
        }

        // ========================================================
        // 规则 7：双边磋商报价（按画像决定价差与偏斜）
        // ========================================================
        refreshQuotes(s, api, combinedSignal, price);
        return Decision.hold(name, String.format(
                "quoting | archetype=%s | combinedSignal=%+.4f | turnover %.0f/%.0f | stop=%s",
                profile.archetype, combinedSignal, tradedNotional, targetNotional,
                stopOrder != null ? "on" : "off"));
    }

    // ==================== 分派：硬负面处置 ====================
    private Decision reactToHardNegative(MarketSnapshot s, TradingApi api, double price) {
        int pos = s.getPosition();
        switch (profile.archetype) {
            case LOSS_AVERSE: {
                // 扛单不动，交由后续处置效应逻辑决定何时被迫离场
                return null;
            }
            case OVERCONFIDENT: {
                int half = Math.max(1, pos / 2);
                api.placeOrder(new Order(s.getSymbol(), Side.SELL, OrderType.LIMIT,
                        PersonalityUtils.round2(price * 0.996), half, name));
                return Decision.trade(name, Action.SELL, half, 0.85,
                        "hard-negative → halve position (overconfident still disbelieves the news)");
            }
            case GAMBLER: {
                // 反手加仓，赌反弹
                double buyPrice = PersonalityUtils.round2(price * 1.004);
                int qty = s.sizedLimitBuy(buyPrice, 0.03, profile.maxSinglePositionPct, profile.minCashBufferPct);
                if (qty <= 0) return null;
                api.placeOrder(new Order(s.getSymbol(), Side.BUY, OrderType.LIMIT,
                        buyPrice, qty, name));
                return Decision.trade(name, Action.BUY, qty, 0.50,
                        "hard-negative → averaging down (gambler bets on rebound, high lottery preference)");
            }
            case CONTRARIAN:
            default: {
                Decision d = sellAll(s, api, price, 0.95,
                        "hard-negative → immediate full liquidation (informed contrarian cuts losses)");
                return d;
            }
        }
    }

    // ==================== 信号合成 ====================
    private double computeNewsSignal(PersonalityUtils.NewsClass newsClass, boolean freshNews) {
        if (!freshNews) return 0.0;
        double base;
        switch (newsClass) {
            case POSITIVE:      base = 0.004; break;
            case RUMOR:         base = 0.001; break;
            case SOFT_NEGATIVE: base = -0.003; break;
            case HARD_NEGATIVE: base = -0.008; break;
            default:            base = 0.0;
        }
        // 敏感性 × 方向偏置：CONTRARIAN 会得到负值（逆向解读），
        // OVERCONFIDENT 对利空近似钝感（0.25 × 0.3 = 0.075），
        // GAMBLER 对利好过度外推（0.6 × 0.6 = 0.36）
        return base * profile.newsSensitivity * profile.newsDirectionBias;
    }

    private double computePriceSignal(double momentum, double gapPct, double rsi) {
        // 动量项：与原策略一致，限于 ±0.4% 日内级别
        double signal = PersonalityUtils.clamp(momentum * 8, -0.004, 0.004);
        // 首期价格锚定：防止棘轮漂移
        signal -= gapPct * 0.08;
        if (!Double.isNaN(rsi)) {
            if (rsi > 70) signal -= 0.001;
            if (rsi < 30) signal += 0.001;
        }
        return signal;
    }

    private boolean priceConfirmed(PriceHistory history, int need) {
        if (need <= 0) return true;
        if (history.size() < need + 1) return false;
        List<Double> recent = history.recent(need + 1);
        if (recent.size() < need + 1) return false;
        return recent.get(recent.size() - 1) > recent.get(0);
    }

    // ==================== 下单辅助 ====================
    private int sizeEntry(MarketSnapshot s, double buyPrice, double fractionOfCap) {
        return s.sizedLimitBuy(buyPrice, profile.maxSinglePositionPct * fractionOfCap,
                profile.maxSinglePositionPct, profile.minCashBufferPct);
    }

    private Decision sellAll(MarketSnapshot s, TradingApi api, double price,
                             double confidence, String reason) {
        int qty = s.getPosition();
        if (qty <= 0) return null;
        api.placeOrder(new Order(s.getSymbol(), Side.SELL, OrderType.LIMIT,
                PersonalityUtils.round2(price * 0.996), qty, name));
        if (stopOrder != null) {
            api.cancelOrder(stopOrder);
            stopOrder = null;
        }
        return Decision.trade(name, Action.SELL, qty, confidence, reason);
    }

    private Decision buyWithStop(MarketSnapshot s, TradingApi api, double price, int qty,
                                 double confidence, String reason) {
        if (qty <= 0) return null;
        double buyPrice = PersonalityUtils.round2(price * 1.004);
        api.placeOrder(new Order(s.getSymbol(), Side.BUY, OrderType.LIMIT, buyPrice, qty, name));
        if (stopOrder != null) api.cancelOrder(stopOrder);
        double trigger = PersonalityUtils.round2(buyPrice * (1 - 0.10));
        stopOrder = api.placeOrder(Order.stop(s.getSymbol(), Side.SELL, trigger,
                Math.max(1, s.getPosition() + qty), name));
        return Decision.trade(name, Action.BUY, qty, confidence,
                reason + String.format(" | stop=%.2f (-10%%)", trigger));
    }

    private void refreshQuotes(MarketSnapshot s, TradingApi api,
                               double combinedSignal, double price) {
        // 报价中枢：公允价按信号做温和偏移，短 EMA 平滑
        double fairValue = price * (1 + combinedSignal * 0.5);
        lastFair = Double.isNaN(lastFair) ? fairValue : lastFair * 0.7 + fairValue * 0.3;
        lastFair *= 1 + rng.nextGaussian() * 0.0001;

        // 价差按画像：损失厌恶最宽（保护自己），信息处理型最窄（有信心）
        double halfSpreadPct = 0.0020 + profile.lossAversionLambda * 0.0004;
        double bidPrice = PersonalityUtils.round2(lastFair - price * halfSpreadPct);
        double askPrice = PersonalityUtils.round2(lastFair + price * halfSpreadPct * 1.2);

        double equity = s.getCash() + s.getPosition() * price;
        int bidQty = s.sizedLimitBuy(bidPrice, 0.05, profile.maxSinglePositionPct, profile.minCashBufferPct);
        if (bidQty > 0) {
            api.placeOrder(new Order(s.getSymbol(), Side.BUY, OrderType.LIMIT,
                    bidPrice, bidQty, name));
        }
        int askQty = Math.min((int) (equity * 0.05 / askPrice), s.getPosition());
        if (askQty > 0) {
            api.placeOrder(new Order(s.getSymbol(), Side.SELL, OrderType.LIMIT,
                    askPrice, askQty, name));
        }
    }
}