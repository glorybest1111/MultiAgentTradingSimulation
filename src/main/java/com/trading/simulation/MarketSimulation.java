package com.trading.simulation;

import com.trading.account.Account;
import com.trading.account.MarginMonitor;
import com.trading.account.MarginShortSellPolicy;
import com.trading.account.ShortSellingMode;
import com.trading.agent.DecisionLog;
import com.trading.agent.MarketSnapshot;
import com.trading.agent.TraderAgent;
import com.trading.agent.TradingApi;
import com.trading.agent.UserTerminalAgent;
import com.trading.engine.MatchingEngine;
import com.trading.engine.OrderBook;
import com.trading.market.KeywordSentimentAnalyzer;
import com.trading.market.NewsEngine;
import com.trading.market.NewsItem;
import com.trading.market.PriceHistory;
import com.trading.market.SentimentAnalyzer;
import com.trading.model.Decision;
import com.trading.model.Order;
import com.trading.model.Side;
import com.trading.model.Trade;
import com.trading.risk.CircuitBreaker;
import com.trading.risk.DefaultRiskController;
import com.trading.risk.FeeCalculator;
import com.trading.risk.OrderValidator;
import com.trading.risk.PriceLimitRule;
import com.trading.risk.SlippageModel;
import com.trading.risk.ValidationResult;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 市场仿真主循环：
 * 每期依次执行 新闻发布 → 各标的价格随机游走 → 风控状态更新 → 止损触发 → 保证金/强平检查
 *         → Agent 决策与撮合 → 账户结算 → 业绩记录 → Dashboard 刷新。
 *
 * <p>多股票支持：价格 / 历史 / 涨跌停参考价 / 熔断器按标的分别维护，
 * 撮合引擎按订单标的撮合（见 {@link MatchingEngine}），账户持仓按标的记账（见 {@link Account}）。
 * 无参兼容 API（{@link #getPrice()} 等）与旧版一样以「主标的」（{@code config.symbols[0]}）为准，
 *
 * <p>Agent 与标的的绑定：普通策略 Agent 注册时绑定固定标的；{@link UserTerminalAgent}
 * 以 null 绑定，每期按其当前选中的股票动态决定交易标的（GUI 选股联动）。
 *
 * <p>对外 API（GUI / 外部系统驱动用）：
 * <ul>
 *   <li>{@link #addAgent(TraderAgent)}：注册交易者并开户（绑定主标的）</li>
 *   <li>{@link #step(int)}：推进一期</li>
 *   <li>{@link #start()}：连续推进 config.ticks 期</li>
 *   <li>{@link #submitOrder(Order)}：外部（GUI/管理员）直接下单</li>
 *   <li>{@link #injectNews(String)}：外部注入新闻</li>
 * </ul>
 */
public class MarketSimulation {

    /** 一次仿真的统计结果 */
    public static class Result {
        public final double finalPrice;
        public final double priceVolatility;
        public final double avgSpread;        // 无有效价差样本时为 NaN
        public final int totalVolume;
        public final List<PerformanceTracker.Stats> ranking;
        public final Map<String, List<Decision>> decisionsByAgent;
        public final List<Trade> lastTrades;
        // ---- 新增：风控与做空统计 ----
        public final int rejectedOrders;      // 被风控/保证金拒单的数量
        public final int liquidations;        // 强制平仓次数
        public final double borrowInterest;   // 累计借券利息
        public final int circuitBreakerHits;  // 熔断触发次数

        public Result(double finalPrice, double priceVolatility, double avgSpread, int totalVolume,
                      List<PerformanceTracker.Stats> ranking,
                      Map<String, List<Decision>> decisionsByAgent, List<Trade> lastTrades,
                      int rejectedOrders, int liquidations, double borrowInterest, int circuitBreakerHits) {
            this.finalPrice = finalPrice;
            this.priceVolatility = priceVolatility;
            this.avgSpread = avgSpread;
            this.totalVolume = totalVolume;
            this.ranking = ranking;
            this.decisionsByAgent = decisionsByAgent;
            this.lastTrades = lastTrades;
            this.rejectedOrders = rejectedOrders;
            this.liquidations = liquidations;
            this.borrowInterest = borrowInterest;
            this.circuitBreakerHits = circuitBreakerHits;
        }
    }

    /** Agent 与标的的绑定关系 */
    private static class AgentBinding {
        final TraderAgent agent;
        final String fixedSymbol;   // null = 每期动态解析（UserTerminalAgent 选股场景）

        AgentBinding(TraderAgent agent, String fixedSymbol) {
            this.agent = agent;
            this.fixedSymbol = fixedSymbol;
        }

        String symbolFor(MarketSimulation sim) {
            if (fixedSymbol != null) {
                return fixedSymbol;
            }
            if (agent instanceof UserTerminalAgent) {
                String selected = ((UserTerminalAgent) agent).getTradingSymbol();
                return selected == null ? sim.primarySymbol : selected;
            }
            return sim.primarySymbol;
        }
    }

    /** 按订单标的把风控校验路由到对应标的的涨跌停/熔断控制器 */
    private class SymbolAwareValidator implements OrderValidator {
        @Override
        public ValidationResult validate(Order order, com.trading.risk.MarketContext context) {
            DefaultRiskController controller = riskControllers.getOrDefault(
                    context.getSymbol(), riskControllers.get(primarySymbol));
            return controller == null ? ValidationResult.accept() : controller.validate(order, context);
        }
    }

    private final SimulationConfig config;
    private final Random rng;
    private final String primarySymbol;                 // config.symbols[0]，无参兼容 API 的对象
    private final Map<String, Double> prices = new LinkedHashMap<>();
    private final Map<String, PriceHistory> histories = new LinkedHashMap<>();
    private final Map<String, Double> referencePrices = new LinkedHashMap<>();
    private final Map<String, CircuitBreaker> breakers = new LinkedHashMap<>();
    private final Map<String, DefaultRiskController> riskControllers = new LinkedHashMap<>();
    /** 外部真实行情覆盖：设置后该标的每期价格跟随外部报价（跳过随机游走与新闻冲击） */
    private final Map<String, Double> externalPrices = new ConcurrentHashMap<>();
    /**
     * 行情跳动复刻参数（按标的分别设置；仅对已接入外部行情的标的生效）。
     * 数组含义：[0]=每期噪声相对幅度（价格百分比）[1]=噪声绝对保底
     *          [2]=均值回归系数 0~1 [3]=偏离带（相对报价百分比）。
     */
    private final Map<String, double[]> externalJitterBySymbol = new ConcurrentHashMap<>();
    private final SentimentAnalyzer sentiment;
    private final NewsEngine news;
    private final MatchingEngine engine;
    private final FeeCalculator fees;
    private final Map<String, Account> accounts = new LinkedHashMap<>();
    private final PerformanceTracker tracker = new PerformanceTracker();
    private final DecisionLog log;
    private final Map<String, AgentBinding> agentBindings = new LinkedHashMap<>();
    private final Map<String, List<Decision>> decisionsByAgent = new LinkedHashMap<>();
    private final List<Trade> lastTrades = new ArrayList<>();

    private final Dashboard dashboard;
    private final MarginShortSellPolicy shortSellPolicy;
    private final MarginMonitor marginMonitor;
    /** 成交监听（GUI 三 AI 交易大厅 / 磋商定价用）：每笔成交实时推送；离线实验不注册监听，行为不变 */
    private final java.util.List<java.util.function.Consumer<Trade>> tradeListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private final Map<String, Double> symbolMoods = new HashMap<>();
    private double mood;
    private NewsItem lastNews;
    /** v2.0 单标的新闻：symbol → 该标的最新一条新闻（symbolScopedNews 开启时使用） */
    private final Map<String, NewsItem> newsBySymbol = new LinkedHashMap<>();
    private double spreadSum;
    private int spreadCount;
    private int totalVolume;
    private int currentTick;
    private double borrowInterestTotal;
    private int liquidationTotal;
    private int circuitBreakerHits;

    public MarketSimulation(SimulationConfig config) {
        this(config, Paths.get("data"), new KeywordSentimentAnalyzer());
    }

    public MarketSimulation(SimulationConfig config, Path logDir) {
        this(config, logDir, new KeywordSentimentAnalyzer());
    }

    public MarketSimulation(SimulationConfig config, Path logDir, SentimentAnalyzer analyzer) {
        this.config = config;
        this.primarySymbol = config.getSymbol();
        this.sentiment = analyzer == null ? new KeywordSentimentAnalyzer() : analyzer;
        this.rng = new Random(config.seed);
        this.news = new NewsEngine(this.sentiment, rng, config.newsProbability);
        this.engine = new MatchingEngine(new SlippageModel(config.slippagePerLevel));
        this.fees = new FeeCalculator(config.feeRate);
        this.log = new DecisionLog(logDir, config.experimentName);
        this.dashboard = new Dashboard(config.getSymbol(), config.dashboardInterval);

        // 每个标的：初始价 + 历史 + 涨跌停参考价 + 熔断器 + 风控控制器
        for (String symbol : config.symbols) {
            double initial = config.initialPrice;
            prices.put(symbol, initial);
            PriceHistory history = new PriceHistory();
            history.add(initial);
            histories.put(symbol, history);
            referencePrices.put(symbol, initial);
            engine.setLastPrice(symbol, initial);

            CircuitBreaker breaker = new CircuitBreaker(config.circuitBreakerDropPct, config.circuitBreakerWindow,
                    config.circuitBreakerHaltMillis, config.circuitBreakerHaltTicks, config.realTimeHalt);
            breakers.put(symbol, breaker);
            riskControllers.put(symbol, config.riskControlEnabled
                    ? new DefaultRiskController(new PriceLimitRule(config.priceLimitPct), breaker)
                    : null);
        }
        engine.setValidator(new SymbolAwareValidator());

        // 做空：MARGIN 模式才启用保证金校验，LEGACY 保持历史行为
        ShortSellingMode mode = config.shortSellingEnabled ? ShortSellingMode.MARGIN : ShortSellingMode.LEGACY;
        this.shortSellPolicy = new MarginShortSellPolicy(accounts, mode,
                config.initialMarginRate, config.maintenanceMarginRate);
        engine.setShortSellPolicy(shortSellPolicy);
        this.marginMonitor = new MarginMonitor(accounts, config.borrowInterestPerTick);
    }

    // ---------------- 参与者注册 ----------------

    /** 注册一个交易者并为其开户（绑定主标的，兼容旧单标的用法） */
    public void addAgent(TraderAgent agent) {
        addAgent(agent, config.getSymbol());
    }

    /**
     * 注册一个交易者并为其开户。
     *
     * @param fixedSymbol 固定交易标的；传 null 表示每期动态绑定
     *                    （仅 {@link UserTerminalAgent} 的 GUI 选股场景使用）
     */
    public void addAgent(TraderAgent agent, String fixedSymbol) {
        agentBindings.put(agent.getName(), new AgentBinding(agent, fixedSymbol));
        Account account = new Account(agent.getName(), config.initialCash);
        account.setInitialMarginRate(config.initialMarginRate);
        account.setMaintenanceMarginRate(config.maintenanceMarginRate);
        accounts.put(agent.getName(), account);
        tracker.register(agent.getName(), config.initialCash);
        decisionsByAgent.put(agent.getName(), new ArrayList<>());
    }

    // ---------------- 对外驱动 API ----------------

    /** 连续推进全部周期（等价于旧的 run()） */
    public void start() {
        for (int t = 1; t <= config.ticks; t++) {
            step(t);
        }
    }

    /** 推进一期：GUI / Timer / 外部系统可以按自己节奏调用 */
    public void step(int tick) {
        tickInternal(tick);
    }

    /**
     * 外部直接下单（GUI 交易面板、管理员、AI 托管都走这里）。
     * 会经过风控与做空校验，成交后立即结算。
     */
    public List<Trade> submitOrder(Order order) {
        double reference = referencePrices.getOrDefault(order.getSymbol(),
                referencePrices.get(primarySymbol));
        List<Trade> trades = engine.submitOrder(order, reference, System.currentTimeMillis(), currentTick);
        for (Trade trade : trades) {
            settle(trade);
        }
        return trades;
    }

    /** 外部注入新闻（管理员控制台权限入口）：同一新闻冲击全部标的 */
    public NewsItem injectNews(String content) {
        NewsItem item = news.injectNews(content);
        if (item != null) {
            applyNewsImpact(item);
            lastNews = item;
            if (config.symbolScopedNews) {
                // 市场级注入：每个标的都记一条（各 AI 均可对自己的标的做出反应）
                for (String symbol : config.symbols) {
                    newsBySymbol.put(symbol, item);
                }
            }
        }
        return item;
    }

    /** v2.0：为指定标的注册单标的新闻池 */
    public void setSymbolNewsPool(String symbol, String[] pool) {
        news.setSymbolPool(symbol, pool);
    }

    /**
     * v2.4：发布单标的新闻（前一天真实新闻接入）。
     * 写入 {@code newsBySymbol} 供该标的三 AI 在下一次决策中读取并差异化反应、
     * 通过 NewsEngine 通知 UI 监听器（新闻播报栏）、并按统一口径更新市场情绪。
     * GUI 模式下价格由外部磋商价接管（applyNewsImpact 会跳过），新闻只改变 AI 行为。
     */
    public NewsItem publishSymbolNews(String symbol, String headline, double impact) {
        NewsItem item = news.injectNews(headline, impact, symbol);
        if (item != null) {
            newsBySymbol.put(symbol, item);
            updateMood(item);
            lastNews = item;
        }
        return item;
    }

    /** 手动撤单（AI 托管自动撤单 / GUI 撤单） */
    public boolean cancelOrder(Order order) {
        return engine.cancelOrder(order);
    }

    // ---------------- 结果 ----------------

    public String archiveSummary() {
        return log.summary();
    }

    public Result run() {
        start();
        System.out.println(archiveSummary());
        return buildResult();
    }

    // ---------------- 主循环内部实现 ----------------

    private void tickInternal(int t) {
        currentTick = t;
        long nowMillis = System.currentTimeMillis();

        // 1) 新闻与情绪（newsProbability=0 即关闭新闻）
        NewsItem generated = null;
        symbolMoods.replaceAll((symbol, value) -> value * config.moodDecay);
        if (news.getProbability() > 0) {
            if (config.symbolScopedNews && config.symbols.length > 0) {
                // v2.0：自动新闻按标的生成——每条只冲击一只股票，各 AI 只对自己标的的新闻做反应
                String target = config.symbols[rng.nextInt(config.symbols.length)];
                generated = news.maybeGenerateFor(target);
                if (generated != null) {
                    newsBySymbol.put(target, generated);
                }
            } else {
                generated = news.maybeGenerate();
            }
            if (generated != null) {
                applyNewsImpact(generated);
                lastNews = generated;
            }
        }
        if (generated == null) {
            mood *= config.moodDecay;
        }

        // 2) 各标的价格随机游走（按 0.01 最小变动价位取整）+ 涨跌停参考价滚动更新 + 熔断采样
        Map<String, Double> tradable = new LinkedHashMap<>();
        boolean anyHalted = false;
        for (String symbol : config.symbols) {
            Double external = externalPrices.get(symbol);
            double price;
            if (external != null) {
                double[] jitter = externalJitterBySymbol.get(symbol);
                if (jitter != null) {
                    // 真实行情 + 行情跳动复刻：围绕真实报价做「均值回归 + 微噪声」的连续跳动，
                    // 模拟真实股票软件里最新价不断小幅浮动的观感（休市/停牌时同样适用）。
                    // 噪声按「相对幅度 + 绝对保底」设计，低价股也有可见的 0.01 级跳动。
                    double current = prices.get(symbol);
                    double noise = (current * jitter[0] + jitter[1]) * rng.nextGaussian();
                    double reverted = current + (external - current) * jitter[2] + noise;
                    double lo = external * (1 - jitter[3]);
                    double hi = external * (1 + jitter[3]);
                    price = Math.min(hi, Math.max(lo, reverted));
                } else {
                    // 无跳动：严格跟随外部报价（默认行为）
                    price = external;
                }
                price = Math.max(1, price);
            } else {
                price = prices.get(symbol);
                price = Math.max(1, price * (1 + config.drift
                        + strategyMood(symbol) * config.moodScale
                        + config.volatility * rng.nextGaussian()));
            }
            price = Math.round(price * 100) / 100.0;
            prices.put(symbol, price);
            histories.get(symbol).add(price);
            engine.setLastPrice(symbol, price);

            // 涨跌停参考价滚动更新：锚定 N 期前的价格（近似「昨收价」）。
            // 0 表示关闭滚动（锚定初始价，保持离线实验逐比特可复现）。
            if (config.priceLimitReferenceTicks > 0 && t >= config.priceLimitReferenceTicks) {
                List<Double> window = histories.get(symbol).recent(config.priceLimitReferenceTicks + 1);
                if (window.size() >= config.priceLimitReferenceTicks + 1) {
                    referencePrices.put(symbol, window.get(0));
                }
            }

            // 熔断窗口价格采样（可能在本次触发熔断）
            CircuitBreaker breaker = breakers.get(symbol);
            boolean wasTripped = breaker.isTripped();
            breaker.onPrice(price, t, nowMillis);
            if (breaker.isTripped() && !wasTripped) {
                circuitBreakerHits++;
            }

            boolean halted = config.riskControlEnabled && breaker.isHalted(t, System.currentTimeMillis());
            if (halted) {
                anyHalted = true;
            } else {
                tradable.put(symbol, price);
            }
        }

        // 3) 止损单触发：只检查可交易（未熔断）标的
        Map<String, Double> triggerPrices = new HashMap<>(tradable);
        for (Trade trade : engine.triggerStopOrders(triggerPrices, referencePrices, nowMillis)) {
            settle(trade);
        }

        // 4) 保证金：计提利息（与旧版一致：主标的熔断暂停期间不计息；
        //    账户级空头汇总，按主标的价计价）+ 各标的强平检查
        if (tradable.containsKey(primarySymbol)) {
            borrowInterestTotal += marginMonitor.accrueInterest(prices.get(primarySymbol));
        }
        for (String symbol : tradable.keySet()) {
            double price = prices.get(symbol);
            for (Order liquidation : marginMonitor.checkMarginCalls(symbol, price, nowMillis)) {
                liquidationTotal++;
                for (Trade trade : engine.submitOrder(liquidation, referencePrices.get(symbol), nowMillis, t)) {
                    settle(trade);
                }
            }
        }

        // 5) 重置本期虚拟流动性深度并记录价差样本（Agent 行动前；价差统计沿用旧口径：仅主标的）
        engine.resetVirtualDepth();
        Map<String, Double> spreads = new HashMap<>();
        for (String symbol : config.symbols) {
            spreads.put(symbol, engine.getOrderBook(symbol).spread());
        }
        double spread = spreads.get(primarySymbol);
        if (!Double.isNaN(spread)) {
            spreadSum += spread;
            spreadCount++;
        }

        // 6) Agent 决策与交易（本标的熔断暂停期间该 Agent 不下单）
        for (AgentBinding binding : agentBindings.values()) {
            String symbol = binding.symbolFor(this);
            if (!tradable.containsKey(symbol)) {
                continue;
            }
            TraderAgent agent = binding.agent;
            TradingApi api = new TradingApiImpl(agent.getName());
            Account account = accounts.get(agent.getName());
            MarketSnapshot snapshot = buildSnapshot(t, account, spreads.getOrDefault(symbol, Double.NaN), symbol);
            Decision decision = agent.onTick(snapshot, api);
            if (decision != null) {
                // 回填决策时的市价，供后续胜率与用户画像计算
                decision.setDecisionPrice(prices.get(symbol));
                log.logDecision(t, decision, snapshot);
                decisionsByAgent.get(agent.getName()).add(decision);
            }
        }

        // 7) 记录净值（各标的按各自市价标记）
        Map<String, Double> markPrices = new HashMap<>(prices);
        for (Account account : accounts.values()) {
            tracker.record(account.getName(), account.equity(markPrices));
        }

        // 8) 实时 Dashboard（主标的口径，兼容旧输出）
        if (dashboard.shouldRender(t)) {
            dashboard.render(t, prices.get(primarySymbol), referencePrices.get(primarySymbol), mood, spread,
                    accounts, config.initialCash, lastNews, anyHalted);
        }
    }

    private void applyNewsImpact(NewsItem item) {
        for (String symbol : config.symbols) {
            if ((item.getSymbol() != null && !symbol.equals(item.getSymbol())) || externalPrices.containsKey(symbol)) {
                continue; // 真实行情标的：新闻只影响情绪与 AI 判断，不改变真实报价
            }
            prices.put(symbol, prices.get(symbol) * (1 + item.getImpact() * config.newsShockScale));
        }
        updateMood(item);
    }

    private void updateMood(NewsItem item) {
        double impulse = item.getImpact() * 0.5;
        mood = clamp(mood * config.moodDecay + impulse);
        if (config.symbolScopedNews) {
            for (String symbol : config.symbols) {
                if (item.getSymbol() == null || symbol.equals(item.getSymbol())) {
                    symbolMoods.compute(symbol, (key, old) -> clamp((old == null ? 0 : old) + impulse));
                }
            }
        }
    }

    private double strategyMood(String symbol) {
        return config.symbolScopedNews ? symbolMoods.getOrDefault(symbol, 0.0) : mood;
    }

    private MarketSnapshot buildSnapshot(int t, Account account, double spread, String symbol) {
        NewsItem symbolNews = config.symbolScopedNews ? newsBySymbol.get(symbol) : lastNews;
        return new MarketSnapshot(
                symbol, t, prices.get(symbol), strategyMood(symbol), config.sentimentAffectsStrategies, config.fearSizingEnabled,
                bestPrice(Side.BUY, symbol), bestPrice(Side.SELL, symbol), spread,
                histories.get(symbol),
                account.getCash(), account.getPosition(symbol), account.getAvgCost(symbol),
                config.sentimentAffectsStrategies ? symbolNews : null);
    }

    private double bestPrice(Side side, String symbol) {
        OrderBook book = engine.getOrderBook(symbol);
        Order best = side == Side.BUY ? book.getBestBid() : book.getBestAsk();
        return best == null ? Double.NaN : best.getPrice();
    }

    /** 结算一笔成交：双方账户按成交标的的持仓记账 + 日志 */
    private void settle(Trade trade) {
        double fee = fees.fee(trade.getPrice() * trade.getQuantity());
        Account buyer = accounts.get(trade.getBuyTrader());
        Account seller = accounts.get(trade.getSellTrader());
        if (buyer != null) {
            buyer.applyFill(trade.getSymbol(), Side.BUY, trade.getPrice(), trade.getQuantity(), fee);
        }
        if (seller != null) {
            seller.applyFill(trade.getSymbol(), Side.SELL, trade.getPrice(), trade.getQuantity(), fee);
        }
        totalVolume += trade.getQuantity();
        log.logTrade(currentTick, trade);
        AgentBinding buyAgent = agentBindings.get(trade.getBuyTrader());
        AgentBinding sellAgent = agentBindings.get(trade.getSellTrader());
        if (buyAgent != null) buyAgent.agent.onFill(trade);
        if (sellAgent != null && sellAgent != buyAgent) sellAgent.agent.onFill(trade);
        lastTrades.add(trade);
        if (lastTrades.size() > 10) {
            lastTrades.remove(0);
        }
        for (java.util.function.Consumer<Trade> listener : tradeListeners) {
            try {
                listener.accept(trade);
            } catch (RuntimeException ignored) {
                // 单个监听器异常不影响结算主流程
            }
        }
    }

    private Result buildResult() {
        double avgSpread = spreadCount > 0 ? spreadSum / spreadCount : Double.NaN;
        PriceHistory primaryHistory = histories.get(primarySymbol);
        List<Double> recent = primaryHistory.recent(primaryHistory.size());
        List<Double> logReturns = new ArrayList<>();
        for (int i = 1; i < recent.size(); i++) {
            logReturns.add(Math.log(recent.get(i) / recent.get(i - 1)));
        }
        double mean = 0;
        for (double r : logReturns) {
            mean += r;
        }
        mean /= Math.max(1, logReturns.size());
        double variance = 0;
        for (double r : logReturns) {
            variance += (r - mean) * (r - mean);
        }
        double priceVolatility = Math.sqrt(variance / Math.max(1, logReturns.size()));

        return new Result(prices.get(primarySymbol), priceVolatility, avgSpread, totalVolume,
                tracker.stats(accounts, prices.get(primarySymbol)), decisionsByAgent,
                new ArrayList<>(lastTrades),
                engine.getRejectedCount(), liquidationTotal, borrowInterestTotal, circuitBreakerHits);
    }

    // ---------------- 查询 API（GUI 数据面板用） ----------------

    /** 主标的当前价（兼容旧单标的 API） */
    public double getPrice() {
        return prices.get(primarySymbol);
    }

    /** 指定标的当前价；未知标的回退主标的价 */
    public double getPrice(String symbol) {
        return prices.getOrDefault(symbol, prices.get(primarySymbol));
    }

    /** 全部标的当前价（只读快照） */
    public Map<String, Double> getPrices() {
        return Collections.unmodifiableMap(prices);
    }

    /** 全部标的代码 */
    public String[] getSymbols() {
        return config.symbols.clone();
    }

    /**
     * 设置某标的外部真实行情价：此后每期该标的的价格直接跟随外部报价
     * （跳过随机游走与新闻价格冲击），风控/止损/保证金仍照常作用于真实价格。
     * 不合法价格（非有限数或 ≤0）被忽略。GUI 行情源定时调用本方法刷新。
     */
    public void setExternalPrice(String symbol, double price) {
        if (!Double.isFinite(price) || price <= 0) {
            return;
        }
        externalPrices.put(symbol, Math.round(price * 100) / 100.0);
    }

    /**
     * 行情跳动复刻（GUI 观感用，按标的分别设置）：真实行情标的每期在报价附近做
     * 「均值回归 + 微噪声」跳动，让走势图像真实股票软件一样持续小幅浮动。
     *
     * @param sigmaPct 每期噪声相对幅度（如 0.0002 = 0.02%）
     * @param minAbs   每期噪声绝对保底（如 0.02 元，保证低价股也有 0.01 级跳动）
     * @param pull     均值回归系数 0~1（越大越紧贴真实报价）
     * @param bandPct  允许偏离真实报价的最大百分比（防止跳离真实价太远）
     */
    public void setExternalJitter(String symbol, double sigmaPct, double minAbs, double pull, double bandPct) {
        externalJitterBySymbol.put(symbol, new double[] {
                Math.max(0, sigmaPct),
                Math.max(0, minAbs),
                Math.min(1.0, Math.max(0, pull)),
                Math.max(0, bandPct)});
    }

    /**
     * 首期开始前的初始价播种（真实行情接入专用）：把该标的的初始价、
     * 涨跌停参考价、价格历史起点与引擎市价全部重置为真实报价，
     * 避免初始价（如 10 元）与真实价（如 1400 元）相差过大导致
     * 前 20 期涨跌停误拒全部订单。第 1 期之后调用无效。
     */
    public void seedPrice(String symbol, double price) {
        if (currentTick > 0 || !Double.isFinite(price) || price <= 0 || !prices.containsKey(symbol)) {
            return;
        }
        double rounded = Math.round(price * 100) / 100.0;
        prices.put(symbol, rounded);
        referencePrices.put(symbol, rounded);
        PriceHistory history = histories.get(symbol);
        if (history != null) {
            history.reset(rounded);
        }
        engine.setLastPrice(symbol, rounded);
    }

    /** 某标的是否已接入外部真实行情（供 GUI 显示行情源状态） */
    public boolean isExternalPriced(String symbol) {
        return externalPrices.containsKey(symbol);
    }

    /** 主标的涨跌停参考价（兼容旧 API） */
    public double getReferencePrice() {
        return referencePrices.get(primarySymbol);
    }

    /** 指定标的涨跌停参考价 */
    public double getReferencePrice(String symbol) {
        return referencePrices.getOrDefault(symbol, referencePrices.get(primarySymbol));
    }

    public double getMood() {
        return mood;
    }

    public NewsItem getLatestNews() {
        return lastNews;
    }

    public int getCurrentTick() {
        return currentTick;
    }

    public int getTotalTicks() {
        return config.ticks;
    }

    /** 主标的价格历史（兼容旧 API） */
    public PriceHistory getHistory() {
        return histories.get(primarySymbol);
    }

    /** 指定标的价格历史；未知标的返回 null */
    public PriceHistory getHistory(String symbol) {
        return histories.get(symbol);
    }

    public NewsEngine getNewsEngine() {
        return news;
    }

    public MatchingEngine getEngine() {
        return engine;
    }

    public SimulationConfig getConfig() {
        return config;
    }

    /** 主标的是否处于熔断暂停（兼容旧 API） */
    public boolean isHalted() {
        return config.riskControlEnabled
                && breakers.get(primarySymbol).isHalted(currentTick, System.currentTimeMillis());
    }

    /** 指定标的是否处于熔断暂停 */
    public boolean isHalted(String symbol) {
        CircuitBreaker breaker = breakers.get(symbol);
        return config.riskControlEnabled && breaker != null
                && breaker.isHalted(currentTick, System.currentTimeMillis());
    }

    /** 主标的熔断器（兼容旧 API） */
    public CircuitBreaker getCircuitBreaker() {
        return breakers.get(primarySymbol);
    }

    /** 指定标的熔断器 */
    public CircuitBreaker getCircuitBreaker(String symbol) {
        return breakers.get(symbol);
    }

    /** 主标的风控控制器（兼容旧 API） */
    public DefaultRiskController getRiskController() {
        return riskControllers.get(primarySymbol);
    }

    public MarginShortSellPolicy getShortSellPolicy() {
        return shortSellPolicy;
    }

    /** 所有账户（供管理员监控全市场资产） */
    public Map<String, Account> getAccounts() {
        return Collections.unmodifiableMap(accounts);
    }

    /** 单个账户；不存在时返回 null */
    public Account getAccount(String traderName) {
        return accounts.get(traderName);
    }

    // ---------------- v2.2 封存恢复 / 市场重置 ----------------

    /**
     * 把指定标的的价格 / 涨跌停参考价 / 价格历史 / 引擎市价整体重置为给定值
     * （任意期均可调用；封存恢复与「不保留」市场重置共用）。
     */
    public void resetPriceTo(String symbol, double price) {
        if (!Double.isFinite(price) || price <= 0) {
            return;
        }
        double rounded = Math.round(price * 100) / 100.0;
        prices.put(symbol, rounded);
        referencePrices.put(symbol, rounded);
        externalPrices.put(symbol, rounded);
        PriceHistory history = histories.get(symbol);
        if (history != null) {
            history.reset(rounded);
        }
        engine.setLastPrice(symbol, rounded);
    }

    /** 市场重置/新盘：清空全部标的的熔断状态（触发标记/滑动窗口/暂停计时）。 */
    public void resetCircuitBreakers() {
        for (CircuitBreaker breaker : breakers.values()) {
            breaker.reset();
        }
    }

    /** 各标的最近一条新闻快照（封存用） */
    public Map<String, NewsItem> getNewsBySymbol() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(newsBySymbol));
    }

    /** 封存恢复：恢复各标的最近一条新闻（三 AI 决策上下文） */
    public void restoreSymbolNews(Map<String, NewsItem> items) {
        newsBySymbol.clear();
        newsBySymbol.putAll(items);
    }

    /** 市场重置：清空各标的新闻记忆 */
    public void clearSymbolNews() {
        newsBySymbol.clear();
        symbolMoods.clear();
        mood = 0;
        lastNews = null;
    }

    /** 市场重置：让全部交易者清空策略内部状态（止损单引用、新闻记忆、硬负面待办等） */
    public void resetAgents() {
        for (AgentBinding binding : agentBindings.values()) {
            try {
                binding.agent.reset();
            } catch (RuntimeException ignored) {
                // 单个策略重置失败不影响市场重置
            }
        }
    }

    /** 主标的当前买卖价差，无有效价差时为 NaN（兼容旧 API） */
    public double getSpread() {
        return engine.getOrderBook().spread();
    }

    /** 指定标的当前买卖价差 */
    public double getSpread(String symbol) {
        return engine.getOrderBook(symbol).spread();
    }

    /** 某个交易者尚未成交的挂单（跨全部标的；GUI 撤单 / AI 托管撤单展示用） */
    public List<Order> openOrdersOf(String traderName) {
        return engine.openOrdersOf(traderName);
    }

    /** 某个 Agent 截至当前的决策记录（GUI 导出 CSV / 画像计算用） */
    public List<Decision> getDecisions(String agentName) {
        List<Decision> decisions = decisionsByAgent.get(agentName);
        return decisions == null ? List.of() : Collections.unmodifiableList(decisions);
    }

    /** 全部 Agent 的决策记录 */
    public Map<String, List<Decision>> getAllDecisions() {
        return Collections.unmodifiableMap(decisionsByAgent);
    }

    /** 最近的成交记录 */
    public List<Trade> getLastTrades() {
        return Collections.unmodifiableList(lastTrades);
    }

    /**
     * 注册成交监听：每笔成交结算后实时回调（GUI 三 AI 交易大厅与磋商定价使用）。
     * 纯增量扩展点，不注册监听时与旧版行为完全一致。
     */
    public void addTradeListener(java.util.function.Consumer<Trade> listener) {
        if (listener != null) {
            tradeListeners.add(listener);
        }
    }

    /** 注册的交易者列表 */
    public List<TraderAgent> getAgents() {
        List<TraderAgent> result = new ArrayList<>();
        for (AgentBinding binding : agentBindings.values()) {
            result.add(binding.agent);
        }
        return Collections.unmodifiableList(result);
    }

    private static double clamp(double value) {
        return Math.max(-1.0, Math.min(1.0, value));
    }

    /** TradingApi 实现：下单即撮合并结算。每个 Agent 持有自己的实例，用于识别挂单归属 */
    private class TradingApiImpl implements TradingApi {

        private final String holderName;

        TradingApiImpl(String holderName) {
            this.holderName = holderName;
        }

        @Override
        public Order placeOrder(Order order) {
            submitOrder(order);
            return order;
        }

        @Override
        public boolean cancelOrder(Order order) {
            return engine.cancelOrder(order);
        }

        @Override
        public List<Order> openOrders() {
            return openOrdersOf(holderName);
        }

        @Override
        public boolean isTradingHalted() {
            return MarketSimulation.this.isHalted();
        }
    }
}
