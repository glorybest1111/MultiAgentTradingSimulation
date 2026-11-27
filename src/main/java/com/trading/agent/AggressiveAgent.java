package com.trading.agent;

import com.trading.market.NewsItem;
import com.trading.market.PriceHistory;
import com.trading.market.SessionMarket;
import com.trading.model.Action;
import com.trading.model.Decision;
import com.trading.model.Order;
import com.trading.model.OrderType;
import com.trading.model.Side;

import java.util.Random;

/**
 * 激进派股票交易 AI：在严格控制单笔损失的前提下，捕捉新闻驱动的短期动量机会。
 *
 * <p>交易规则（严格按产品需求）：
 * <ol>
 *   <li>对政策、订单、并购、技术突破、财报超预期等新闻快速反应；
 *       单一可信来源可小仓试错，官方公告可加仓</li>
 *   <li>偏好放量突破：成交量大于 2 倍均量、突破 20 日高点或关键压力位时追入；
 *       不买已充分发酵的旧闻</li>
 *   <li>单笔试仓 5%-10%，确认后单票不超过 25%，现金不低于 5%</li>
 *   <li>止损 -8% 至 -12% 或 2 倍 ATR；3-5 个交易日不按预期走则时间止损</li>
 *   <li>重大负面新闻直接清仓，不摊平；只有明确跌停打开+放量+板块回流才允许
 *       ≤3% 日内反弹仓，收盘前平掉</li>
 *   <li>新闻与 K 线冲突时，允许新闻优先，但必须同时给出止损和证伪条件</li>
 * </ol>
 *
 * <p>磋商报价风格（动量放大）：贴着盘口（±0.08%）随动量上下摆动，上行时买单
 * 追进打穿卖方报价、下行时卖单压出打穿买方报价，是市场里最主要的成交来源。
 * 口径说明：「20 日高点」取最近 20 期高点；ATR 用最近 20 期收益率标准差近似；
 * 「3-5 个交易日」按 4 个仿真分钟（240 期）近似；「跌停打开」按较昨开下跌 ≥8% 近似。
 * reason 按需求输出：决策、目标仓位、置信度、触发条件、止损、证伪条件。
 */
public class AggressiveAgent implements TraderAgent {

    private static final double TRIAL_PCT = 0.07;         // 单笔试仓 7%（规则区间 5%-10%）
    private static final double ADD_PCT = 0.05;           // 确认加仓单笔 5%
    private static final double MAX_POSITION_PCT = 0.25;  // 单票 ≤25%
    private static final double TIME_STOP_TICKS = 240;    // 4 仿真分钟不按预期走 → 时间止损
    private static final double REBOUND_PCT = 0.03;       // 日内反弹仓 ≤3%
    private static final int REBOUND_TICKS = 60;          // 反弹仓 60 期（1 分钟）内平掉
    private static final int CLEAR_QUEUE_TICKS = 60;      // 清仓挂单排队上限：60 期（1 分钟）仍无对手盘则撤单恢复报价（跌停封死卖不出的市场事实）

    private final String symbol;
    private final String name;
    private final SessionMarket market;
    private final Random rng;

    private Order stopOrder;
    private NewsItem lastNewsSeen;
    private double lastFair = Double.NaN;
    private int entryTick = -1;
    private double entryPrice = Double.NaN;
    private int reboundTick = -1;
    private int reboundQty = 0;
    private boolean hardNewsClearPending = false;
    private int clearQueuedSince = -1;

    public AggressiveAgent(String symbol, SessionMarket market) {
        this(symbol, market, "激进派", 43L);
    }

    /**
     * v2.6：同名性格多席位构造（如 激进派1/激进派2/激进派3）。
     * 同一性格的多个席位使用独立随机数流，避免三个席位动作完全同步。
     */
    public AggressiveAgent(String symbol, SessionMarket market, String namePrefix, long rngSeed) {
        this.symbol = symbol;
        this.name = namePrefix + "-" + symbol;
        this.market = market;
        this.rng = new Random(rngSeed);
    }

    /** v2.2 市场重置：清空止损单、持仓记忆、反弹仓与硬负面清仓待办，以干净状态重新开始 */
    @Override
    public void reset() {
        stopOrder = null;
        lastNewsSeen = null;
        lastFair = Double.NaN;
        entryTick = -1;
        entryPrice = Double.NaN;
        reboundTick = -1;
        reboundQty = 0;
        hardNewsClearPending = false;
        clearQueuedSince = -1;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public Decision onTick(MarketSnapshot s, TradingApi api) {
        // 先撤掉自己的旧挂单，防止与自己上一期的报价自成交；止损单单独跟踪
        for (Order order : api.openOrders()) {
            api.cancelOrder(order);
        }

        double price = s.getPrice();
        double equity = s.getCash() + s.getPosition() * price;
        PriceHistory history = s.getHistory();
        double seed = market.seed(symbol);
        double gapPct = (price - seed) / seed;
        double notionalNow = market.notionalThisMinute(symbol);
        double avgNotional = market.avgNotional(symbol, 20);
        boolean volumeSurge = PersonalityUtils.volumeSurge(notionalNow, avgNotional);
        boolean breakout = PersonalityUtils.breakout(history, 20);
        double rsi = PersonalityUtils.rsi(history, 14);

        NewsItem news = s.getSentimentNews();
        PersonalityUtils.NewsClass newsClass = PersonalityUtils.classify(news);
        boolean freshNews = news != null && news != lastNewsSeen;
        if (freshNews) {
            lastNewsSeen = news;
        }

        // ---- 规则 5：重大负面新闻直接清仓，不摊平（持续卖压直到清完） ----
        if (newsClass == PersonalityUtils.NewsClass.HARD_NEGATIVE && freshNews) {
            hardNewsClearPending = true;
            clearQueuedSince = s.getTick();
        }
        if (hardNewsClearPending && s.getPosition() > 0) {
            // 跌停封死排队上限：60 期（1 分钟）仍无对手盘 → 撤单恢复报价
            // （真实市场里跌停封死卖不出去，排队到收盘未成交即作罢）
            if (s.getTick() - clearQueuedSince > CLEAR_QUEUE_TICKS) {
                hardNewsClearPending = false;
                clearQueuedSince = -1;
            } else {
                api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                        PersonalityUtils.round2(price * 0.996), s.getPosition(), name));
                if (s.getPosition() == 0) {
                    hardNewsClearPending = false;
                    clearQueuedSince = -1;
                }
                return Decision.trade(name, Action.SELL, s.getPosition(), 0.95,
                        "决策=清仓 | 目标仓位=0 | 置信度=0.95 | 触发条件=重大负面新闻（不摊平） | "
                                + "止损=立即执行，逐期打穿买盘直到清完 | 证伪条件=官方辟谣且情绪转正后再评估");
            }
        }
        hardNewsClearPending = false;
        clearQueuedSince = -1;

        // ---- 规则 4：时间止损（3-5 个交易日不按预期走） ----
        if (s.getPosition() > 0 && entryTick >= 0 && entryPrice > 0
                && s.getTick() - entryTick > TIME_STOP_TICKS
                && price < entryPrice * 1.008) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), s.getPosition(), name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
                stopOrder = null;
            }
            entryTick = -1;
            return Decision.trade(name, Action.SELL, s.getPosition(), 0.80,
                    String.format("决策=时间止损离场 | 目标仓位=0 | 置信度=0.80 | "
                                    + "触发条件=持仓 %d 期未按预期上涨（现价 %.2f < 入场 %.2f×1.008） | "
                                    + "止损=规则4时间止损 | 证伪条件=离场后重新放量突破再入场",
                            s.getTick() - entryTick, price, entryPrice));
        }

        // ---- 规则 5（续）：跌停打开反弹仓，收盘前平掉 ----
        if (reboundTick >= 0 && s.getTick() - reboundTick > REBOUND_TICKS) {
            int qty = Math.min(s.getPosition(), reboundQty);
            if (qty > 0) {
                api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                        PersonalityUtils.round2(price * 0.996), qty, name));
            }
            reboundTick = -1;
            reboundQty = 0;
            return Decision.trade(name, Action.SELL, qty, 0.9,
                    "决策=平掉日内反弹仓 | 目标仓位=反弹仓清零 | 置信度=0.90 | "
                            + "触发条件=规则5：收盘前（60期）平掉 | 止损=已离场 | 证伪条件=次日放量延续再按突破规则入场");
        }

        // ---- 公允价：动量放大 + 新闻优先（规则 6，附带止损与证伪） ----
        double momentum = history.momentum(10);
        // 昨开价回归锚（gapPct×0.08）：偏离昨开 +5% 附近动量多头归零，+10% 起减仓，
        // 防止磋商价随成交价棘轮式漂移（动量项只负责日内级别的小摆动）
        double signal = PersonalityUtils.clamp(Double.isNaN(momentum) ? 0 : momentum * 8,
                -0.004, 0.004) - gapPct * 0.08;
        if (freshNews) {
            switch (newsClass) {
                case POSITIVE -> signal += 0.004;   // 规则 1：利好快速反应
                case RUMOR -> signal += 0.001;      // 单一来源：只做小仓试错
                case SOFT_NEGATIVE -> signal -= 0.003;
                case HARD_NEGATIVE -> signal -= 0.008;
                default -> { }
            }
        }
        double fairValue = price * (1 + signal);
        lastFair = Double.isNaN(lastFair) ? fairValue : lastFair * 0.65 + fairValue * 0.35;
        lastFair *= 1 + rng.nextGaussian() * 0.0002;

        double positionValue = s.getPosition() * price;
        boolean cashOk = s.getCash() > price;
        double atrPct = history.volatility(20);
        double stopDist = Math.max(0.10, Double.isNaN(atrPct) ? 0.10 : 2 * atrPct);

        // ---- 规则 1/2/3：试仓（5%-10%），确认后加仓至 ≤25% ----
        boolean entryTrigger = (breakout && volumeSurge)
                || (freshNews && newsClass == PersonalityUtils.NewsClass.POSITIVE)
                || (!Double.isNaN(rsi) && rsi < 30 && s.getMarketMood() > -0.3);
        if (s.getPosition() == 0 && entryTrigger && cashOk) {
            int byValue = (int) (equity * TRIAL_PCT / price);
            int byCashFloor = (int) ((s.getCash() - 0.05 * equity) / price);  // 现金≥5%
            int quantity = Math.max(1, Math.min(Math.min(byValue,
                    (int) (s.getCash() / price)), byCashFloor));
            double buyPrice = PersonalityUtils.round2(price * 1.004);   // 限价打穿卖盘，不落虚拟流动性
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, buyPrice, quantity, name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
            }
            double trigger = PersonalityUtils.round2(buyPrice * (1 - stopDist));
            stopOrder = api.placeOrder(Order.stop(symbol, Side.SELL, trigger,
                    Math.max(1, s.getPosition() + quantity), name));
            entryTick = s.getTick();
            entryPrice = buyPrice;
            double confidence = PersonalityUtils.clamp(0.6 + Math.abs(signal) * 60, 0.4, 0.9);
            return Decision.trade(name, Action.BUY, quantity, confidence,
                    String.format("决策=试仓买入 | 目标仓位=≤25%% | 置信度=%.2f | "
                                    + "触发条件=%s%s（动量 %+.2f%%） | 止损=-%.0f%%（%.2f） | "
                                    + "证伪条件=量能萎缩至1×均量或回补突破位即离场",
                            confidence,
                            breakout && volumeSurge ? "放量突破20期高点" : "利好新闻",
                            freshNews && newsClass == PersonalityUtils.NewsClass.POSITIVE ? "+官方公告" : "",
                            momentum * 100, stopDist * 100, trigger));
        } else if (s.getPosition() > 0 && entryPrice > 0 && cashOk
                && positionValue < equity * MAX_POSITION_PCT
                && price > entryPrice * 1.005 && momentum > 0
                && s.getAvgCost() > 0 && price > s.getAvgCost()) {
            // 确认加仓（不摊平：现价必须高于成本）
            int byValue = (int) (equity * ADD_PCT / price);
            int byCap = (int) ((equity * MAX_POSITION_PCT - positionValue) / price);
            int byCashFloor = (int) ((s.getCash() - 0.05 * equity) / price);
            int quantity = Math.max(1, Math.min(Math.min(Math.min(byValue, byCap),
                    (int) (s.getCash() / price)), byCashFloor));
            double buyPrice = PersonalityUtils.round2(price * 1.002);
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, buyPrice, quantity, name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
            }
            double trigger = PersonalityUtils.round2(buyPrice * (1 - stopDist));
            stopOrder = api.placeOrder(Order.stop(symbol, Side.SELL, trigger,
                    Math.max(1, s.getPosition() + quantity), name));
            entryTick = s.getTick();
            return Decision.trade(name, Action.BUY, quantity, 0.75,
                    String.format("决策=确认加仓 | 目标仓位=≤25%% | 置信度=0.75 | "
                                    + "触发条件=现价高于入场 0.5%% 且动量延续（%+.2f%%） | 止损=-%.0f%%（%.2f） | "
                                    + "证伪条件=价格回落至入场价即停止加仓并触发止损",
                            momentum * 100, stopDist * 100, trigger));
        } else if (s.getPosition() > 0 && signal < -0.004) {
            // 动量转弱 → 减仓（限价压穿买盘，避免落入虚拟流动性）
            int byValue = Math.max(1, (int) (equity * 0.04 / price));
            int quantity = Math.min(s.getPosition(), byValue);
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), quantity, name));
            return Decision.trade(name, Action.SELL, quantity, 0.7,
                    String.format("决策=减仓 | 目标仓位=≤25%% | 置信度=0.70 | "
                                    + "触发条件=动量转弱（信号 %.4f < -0.004） | 止损=剩余仓止损单 %s | "
                                    + "证伪条件=信号转正且放量再确认则回补",
                            signal, stopOrder != null ? "挂出" : "无"));
        }

        // ---- 规则 5（续）：跌停打开+放量+板块回流 → ≤3% 日内反弹仓 ----
        if (s.getPosition() == 0 && reboundTick < 0 && gapPct <= -0.08
                && volumeSurge && s.getMarketMood() > -0.1) {
            int quantity = Math.max(1, Math.min((int) (equity * REBOUND_PCT / price),
                    (int) (s.getCash() / price)));
            double buyPrice = PersonalityUtils.round2(price * 1.002);
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, buyPrice, quantity, name));
            reboundTick = s.getTick();
            reboundQty = quantity;
            return Decision.trade(name, Action.BUY, quantity, 0.6,
                    String.format("决策=日内反弹仓 | 目标仓位=≤3%% | 置信度=0.60 | "
                                    + "触发条件=跌停打开（较昨开 %.1f%%）+放量+情绪回流 | "
                                    + "止损=收盘前（60期）无条件平掉 | 证伪条件=再度封跌停立即止损",
                            gapPct * 100));
        }

        // ---- 每期磋商报价：贴盘口（±0.08%），试仓 5%-10% 规模 ----
        refreshQuotes(s, api, lastFair);

        return Decision.hold(name, String.format(
                "决策=观望（贴盘口报价） | 目标仓位=≤25%% | 置信度=%.2f | "
                        + "触发条件=动量 %+.2f%%，放量 %s，突破 %s | 止损=-%.0f%% 或 2×ATR | "
                        + "证伪条件=量能萎缩或旧闻不追",
                PersonalityUtils.clamp(0.5 + Math.abs(signal) * 60, 0.3, 0.7),
                momentum * 100, volumeSurge ? "是" : "否", breakout ? "是" : "否",
                stopDist * 100));
    }

    /** 双边限价报价：贴盘口（±0.08%），试仓规模 5%-10% */
    private void refreshQuotes(MarketSnapshot s, TradingApi api, double fairValue) {
        double price = s.getPrice();
        double bidPrice = PersonalityUtils.round2(fairValue - price * 0.0008);
        double askPrice = PersonalityUtils.round2(fairValue + price * 0.0008);
        double equity = s.getCash() + s.getPosition() * price;
        double positionValue = s.getPosition() * price;
        // 报价也是真实挂单：买单受「单票≤25%」「现金≥5%」双约束，卖单以持仓为限
        int bidQty = Math.min((int) (equity * TRIAL_PCT / bidPrice),
                (int) (s.getCash() / bidPrice));
        bidQty = Math.min(bidQty, (int) ((equity * MAX_POSITION_PCT - positionValue) / bidPrice));
        bidQty = Math.min(bidQty, (int) ((s.getCash() - 0.05 * equity) / bidPrice));
        if (bidQty > 0) {
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, bidPrice, bidQty, name));
        }
        int askQty = Math.min((int) (equity * TRIAL_PCT / askPrice), s.getPosition());
        if (askQty > 0) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT, askPrice, askQty, name));
        }
    }
}
