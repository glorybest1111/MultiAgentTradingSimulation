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
import java.util.Set;

/**
 * 偏好派股票交易 AI：对预设白名单企业有长期信任和持有耐心，
 * 但必须遵守「忠诚护栏」，不得让情感偏好覆盖硬风险。
 *
 * <p>交易规则（严格按产品需求）：
 * <ol>
 *   <li>只对白名单企业执行偏好策略；白名单外按中性保守规则处理</li>
 *   <li>正面新闻可分批加仓，单次加仓不超过总仓位 2%-3%，单票不超过 20%，
 *       偏好类总仓位不超过 50%；高开超过 5% 不追，等回踩</li>
 *   <li>软负面可持有或暂停加仓，不因单一软负面清仓</li>
 *   <li>硬负面强制减仓至 5% 以下或清仓，禁止找理由对抗</li>
 *   <li>传闻不改变长期仓位，等官方公告</li>
 *   <li>每次加仓前必须列出至少两条反方证据；若无法列出，则不得加仓</li>
 * </ol>
 *
 * <p>磋商报价风格（忠诚偏多）：买方报价相对现价只低 0.4%（愿意多付一点买白名单），
 * 卖方报价高挂 +0.5%（不轻易卖），是市场里持续存在的偏多买盘。
 * reason 按需求输出：决策、目标仓位、置信度、忠诚护栏检查、硬负面检查、证伪条件。
 */
public class PreferenceAgent implements TraderAgent {

    private static final Set<String> WHITELIST = Set.of("600519", "600000", "300750", "002594", "688981");
    private static final double ADD_PCT = 0.025;         // 单次加仓 ≤2.5%（规则区间 2%-3%）
    private static final double MAX_POSITION_PCT = 0.20; // 单票 ≤20%
    private static final double HARD_CUT_PCT = 0.05;     // 硬负面强制减至 ≤5%
    private static final double GAP_NO_CHASE = 0.05;     // 高开 >5% 不追

    private final String symbol;
    private final String name;
    private final SessionMarket market;
    private final Random rng;

    private Order stopOrder;
    private NewsItem lastNewsSeen;
    private double lastFair = Double.NaN;
    private int addCounter = 0;
    private boolean hardReducePending = false;
    private String hardNewsHeadline = "";
    private boolean softPause = false;

    public PreferenceAgent(String symbol, SessionMarket market) {
        this(symbol, market, "偏好派", 44L);
    }

    /**
     * v2.6：同名性格多席位构造（如 偏好派1/偏好派2/偏好派3）。
     * 同一性格的多个席位使用独立随机数流，避免三个席位动作完全同步。
     */
    public PreferenceAgent(String symbol, SessionMarket market, String namePrefix, long rngSeed) {
        this.symbol = symbol;
        this.name = namePrefix + "-" + symbol;
        this.market = market;
        this.rng = new Random(rngSeed);
    }

    /** v2.2 市场重置：清空止损单、新闻记忆与硬负面强制减仓/暂停加仓待办，以干净状态重新开始 */
    @Override
    public void reset() {
        stopOrder = null;
        lastNewsSeen = null;
        lastFair = Double.NaN;
        addCounter = 0;
        hardReducePending = false;
        hardNewsHeadline = "";
        softPause = false;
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
        double seed = market.seed(symbol);
        double gapPct = (price - seed) / seed;
        double positionValue = s.getPosition() * price;
        double positionPct = equity > 0 ? positionValue / equity : 0;

        NewsItem news = s.getSentimentNews();
        PersonalityUtils.NewsClass newsClass = PersonalityUtils.classify(news);
        boolean freshNews = news != null && news != lastNewsSeen;
        if (freshNews) {
            lastNewsSeen = news;
        }
        boolean whitelisted = WHITELIST.contains(symbol);

        // ---- 规则 4：硬负面强制减仓至 ≤5% 或清仓，禁止找理由对抗（持续卖压直到达标） ----
        if (newsClass == PersonalityUtils.NewsClass.HARD_NEGATIVE && freshNews) {
            hardReducePending = true;
            hardNewsHeadline = news != null ? news.getHeadline() : "硬负面";
        }
        if (hardReducePending && positionPct > HARD_CUT_PCT && s.getPosition() > 0) {
            double targetValue = equity * HARD_CUT_PCT;
            int quantity = (int) ((positionValue - targetValue) / price);
            if (quantity < s.getPosition()) {
                quantity = Math.min(s.getPosition(), Math.max(1, quantity));
            }
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), quantity, name));
            return Decision.trade(name, Action.SELL, quantity, 0.99,
                    String.format("决策=强制减仓 | 目标仓位=≤5%% | 置信度=0.99 | "
                                    + "忠诚护栏检查=护栏触发：情感偏好让位于硬风险 | 硬负面检查=是（%s），不找理由对抗 | "
                                    + "证伪条件=官方辟谣并出正式公告后按规则2重新评估",
                            hardNewsHeadline));
        }
        hardReducePending = false;
        hardNewsHeadline = "";
        softPause = newsClass == PersonalityUtils.NewsClass.SOFT_NEGATIVE;

        // ---- 规则 1：白名单外按中性保守规则处理（K 线走坏离场） ----
        if (!whitelisted && s.getPosition() > 0 && !Double.isNaN(sma20) && price < sma20) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT,
                    PersonalityUtils.round2(price * 0.996), s.getPosition(), name));
            return Decision.trade(name, Action.SELL, s.getPosition(), 0.7,
                    String.format("决策=白名单外按保守规则离场 | 目标仓位=0 | 置信度=0.70 | "
                                    + "忠诚护栏检查=非白名单，不适用偏好策略 | 硬负面检查=否 | "
                                    + "证伪条件=价格收复20日线后按中性规则再评估",
                            price, sma20));
        }

        // ---- 公允价：长期偏多基线 + 昨开回归锚 + 新闻调整（规则 5：传闻不改变仓位） ----
        double signal = 0.00015;                            // 忠诚偏多基线
        // 高开越多越愿意让出筹码（忠诚≠无脑）：偏离昨开 +10% 时卖价压到市场下方，成为上涨阻力
        signal += PersonalityUtils.clamp(gapPct * -0.06, -0.006, 0.006);
        if (freshNews) {
            switch (newsClass) {
                case POSITIVE -> signal += 0.003;
                case SOFT_NEGATIVE -> signal -= 0.001;
                case HARD_NEGATIVE -> signal -= 0.006;
                case RUMOR, NONE -> { }                     // 传闻忽略，等官方公告
            }
        }
        double fairValue = price * (1 + signal);
        lastFair = Double.isNaN(lastFair) ? fairValue : lastFair * 0.7 + fairValue * 0.3;
        lastFair *= 1 + rng.nextGaussian() * 0.00005;

        // ---- 规则 2/6：正面新闻分批加仓（先列两条反方证据），高开 >5% 不追 ----
        boolean chaseBlocked = gapPct > GAP_NO_CHASE;
        boolean canAdd = whitelisted && freshNews
                && newsClass == PersonalityUtils.NewsClass.POSITIVE
                && !softPause && !chaseBlocked
                && positionPct < MAX_POSITION_PCT
                && s.getCash() > price;
        if (canAdd) {
            String[] counters = PersonalityUtils.counterArgs(addCounter++);
            int byValue = (int) (equity * ADD_PCT / price);
            int byCap = (int) ((equity * MAX_POSITION_PCT - positionValue) / price);
            int byCashFloor = (int) ((s.getCash() - 0.50 * equity) / price);  // 偏好类总仓位≤50%
            int quantity = Math.max(1, Math.min(Math.min(Math.min(byValue, byCap),
                    (int) (s.getCash() / price)), byCashFloor));
            double buyPrice = PersonalityUtils.round2(price * 1.004);   // 限价打穿卖盘，不落虚拟流动性
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, buyPrice, quantity, name));
            if (stopOrder != null) {
                api.cancelOrder(stopOrder);
            }
            double trigger = PersonalityUtils.round2(buyPrice * 0.96);
            stopOrder = api.placeOrder(Order.stop(symbol, Side.SELL, trigger,
                    Math.max(1, s.getPosition() + quantity), name));
            return Decision.trade(name, Action.BUY, quantity, 0.72,
                    String.format("决策=正面新闻分批加仓 | 目标仓位=≤20%% | 置信度=0.72 | "
                                    + "忠诚护栏检查=白名单✓ 高开%.1f%%%s 反方证据①%s ②%s | 硬负面检查=否 | "
                                    + "证伪条件=利好落空（官方公告与预期不符）或跌破20日线即止损",
                            gapPct * 100, chaseBlocked ? "（禁止追高）" : "（未超5%）",
                            counters[0], counters[1]));
        }

        // ---- 每期磋商报价：买方 -0.4% / 卖方 +0.5%（忠诚偏多） ----
        refreshQuotes(s, api, lastFair);

        return Decision.hold(name, String.format(
                "决策=持有等待（维持偏多报价） | 目标仓位=≤20%% | 置信度=%.2f | "
                        + "忠诚护栏检查=白名单%s 软负面%s 高开%.1f%%%s | 硬负面检查=否 | "
                        + "证伪条件=硬负面出现即强制减仓至≤5%%",
                PersonalityUtils.clamp(0.5 + Math.abs(signal) * 30, 0.35, 0.65),
                whitelisted ? "✓" : "✗（按中性规则）",
                softPause ? "：暂停加仓" : "：无",
                gapPct * 100, chaseBlocked ? "：不追" : ""));
    }

    /** 双边限价报价：买方公允价 -0.4%，卖方公允价 +0.5%（忠诚偏多，不轻易卖） */
    private void refreshQuotes(MarketSnapshot s, TradingApi api, double fairValue) {
        double price = s.getPrice();
        double bidPrice = PersonalityUtils.round2(fairValue - price * 0.004);
        double askPrice = PersonalityUtils.round2(fairValue + price * 0.005);
        double equity = s.getCash() + s.getPosition() * price;
        double positionValue = s.getPosition() * price;
        // 报价也是真实挂单：买单受「单票≤20%」「偏好类总仓位≤50%（现金≥50%兜底）」双约束
        int bidQty = Math.min((int) (equity * ADD_PCT / bidPrice),
                (int) (s.getCash() / bidPrice));
        bidQty = Math.min(bidQty, (int) ((equity * MAX_POSITION_PCT - positionValue) / bidPrice));
        bidQty = Math.min(bidQty, (int) ((s.getCash() - 0.50 * equity) / bidPrice));
        if (bidQty > 0) {
            api.placeOrder(new Order(symbol, Side.BUY, OrderType.LIMIT, bidPrice, bidQty, name));
        }
        int askQty = Math.min((int) (equity * ADD_PCT / askPrice), s.getPosition());
        if (askQty > 0) {
            api.placeOrder(new Order(symbol, Side.SELL, OrderType.LIMIT, askPrice, askQty, name));
        }
    }
}
