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
 * 保守派股票交易 AI：首要目标是控制回撤，而不是抓住每一次机会。
 *
 * <p>交易规则（严格按产品需求）：
 * <ol>
 *   <li>只有官方公告、财报、监管文件或多源一致的高可信新闻才能触发交易；传闻默认不交易</li>
 *   <li>正面新闻不得追高；若开盘涨幅超过 5% 或 RSI&gt;75，默认观望</li>
 *   <li>买入必须得到 K 线确认：价格在 20/60 日均线之上，趋势非空头，
 *       成交量温和放大，且以收盘确认突破</li>
 *   <li>重大负面新闻先减半仓，不等 K 线确认；剩余仓位跌破 20 日线清仓</li>
 *   <li>单笔仓位不超过 2%-3%，单票不超过 10%，现金不低于 30%，止损 -3% 至 -5%</li>
 *   <li>新闻与 K 线冲突时，以 K 线确认优先</li>
 * </ol>
 *
 * <p>磋商报价风格（均值回归）：价格高于 20 日线时把报价压得比现价低（等回踩）、
 * RSI 超买或偏离昨开过大时主动调低卖价（愿意止盈），形成市场向上的阻力。
 * 每次决策的 reason 按需求输出：决策、目标仓位、置信度、K线证据、风控条件、证伪条件。
 */
public class ConservativeAgent implements TraderAgent {

    private static final double STOP_PCT = 0.04;         // 止损 -4%（规则区间 -3%~-5%）
    private static final double MAX_POSITION_PCT = 0.10; // 单票 ≤10%
    private static final double PER_ORDER_PCT = 0.03;    // 单笔 ≤3%

    private final String symbol;
    private final String name;
    private final SessionMarket market;
    private final Random rng;

    private Order stopOrder;
    private NewsItem lastNewsSeen;
    private double lastFair = Double.NaN;
    private int addCounter = 0;

    public ConservativeAgent(String symbol, SessionMarket market) {
        this(symbol, market, "保守派", 42L);
    }

    /**
     * v2.6：同名性格多席位构造（如 保守派1/保守派2/保守派3）。
     * 同一性格的多个席位使用独立随机数流，避免三个席位动作完全同步。
     */
    public ConservativeAgent(String symbol, SessionMarket market, String namePrefix, long rngSeed) {
        this.symbol = symbol;
        this.name = namePrefix + "-" + symbol;
        this.market = market;
        this.rng = new Random(rngSeed);
    }

    /** v2.2 市场重置：清空止损单引用、新闻记忆与内部计数，以干净状态重新开始 */
    @Override
    public void reset() {
        stopOrder = null;
        lastNewsSeen = null;
        lastFair = Double.NaN;
        addCounter = 0;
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
        double sma20 = history.sma(20);
        double sma60 = history.sma(60);
        double rsi = PersonalityUtils.rsi(history, 14);
        boolean breakout = PersonalityUtils.breakout(history, 20);
        double seed = market.seed(symbol);
        double gapPct = (price - seed) / seed;
        double notionalNow = market.notionalThisMinute(symbol);
        double avgNotional = market.avgNotional(symbol, 20);
        boolean volumeOk = PersonalityUtils.volumeSurge(notionalNow, avgNotional);

        NewsItem news = s.getSentimentNews();
        PersonalityUtils.NewsClass newsClass = PersonalityUtils.classify(news);
        boolean freshNews = news != null && news != lastNewsSeen;
        if (freshNews) {
            lastNewsSeen = news;
        }

        // ---- 规则 4：重大负面新闻先减半仓（不等 K 线确认） ----
        if (newsClass == PersonalityUtils.NewsClass.HARD_NEGATIVE
                && freshNews && s.getPosition() > 0) {
            int half = Math.max(1, (s.getPosition() + 1) / 2);
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), half, name));
            return Decision.trade(name, Action.SELL, half, 0.95,
                    "决策=减半仓 | 目标仓位=剩余≤5% | 置信度=0.95 | K线证据=不等K线确认（规则4） | "
                            + "风控条件=剩余仓位跌破20日线立即清仓 | 证伪条件=官方辟谣且价格收复20日线");
        }

        // ---- 规则 4（续）：剩余仓位跌破 20 日线清仓 ----
        if (s.getPosition() > 0 && !Double.isNaN(sma20) && price < sma20) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), s.getPosition(), name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
                stopOrder = null;
            }
            return Decision.trade(name, Action.SELL, s.getPosition(), 0.90,
                    String.format("决策=清仓 | 目标仓位=0 | 置信度=0.90 | K线证据=价格 %.2f 跌破20日线 %.2f | "
                                    + "风控条件=现金回笼≥30%%，止损单撤销 | 证伪条件=收复20日线后按K线确认重新评估",
                            price, sma20));
        }

        // ---- 公允价：均值回归（规则 6：新闻与 K 线冲突时以 K 线确认优先） ----
        double signal = -0.00015;                              // 轻微均值回归基线
        if (!Double.isNaN(sma20)) {
            double dev = (price - sma20) / price;              // 偏离 20 日线
            signal -= PersonalityUtils.clamp(dev, 0, 0.01) * 0.3;   // 高于 20 日线：等回踩
            if (dev < 0) {
                signal += Math.min(-dev, 0.01) * 0.2;          // 低于 20 日线：轻微接回
            }
        }
        // 向昨开价回归的锚：防止磋商价随成交价棘轮式漂移（+30%/-60% 级暴涨暴跌）
        double seedPull = (seed - price) / price;
        signal += PersonalityUtils.clamp(seedPull * 0.06, -0.006, 0.006);
        if (newsClass == PersonalityUtils.NewsClass.HARD_NEGATIVE) {
            signal -= 0.004;
        } else if (newsClass == PersonalityUtils.NewsClass.SOFT_NEGATIVE) {
            signal -= 0.001;
        }
        // RUMOR：传闻默认不交易（规则 1），不调整信号
        double fairValue = price * (1 + signal);
        lastFair = Double.isNaN(lastFair) ? fairValue : lastFair * 0.7 + fairValue * 0.3;
        lastFair *= 1 + rng.nextGaussian() * 0.0001;

        // ---- 规则 3/5：K 线确认买入（单笔 2%-3%，单票 ≤10%），限价打穿卖一 ----
        double positionValue = s.getPosition() * price;
        boolean canBuy = s.getCash() > price && positionValue < equity * MAX_POSITION_PCT;
        boolean uptrend = sma20 > sma60;
        boolean confirmed = uptrend && price > sma20
                && (Double.isNaN(rsi) || rsi < 75)
                && breakout && volumeOk
                && newsClass != PersonalityUtils.NewsClass.HARD_NEGATIVE;
        if (confirmed && canBuy) {
            int byValue = (int) (equity * PER_ORDER_PCT / price);
            int byCap = (int) ((equity * MAX_POSITION_PCT - positionValue) / price);
            int byCashFloor = (int) ((s.getCash() - 0.30 * equity) / price);  // 现金≥30%
            int quantity = Math.max(1, Math.min(Math.min(Math.min(byValue, byCap),
                    (int) (s.getCash() / price)), byCashFloor));
            double buyPrice = PersonalityUtils.round2(price * 1.004);
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, buyPrice, quantity, name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
            }
            double trigger = PersonalityUtils.round2(buyPrice * (1 - STOP_PCT));
            stopOrder = api.placeOrder(Order.stop(symbol, Side.SELL, trigger,
                    Math.max(1, s.getPosition() + quantity), name));
            double confidence = PersonalityUtils.clamp(0.55 + (uptrend ? 0.1 : 0) + (volumeOk ? 0.1 : 0), 0.4, 0.85);
            return Decision.trade(name, Action.BUY, quantity, confidence,
                    String.format("决策=买入 | 目标仓位=≤10%% | 置信度=%.2f | "
                                    + "K线证据=MA20>MA60、价上20日线、RSI %s、放量%s、收盘确认突破 | "
                                    + "风控条件=止损 %.2f(-4%%)、破20日线清仓、现金≥30%% | "
                                    + "证伪条件=收盘跌破MA60或RSI>75立即撤销看多",
                            confidence,
                            Double.isNaN(rsi) ? "不足" : String.format("%.0f", rsi),
                            volumeOk ? "是" : "否",
                            trigger));
        }

        // ---- 每期磋商报价：公允价 -0.25% / +0.35%（超买或偏离大时卖价降到 +0.15%） ----
        refreshQuotes(s, api, lastFair, rsi, gapPct);

        return Decision.hold(name, String.format(
                "决策=观望（维持双边报价） | 目标仓位=≤10%% | 置信度=%.2f | "
                        + "K线证据=MA20 %s / MA60 %s，RSI %s，分钟成交额 %.0f（均额 %.0f） | "
                        + "风控条件=止损单%s、现金 %.0f%% | 证伪条件=未获K线确认前不加仓",
                PersonalityUtils.clamp(0.4 + Math.abs(signal) * 40, 0.3, 0.6),
                Double.isNaN(sma20) ? "不足" : String.format("%.2f", sma20),
                Double.isNaN(sma60) ? "不足" : String.format("%.2f", sma60),
                Double.isNaN(rsi) ? "不足" : String.format("%.0f", rsi),
                notionalNow, avgNotional,
                stopOrder != null ? "挂出" : "未挂",
                equity > 0 ? s.getCash() / equity * 100 : 0));
    }

    /** 双边限价报价：买家公允价 -0.25%，卖家公允价 +0.35%（超买/偏离大时 +0.15%） */
    private void refreshQuotes(MarketSnapshot s, TradingApi api, double fairValue,
                               double rsi, double gapPct) {
        double price = s.getPrice();
        boolean eager = (!Double.isNaN(rsi) && rsi > 75) || gapPct > 0.02;
        double bidPrice = PersonalityUtils.round2(fairValue - price * 0.0025);
        double askPrice = PersonalityUtils.round2(fairValue + price * (eager ? 0.0015 : 0.0035));
        double equity = s.getCash() + s.getPosition() * price;
        double positionValue = s.getPosition() * price;
        // 报价也是真实挂单：买单受「单票≤10%」「现金≥30%」双约束，卖单以持仓为限
        int bidQty = Math.min((int) (equity * PER_ORDER_PCT / bidPrice),
                (int) (s.getCash() / bidPrice));
        bidQty = Math.min(bidQty, (int) ((equity * MAX_POSITION_PCT - positionValue) / bidPrice));
        bidQty = Math.min(bidQty, (int) ((s.getCash() - 0.30 * equity) / bidPrice));
        if (bidQty > 0) {
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, bidPrice, bidQty, name));
        }
        int askQty = Math.min((int) (equity * PER_ORDER_PCT / askPrice), s.getPosition());
        if (askQty > 0) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT, askPrice, askQty, name));
        }
    }
}
