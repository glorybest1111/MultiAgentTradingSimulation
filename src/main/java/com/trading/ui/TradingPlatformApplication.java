package com.trading.ui;

import com.trading.account.Account;
import com.trading.agent.AggressiveAgent;
import com.trading.agent.ConservativeAgent;
import com.trading.agent.PreferenceAgent;
import com.trading.agent.UserTerminalAgent;
import com.trading.auth.AuthService;
import com.trading.auth.Session;
import com.trading.auth.User;
import com.trading.llm.HttpLLMClient;
import com.trading.llm.LLMClient;
import com.trading.llm.MockLLMClient;
import com.trading.market.NewsEngine;
import com.trading.market.NewsItem;
import com.trading.market.NewsListener;
import com.trading.market.OpenSeedFetcher;
import com.trading.market.RealNewsFetcher;
import com.trading.market.SessionMarket;
import com.trading.model.Decision;
import com.trading.model.Order;
import com.trading.model.OrderType;
import com.trading.model.Side;
import com.trading.model.Trade;
import com.trading.persistence.AccountStateStore;
import com.trading.persistence.MarketArchivist;
import com.trading.persistence.MarketSnapshotStore;
import com.trading.simulation.MarketSimulation;
import com.trading.simulation.SimulationConfig;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.stage.Stage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * JavaFX 前端应用外壳：负责仿真生命周期、会话管理、权限校验与新闻广播。
 *
 * <p>设计要点：
 * <ul>
 *   <li>仿真由 JavaFX Timeline 驱动（每 1 秒一期），所有 UI 更新都在 FX 线程完成</li>
 *   <li>认证/会话集中在 {@link AuthService}，同账号二次登录会互斥（互踢）</li>
 *   <li>高危操作走 {@link AuthService#requireAdmin(Session)}，普通用户发布新闻会被拒绝</li>
 *   <li>新闻通过 {@link NewsListener} 由引擎推送，UI 只做展示，不参与撮合</li>
 * </ul>
 */
public class TradingPlatformApplication extends Application {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final AuthService authService = new AuthService();
    /** v2.1 用户账户封存：退出登录「保留数据」时落盘，同账号下次登录续玩 */
    private final AccountStateStore accountStateStore = new AccountStateStore();
    /** v2.2 三AI磋商市场封存：K线/三AI账户/成交记录/价格/新闻整体落盘，下次登录/启动续玩 */
    private final MarketSnapshotStore marketStore = new MarketSnapshotStore();
    /** 是否处于「保留数据」模式：true 时应用关闭会再封存一次最新市场状态 */
    private boolean archiveActive = false;
    private final Map<String, UserTerminalAgent> terminalAgents = new ConcurrentHashMap<>();
    private final List<NewsListener> newsListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> tickListeners = new CopyOnWriteArrayList<>();

    private SimulationConfig config;
    private MarketSimulation simulation;
    private LLMClient llmClient;
    private SessionMarket sessionMarket;
    /** 上一期磋商期间发生的成交价（下一期价格优先采用成交价，其次买卖中价） */
    private final Map<String, Double> pendingTradePrices = new ConcurrentHashMap<>();
    private final Map<String, Integer> pendingTradeVolumes = new ConcurrentHashMap<>();
    /** 三 AI 交易大厅的即时交易记录（最新在前，上限 400 条） */
    private final List<String> tradeHistory = new ArrayList<>();
    /** 开盘集合竞价待处理成交数：竞价成交不纳入分钟成交量统计（仍在交易记录中展示） */
    private int auctionTradesPending = 0;
    private Stage primaryStage;
    private int tickCounter;
    private javafx.animation.Timeline clock;
    /** v2.3 市场暂停标记：无人登录时三AI磋商停在当期（只在转换时打一次日志） */
    private boolean marketPaused = false;
    /** v2.4 前一天真实新闻发布计划：按目标墙钟分钟排序，逐条发布 */
    private final List<ScheduledNews> scheduledNews = new ArrayList<>();
    private int realNewsIndex = 0;

    /** 真实新闻发布计划：前一天的发布时间已映射为今日会话内的触发分钟 */
    private record ScheduledNews(String symbol, String headline, double impact, LocalTime target) {}

    /** 三种性格 AI（v2.0 磋商定价；v2.2 封存/重置共用） */
    /** v2.6：三性格 × 各 3 席位 = 9 个 AI 交易账户（如 保守派1-600519），同场磋商 */
    private static final String[] PERSONALITIES = {
            "保守派1", "保守派2", "保守派3",
            "激进派1", "激进派2", "激进派3",
            "偏好派1", "偏好派2", "偏好派3"
    };

    /** 五家公司名称（v2.0 不再从行情接口获取名称） */
    private static final Map<String, String> STOCK_NAMES = Map.of(
            "600519", "贵州茅台",
            "600000", "浦发银行",
            "300750", "宁德时代",
            "002594", "比亚迪",
            "688981", "中芯国际");

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;
        buildSimulation();
        primaryStage.setTitle("多智能体金融模拟平台");
        showLogin(null);
        startClock();
        primaryStage.show();
    }

    // ---------------- 仿真装配 ----------------

    private void buildSimulation() {
        config = new SimulationConfig();
        config.experimentName = "gui-session";
        config.seed = 42;
        config.ticks = Integer.MAX_VALUE;       // GUI 模式持续运行，由 Timeline 推进
        config.dashboardInterval = 0;           // 图形界面不需要控制台 Dashboard
        config.circuitBreakerHaltTicks = 5;
        config.priceLimitReferenceTicks = 20;   // 涨跌停参考价锚定 20 期前价格（滚动「昨收价」），避免盘口长期被拒为空
        config.symbolScopedNews = true;         // v2.0：新闻按标的发布，各AI只对自己标的的新闻做反应
        // 五家公司：贵州茅台 + 浦发银行 + 宁德时代 + 比亚迪 + 中芯国际（v2.0：不爬取实时行情）
        config.symbols = new String[] { "600519", "600000", "300750", "002594", "688981" };
        config.initialPrice = 10;               // 播种前的过渡价位（随即被昨开价覆盖）
        simulation = new MarketSimulation(config);
        simulation.addTradeListener(this::onTrade);
        // v2.0：删除实时行情爬取。启动时只取一次「前一天开盘价」作为初值，
        // 之后价格完全由三个性格 AI 的买卖订单磋商决定；取数失败退回内置昨开价常量。
        sessionMarket = new SessionMarket();
        // v2.2：优先恢复上次封存的九AI磋商市场（K线/九AI账户/成交记录/价格/新闻）；
        // 无存档才取前一天的昨开初值起新盘。
        Optional<MarketSnapshotStore.Snapshot> archive = marketStore.load();
        // v2.6：旧版三AI存档（每支 3 席位）与九AI市场不兼容（席位对不上会凭空多出 30 个 10 万账户），
        // 检测到旧格式即删除并起新盘。
        boolean restored = archive.isPresent()
                && archive.get().aiAccounts().size() == config.symbols.length * PERSONALITIES.length;
        if (archive.isPresent() && !restored) {
            marketStore.delete();
            System.out.println("[封存] 检测到旧版三AI存档（" + archive.get().aiAccounts().size()
                    + " 席位），与九AI磋商市场不兼容，已删除并起新盘");
        }
        Map<String, Double> seeds;
        if (restored) {
            seeds = archive.get().seeds();
            System.out.println("[封存恢复] 九AI磋商市场整体恢复（保存于 " + archive.get().savedAt() + "），在之前数据的基础上继续");
        } else {
            seeds = OpenSeedFetcher.fetchAll(List.of(config.symbols));
            System.out.println("[行情源] 已删除实时爬取：初值 = 五家公司前一天开盘价 " + seeds);
        }
        for (String symbol : config.symbols) {
            double seed = seeds.getOrDefault(symbol, 10.0);
            simulation.seedPrice(symbol, seed);
            simulation.setExternalPrice(symbol, seed);   // 首期价格 = 昨开初值（严格跟随，无跳动）
            sessionMarket.seed(symbol, seed);
        }
        config.initialPrice = seeds.getOrDefault(config.getSymbol(), 10.0);
        registerNewsPools();
        // v2.6：每只股票 9 个 AI 席位（保守派×3 / 激进派×3 / 偏好派×3），K 线由它们的买卖磋商决定；
        // 同性格三席位使用独立随机数流（40+i / 50+i / 60+i），动作不完全同步
        for (String symbol : config.symbols) {
            for (int i = 1; i <= 3; i++) {
                simulation.addAgent(new ConservativeAgent(symbol, sessionMarket, "保守派" + i, 40L + i), symbol);
                simulation.addAgent(new AggressiveAgent(symbol, sessionMarket, "激进派" + i, 50L + i), symbol);
                simulation.addAgent(new PreferenceAgent(symbol, sessionMarket, "偏好派" + i, 60L + i), symbol);
            }
        }
        if (restored) {
            // 恢复存档：价格/K线/量能/三AI账户/新闻整体覆盖，成交记录接上，不重新集合竞价
            MarketArchivist.restore(simulation, sessionMarket, archive.get());
            tradeHistory.clear();
            tradeHistory.addAll(archive.get().tradeHistory());
            archiveActive = true;
            System.out.println("[封存恢复] 已恢复 K线 " + sessionMarket.candles(config.getSymbol()).size()
                    + " 根 / 九AI 持仓现金 / 成交记录 " + tradeHistory.size() + " 条");
        } else {
            runOpeningAuction(seeds);
            loadRealNews();   // v2.4：新盘接入前一个交易日的真实新闻（封存恢复时不重发，存档自带新闻上下文）
        }
        llmClient = createLlmClient();
        simulation.getNewsEngine().addListener(item -> {
            String tag = item.getSymbol() != null ? "【" + getStockName(item.getSymbol()) + "】" : "";
            String text = "[" + TIME.format(item.getTime()) + "] " + tag + item.getHeadline()
                    + "  (impact " + String.format("%+.2f", item.getImpact()) + ")";
            for (NewsListener listener : newsListeners) {
                try {
                    listener.onNews(item);
                } catch (RuntimeException ignored) {
                    // UI 已关闭时忽略
                }
            }
            System.out.println("[News] " + text);
        });
    }

    /**
     * 开盘集合竞价：把每家公司的初始筹码按性格比例拍卖给 9 个 AI 席位
     * （保守派×3 平分 5% / 激进派×3 平分 10% / 偏好派×3 平分 15%，v2.6），
     * 让每个 AI 手里有货可卖、有持仓可管理——否则无人挂卖单，买单永远无法成交（死市）。
     * 做法：虚拟流动性先挂限价卖单（昨开价），AI 以市价单逐一吃下，成交价 = 昨开价，
     * 市价单有真实对手盘，不落入虚拟流动性（避免 +10%/档 的滑点）。
     */
    private void runOpeningAuction(Map<String, Double> seeds) {
        // v2.5：集合竞价是市场（重新）发牌的起点，必须先清空残留的熔断状态——
        // 否则某个标的若在重置前刚触发熔断（暂停 5 期），它的竞价委托会被风控静默拒单，
        // 九 AI 一分筹码都拿不到，此后无人可卖、该股永远无法成交（死市）。
        simulation.resetCircuitBreakers();
        auctionTradesPending = config.symbols.length * PERSONALITIES.length;   // 必须先置位：成交回调在 submitOrder 时同步触发
        Map<String, Double> familyShares = Map.of("保守派", 0.05, "激进派", 0.10, "偏好派", 0.15);
        for (String symbol : config.symbols) {
            double seed = seeds.getOrDefault(symbol, 10.0);
            for (String trader : PERSONALITIES) {
                String family = trader.replaceAll("\\d", "");
                double fraction = familyShares.getOrDefault(family, 0.0) / 3.0;   // 同性格三席位平分该性格份额
                int qty = (int) (config.initialCash * fraction / seed);
                if (qty < 1) {
                    qty = 1;
                }
                simulation.submitOrder(new Order(symbol, Side.SELL, OrderType.LIMIT, seed, qty, "LIQUIDITY_POOL"));
                simulation.submitOrder(new Order(symbol, Side.BUY, OrderType.MARKET, seed, qty, trader + "-" + symbol));
            }
        }
        System.out.println("[开盘竞价] 初始筹码已按 保守×3席平分5% / 激进×3席平分10% / 偏好×3席平分15% 拍卖给九AI，共 "
                + config.symbols.length * PERSONALITIES.length + " 笔");
        // v2.5：竞价结果校验——任何 AI 账户没拿到初始筹码都会导致该股永久死市，必须显式报警
        List<String> missing = new ArrayList<>();
        for (String symbol : config.symbols) {
            for (String personality : PERSONALITIES) {
                Account account = simulation.getAccount(personality + "-" + symbol);
                if (account == null || account.getPosition(symbol) <= 0) {
                    missing.add(personality + "-" + symbol);
                }
            }
        }
        if (!missing.isEmpty()) {
            System.out.println("[开盘竞价] ⚠ 校验异常：以下AI账户未获得初始筹码，对应股票将无法成交："
                    + String.join("、", missing));
        }
    }

    /**
     * v2.4：新盘接入前一个交易日的真实新闻（一次性取数，非实时爬取）。
     * 抓到的新闻按「真实发布时间 → 今日会话内触发分钟」映射后排队，由 stepSimulation 逐条发布；
     * 抓取失败时市场照常运行（管理员手动发布/随机新闻仍可兜底）。
     */
    private void loadRealNews() {
        try {
            List<RealNewsFetcher.TimedNews> fetched = RealNewsFetcher.fetchAll(List.of(config.symbols));
            scheduledNews.clear();
            realNewsIndex = 0;
            for (RealNewsFetcher.TimedNews item : fetched) {
                scheduledNews.add(new ScheduledNews(item.symbol(), item.headline(), item.impact(),
                        sessionMinuteOf(item.time())));
            }
            scheduledNews.sort(Comparator.comparing(ScheduledNews::target));
            StringBuilder perSymbol = new StringBuilder();
            for (String symbol : config.symbols) {
                long count = fetched.stream().filter(n -> n.symbol().equals(symbol)).count();
                if (count > 0) {
                    perSymbol.append(symbol).append('×').append(count).append(' ');
                }
            }
            System.out.println("[真实新闻] 已接入前一个交易日（" + RealNewsFetcher.previousTradingDay()
                    + "）真实新闻 " + fetched.size() + " 条：" + perSymbol.toString().trim()
                    + "（登录后按原发布时间映射到当日分钟逐个发布）");
        } catch (RuntimeException e) {
            System.err.println("[真实新闻] 抓取失败，今日无真实新闻（管理员手动发布/随机新闻可兜底）: " + e.getMessage());
        }
    }

    /** 前一天的真实发布时间 → 今日会话内的触发分钟：盘中时段原样对齐，盘前/午休/盘后压到开盘后第 1 分钟 */
    private LocalTime sessionMinuteOf(LocalTime time) {
        if (time.isBefore(LocalTime.of(9, 30)) || time.isAfter(LocalTime.of(15, 0))) {
            return LocalTime.of(9, 31);
        }
        if (time.isAfter(LocalTime.of(11, 30)) && time.isBefore(LocalTime.of(13, 0))) {
            return LocalTime.of(13, 1);
        }
        return time;
    }

    /** v2.4：把排到当前墙钟分钟的真实新闻发出去（登录后补发积压，每次最多 2 条避免新闻墙） */
    private void publishDueRealNews() {
        int fired = 0;
        LocalTime now = LocalTime.now();
        while (realNewsIndex < scheduledNews.size()
                && !scheduledNews.get(realNewsIndex).target().isAfter(now) && fired < 2) {
            ScheduledNews item = scheduledNews.get(realNewsIndex++);
            simulation.publishSymbolNews(item.symbol(), item.headline(), item.impact());
            System.out.println("[真实新闻] " + item.target() + " 发布 " + item.headline()
                    + " (impact " + String.format("%+.2f", item.impact()) + ")");
            fired++;
        }
    }

    /**
     * v2.0 五家公司单标的新闻池：每池混合 利好/软负面/硬负面/传闻，
     * 三 AI 按各自性格规则对新闻做差异化反应（硬负面=跌停级事件）。
     */
    private void registerNewsPools() {
        simulation.setSymbolNewsPool("600519", new String[] {
                "贵州茅台发布公告：一季度营收同比增长18%，超出市场预期",
                "贵州茅台启动新一轮股份回购计划",
                "传闻：贵州茅台或提高飞天茅台出厂价",
                "贵州茅台高管减持部分股份，市场情绪谨慎",
                "贵州茅台季度增速放缓，不及分析师预期",
                "白酒行业监管趋严，板块整体承压",
                "贵州茅台因涉嫌财务造假被证监会立案调查" });
        simulation.setSymbolNewsPool("600000", new String[] {
                "浦发银行公告：净利润同比增长12%，资产质量改善",
                "浦发银行获国资大股东增持，彰显长期信心",
                "市场传闻：浦发银行或引入战略投资者",
                "浦发银行部分高管减持股份",
                "银行板块整体疲软，存款竞争加剧挤压息差",
                "浦发银行某分行因违规操作被监管处罚" });
        simulation.setSymbolNewsPool("300750", new String[] {
                "宁德时代官方公告：新一代固态电池技术取得重大突破，量产在即",
                "宁德时代签署欧洲大额订单，海外产能加速扩张",
                "传闻：宁德时代与多家车企洽谈合资建厂",
                "锂价波动加大，宁德时代短期毛利承压",
                "宁德时代季度出货量不及预期",
                "宁德时代核心产品因安全问题被要求召回" });
        simulation.setSymbolNewsPool("002594", new String[] {
                "比亚迪发布公告：新能源汽车销量同比增长45%，再创历史新高",
                "比亚迪高端车型订单火爆，产能利用率持续提升",
                "市场消息：比亚迪或拆分半导体业务独立上市",
                "比亚迪高管团队小幅减持",
                "新能源车行业价格战加剧，行业情绪谨慎",
                "比亚迪部分车型因质量问题被要求停产整改" });
        simulation.setSymbolNewsPool("688981", new String[] {
                "中芯国际公告：成熟制程产能满载，季度营收超预期",
                "中芯国际获大基金二期增持",
                "据传：中芯国际先进制程取得突破性进展",
                "半导体行业景气波动，中芯国际短期订单可见度下降",
                "中芯国际高管变动，市场观望情绪浓厚",
                "中芯国际被列入实体清单，供应链面临重大风险" });
    }

    /** 优先使用真实大模型；未配置 Key 时自动降级为本地 Mock（离线可演示） */
    private LLMClient createLlmClient() {
        LLMClient http = new HttpLLMClient();
        return http.isAvailable() ? http : new MockLLMClient();
    }

    private void startClock() {
        clock = new javafx.animation.Timeline(
                new javafx.animation.KeyFrame(javafx.util.Duration.seconds(1), event -> stepSimulation()));
        clock.setCycleCount(javafx.animation.Animation.INDEFINITE);
        clock.play();
    }

    private void stepSimulation() {
        if (simulation == null) {
            return;
        }
        // v2.3：「保留数据」退出登录 = 市场停止在当期，不在后台继续跑。
        // 无人登录时冻结（K线/价格/三AI 磋商全部停住），有人登录后从停住的地方继续。
        if (authService.activeSessionCount() == 0) {
            if (!marketPaused) {
                marketPaused = true;
                System.out.println("[仿真] 无在线会话，市场停止在当期（登录后从停住的地方继续）");
            }
            return;
        }
        if (marketPaused) {
            marketPaused = false;
            System.out.println("[仿真] 有用户登录，市场恢复磋商");
        }
        publishDueRealNews();
        try {
            // v2.0：价格只来自三个 AI 的买卖——优先采用上一期磋商期间的成交价，
            // 无成交时取三 AI 订单簿买卖中价；随后清空本期成交采集区
            for (String symbol : config.symbols) {
                simulation.setExternalPrice(symbol, negotiatedPrice(symbol));
            }
            pendingTradePrices.clear();
            pendingTradeVolumes.clear();
            simulation.step(++tickCounter);
            // 磋商价沉淀为 1 分钟 K 线（每 60 期自动换一根新蜡烛）
            for (String symbol : config.symbols) {
                sessionMarket.onPrice(symbol, simulation.getPrice(symbol));
            }
            for (Runnable listener : tickListeners) {
                try {
                    listener.run();
                } catch (RuntimeException ignored) {
                    // 单个面板刷新失败不影响其他面板
                }
            }
        } catch (RuntimeException e) {
            System.err.println("[Simulation] tick 异常: " + e.getMessage());
        }
    }

    /**
     * 磋商定价：上一期若有成交 → 用成交价；否则用三 AI 挂单的买卖中价
     * （仅统计三种性格 AI 的挂单，用户挂单不影响磋商价）。
     * 单期移动限幅 ±1%，避免瞬时冲击过大。返回取整到 0.01 的价格。
     */
    private double negotiatedPrice(String symbol) {
        double current = simulation.getPrice(symbol);
        Double tradePrice = pendingTradePrices.get(symbol);
        double target;
        if (tradePrice != null) {
            target = tradePrice;
        } else {
            double bestBid = Double.NaN;
            double bestAsk = Double.NaN;
            for (String personality : PERSONALITIES) {
                for (Order order : simulation.openOrdersOf(personality + "-" + symbol)) {
                    if (order.getSide() == Side.BUY) {
                        bestBid = Double.isNaN(bestBid) ? order.getPrice()
                                : Math.max(bestBid, order.getPrice());
                    } else {
                        bestAsk = Double.isNaN(bestAsk) ? order.getPrice()
                                : Math.min(bestAsk, order.getPrice());
                    }
                }
            }
            if (!Double.isNaN(bestBid) && !Double.isNaN(bestAsk)) {
                target = (bestBid + bestAsk) / 2;
            } else if (!Double.isNaN(bestBid)) {
                target = bestBid * 1.001;        // 只有买盘：隐含卖盘上浮 0.1%
            } else if (!Double.isNaN(bestAsk)) {
                target = bestAsk * 0.999;        // 只有卖盘：隐含买盘下浮 0.1%
            } else {
                target = current;
            }
        }
        double lo = current * 0.99;
        double hi = current * 1.01;
        target = Math.min(hi, Math.max(lo, target));
        // 日内涨跌停带（A 股真实规则）：主板 ±10%，创业板/科创板 ±20%，参考价 = 昨开初值。
        // 防止新闻踩踏把磋商价砸到 -40% 之类的失真深度；跌停后由三AI的反弹仓/回补逻辑接管。
        double limitPct = symbol.startsWith("300") || symbol.startsWith("688") ? 0.20 : 0.10;
        double seed = sessionMarket.seed(symbol);
        target = Math.min(seed * (1 + limitPct), Math.max(seed * (1 - limitPct), target));
        return Math.round(target * 100) / 100.0;
    }

    /** 成交回调（仿真结算线程 = FX 线程）：喂给磋商定价、K 线成交量与交易大厅记录 */
    private void onTrade(Trade trade) {
        pendingTradePrices.put(trade.getSymbol(), trade.getPrice());
        pendingTradeVolumes.merge(trade.getSymbol(), trade.getQuantity(), Integer::sum);
        if (auctionTradesPending > 0) {
            // 开盘集合竞价的成交不纳入分钟成交量统计（否则「放量」信号被首分钟灌水）
            auctionTradesPending--;
        } else {
            sessionMarket.onTrade(trade.getSymbol(), trade.getPrice(), trade.getQuantity());
        }
        String time = TIME.format(trade.getTimestamp());
        String line = String.format("%s %s %s买入 %d股 @%.2f（卖方：%s）",
                time, trade.getSymbol(), shortName(trade.getBuyTrader()),
                trade.getQuantity(), trade.getPrice(), shortName(trade.getSellTrader()));
        tradeHistory.add(0, line);
        if (tradeHistory.size() > 400) {
            tradeHistory.remove(tradeHistory.size() - 1);
        }
        System.out.println("[Trade] " + line);
    }

    /** 交易者名展示：人工账户显示账户名（如 Trader01 → trader）；AI 席位去掉标的后缀；虚拟流动性特殊标注 */
    private String shortName(String trader) {
        if (trader == null || trader.equals("LIQUIDITY_POOL")) {
            return "虚拟流动性";
        }
        String username = authService.usernameOfTrader(trader);
        if (!username.equals(trader)) {
            return username;
        }
        int dash = trader.indexOf('-');
        return dash > 0 ? trader.substring(0, dash) : trader;
    }

    // ---------------- 会话与互踢 ----------------

    private void showLogin(String message) {
        LoginView loginView = new LoginView(authService, (username, password) -> onLogin(username, password), message);
        primaryStage.setScene(loginView.getScene());
        primaryStage.setTitle("登录 - 多智能体金融模拟平台");
    }

    private void onLogin(String username, String password) {
        Session session = authService.login(username, password);
        if (session == null) {
            showLogin("用户名或密码错误");
            return;
        }
        User user = session.getUser();
        // 互踢：该账号再次登录时旧会话立即失效并被跳回登录页
        session.setInvalidListener(() -> Platform.runLater(() -> onKicked(user)));

        if (user.isAdmin()) {
            AdminConsoleView view = new AdminConsoleView(this, session);
            view.show();
        } else {
            UserTerminalView view = new UserTerminalView(this, ensureTerminalAgent(user), session);
            view.show();
        }
        primaryStage.hide();
    }

    private void onKicked(User user) {
        System.out.println("[Auth] " + user.getUsername() + " 被踢下线");
        showLogin("您的账号已在其他终端登录，当前会话已失效");
        primaryStage.show();
        primaryStage.toFront();
    }

    public void logout(Session session) {
        logoutWithChoice(session, true);
    }

    /**
     * v2.2 退出登录：弹窗确认后调用。
     * keepData=true → 把三AI磋商市场整体封存（K线走势、三AI 持仓现金、即时成交记录、
     * 最新价格、新闻上下文）到 data/market-save.txt，你的账户同时封存到 data/user-states/；
     * 下次登录/启动在之前数据的基础上继续。
     * keepData=false → 删除全部存档，整个市场重新开始（三AI 重新集合竞价、K线清空、账户重置）。
     */
    public void logoutWithChoice(Session session, boolean keepData) {
        String username = session.getUser().getUsername();
        String traderName = session.getUser().getTraderName();
        if (keepData) {
            saveMarketSnapshot();
            archiveActive = true;
            Account account = simulation.getAccount(traderName);
            if (account != null) {
                accountStateStore.save(username, account);
            }
            System.out.println("[封存] 已保留 " + username + " 的九AI磋商市场数据（K线/九AI持仓/成交记录/价格），下次登录继续");
        } else {
            marketStore.delete();
            accountStateStore.delete(username);
            resetWholeMarket();
            archiveActive = false;
            System.out.println("[封存] " + username + " 选择不保留，九AI磋商市场已重置（重新集合竞价，从昨开重新开始）");
        }
        authService.logout(session);
        Platform.runLater(() -> {
            showLogin(keepData
                    ? "已安全退出，市场已封存并停止在当期（登录后继续）"
                    : "已安全退出，市场已重置（登录后从头开始）");
            primaryStage.show();
        });
    }

    /** v2.2 封存三AI磋商市场快照（K线/三AI账户/成交记录/价格/新闻） */
    private void saveMarketSnapshot() {
        if (simulation == null || sessionMarket == null) {
            return;
        }
        List<String> traders = new ArrayList<>();
        for (String symbol : config.symbols) {
            for (String personality : PERSONALITIES) {
                traders.add(personality + "-" + symbol);
            }
        }
        MarketSnapshotStore.Snapshot snapshot = MarketArchivist.capture(
                simulation, sessionMarket, List.of(config.symbols), traders, tradeHistory);
        marketStore.save(snapshot);
    }

    /**
     * v2.2 「不保留，重新开始」：整个三AI磋商市场重置——
     * 撤掉全部在途挂单（三AI + 已登录用户）、全部账户回到初始 10 万现金空仓零统计、
     * AI 策略内部状态清零、价格与涨跌停参考价回到昨开初值、K线与量能清空、
     * 成交记录与新闻清空，最后重新集合竞价分筹。
     */
    private void resetWholeMarket() {
        for (String symbol : config.symbols) {
            for (String personality : PERSONALITIES) {
                for (Order order : new ArrayList<>(simulation.openOrdersOf(personality + "-" + symbol))) {
                    simulation.cancelOrder(order);
                }
            }
        }
        for (UserTerminalAgent terminal : terminalAgents.values()) {
            for (Order order : new ArrayList<>(simulation.openOrdersOf(terminal.getName()))) {
                simulation.cancelOrder(order);
            }
        }
        for (Account account : simulation.getAccounts().values()) {
            account.restoreState(config.initialCash, Map.of(), Map.of(), 0, 0, 0);
        }
        simulation.resetAgents();
        Map<String, Double> seeds = sessionMarket.seeds();
        for (String symbol : config.symbols) {
            double seed = seeds.getOrDefault(symbol, 10.0);
            simulation.resetPriceTo(symbol, seed);
            simulation.setExternalPrice(symbol, seed);
            sessionMarket.reset(symbol);
        }
        sessionMarket.restoreClock();
        simulation.clearSymbolNews();
        tradeHistory.clear();
        pendingTradePrices.clear();
        pendingTradeVolumes.clear();
        runOpeningAuction(seeds);
        scheduledNews.clear();          // v2.4：市场重置 = 重开新盘，重新接入前一天真实新闻
        realNewsIndex = 0;
        loadRealNews();
    }

    /**
     * 应用关闭：若处于「保留数据」模式，把最新市场状态与已封存用户再存档一次
     * （退出登录之后继续发生的三AI磋商也不丢），然后停止时钟并退出。
     */
    @Override
    public void stop() {
        if (archiveActive) {
            try {
                saveMarketSnapshot();
                for (Map.Entry<String, UserTerminalAgent> entry : terminalAgents.entrySet()) {
                    if (accountStateStore.hasSave(entry.getKey())) {
                        Account account = simulation.getAccount(entry.getValue().getName());
                        if (account != null) {
                            accountStateStore.save(entry.getKey(), account);
                        }
                    }
                }
                System.out.println("[封存] 应用关闭，最新市场状态已封存");
            } catch (RuntimeException e) {
                System.err.println("[封存] 关闭时存档失败: " + e.getMessage());
            }
        }
        if (clock != null) {
            clock.stop();
        }
        Platform.exit();
    }

    /** 是否已有该用户的封存数据（退出确认弹窗提示用） */
    public boolean hasSavedState(String username) {
        return accountStateStore.hasSave(username);
    }

    /** 当前总权益 = 现金 + 各标的持仓按现价折算（退出确认弹窗展示用） */
    public double accountEquity(Session session) {
        Account account = simulation.getAccount(session.getUser().getTraderName());
        return account == null ? 0 : account.equity(simulation.getPrices());
    }

    /** 三AI磋商市场摘要文本（v2.2 退出确认弹窗展示用）：K线根数 / 成交记录条数 */
    public String marketSummary() {
        int candleCount = sessionMarket == null ? 0
                : sessionMarket.candles(config.getSymbol()).size();
        return String.format("三AI磋商市场：%d 根 1 分钟 K 线、%d 条即时成交记录、三AI 持仓现金全量",
                candleCount, tradeHistory.size());
    }

    /** 账户摘要文本（v2.1 退出确认弹窗展示用） */
    public String accountSummary(Session session) {
        Account account = simulation.getAccount(session.getUser().getTraderName());
        if (account == null) {
            return "（账户未注册）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("总权益 %.2f 元（现金 %.2f 元", account.equity(simulation.getPrices()),
                account.getCash()));
        Map<String, Integer> positions = account.getPositions();
        if (positions.isEmpty()) {
            sb.append("，空仓）");
        } else {
            for (Map.Entry<String, Integer> entry : positions.entrySet()) {
                sb.append(String.format("，%s %d 股", entry.getKey(), entry.getValue()));
            }
            sb.append("）");
        }
        sb.append(String.format("；已实现 %.2f，手续费 %.2f，成交 %d 笔",
                account.getRealizedPnl(), account.getTotalFees(), account.getTradeCount()));
        return sb.toString();
    }

    /**
     * 为登录用户准备交易账户：同名 Agent 只注册一次，避免重复开户。
     * AI 托管复用同一个账户（UserTerminalAgent 内部切换值机方）。
     * 以动态绑定注册：每期按用户在界面上选中的股票交易。
     * v2.1：首次开户后尝试恢复该账号的封存数据（上次退出登录时选择「保留」）。
     */
    public UserTerminalAgent ensureTerminalAgent(User user) {
        return terminalAgents.computeIfAbsent(user.getUsername(), key -> {
            UserTerminalAgent agent = new UserTerminalAgent(user.getTraderName(), llmClient,
                    config.initialCash, config.initialPrice);
            agent.setTradingSymbol(config.getSymbol());
            simulation.addAgent(agent, null);
            // 封存恢复：把上次保存的现金/持仓/盈亏覆盖到新账户
            Account account = simulation.getAccount(agent.getName());
            accountStateStore.load(user.getUsername()).ifPresent(state -> {
                if (account == null) {
                    return;
                }
                Map<String, Integer> positions = new java.util.HashMap<>();
                Map<String, Double> avgCosts = new java.util.HashMap<>();
                for (Map.Entry<String, double[]> entry : state.positions().entrySet()) {
                    positions.put(entry.getKey(), (int) entry.getValue()[0]);
                    avgCosts.put(entry.getKey(), entry.getValue()[1]);
                }
                account.restoreState(state.cash(), positions, avgCosts,
                        state.realizedPnl(), state.totalFees(), state.tradeCount());
                System.out.println("[封存恢复] " + user.getUsername() + " 已恢复 " + state.savedAt()
                        + " 的存档：现金 " + String.format("%.2f", state.cash())
                        + "，持仓 " + positions + "，已成交 " + state.tradeCount() + " 笔");
            });
            return agent;
        });
    }

    // ---------------- 交易能力（受权限保护） ----------------

    /**
     * 用户下单结果：filled=已成交数量，avgFillPrice=成交量加权均价，
     * remaining=未成交剩余数量，resting=剩余部分是否已挂入订单簿（限价单）。
     * filled=0 且 resting=false 表示被风控/熔断拒单。
     */
    public record OrderResult(int filled, double avgFillPrice, int remaining, boolean resting) {}

    public OrderResult placeUserOrder(Session session, String symbol, Side side, OrderType type, int quantity, double price) {
        authService.requireValid(session);
        String traderName = session.getUser().getTraderName();
        Order order = new Order(symbol, side, type, price, quantity, traderName);
        List<com.trading.model.Trade> trades = simulation.submitOrder(order);
        // 人工下单同样计入画像统计，AI 托管接管后能看到用户真实的操作习惯
        UserTerminalAgent terminal = terminalAgents.get(session.getUser().getUsername());
        if (terminal != null) {
            terminal.getCustodyAgent().recordManualOrder(order);
        }
        int filled = 0;
        double notional = 0;
        for (com.trading.model.Trade trade : trades) {
            filled += trade.getQuantity();
            notional += trade.getPrice() * trade.getQuantity();
        }
        int remaining = Math.max(0, order.getQuantity());
        boolean resting = remaining > 0 && simulation.openOrdersOf(traderName).contains(order);
        System.out.println("[Order] " + traderName + " " + symbol + " " + side + " " + quantity
                + " → 成交 " + filled + " 股" + (resting ? "，剩余 " + remaining + " 股挂单" : ""));
        return new OrderResult(filled, filled > 0 ? notional / filled : 0, remaining, resting);
    }

    /** 用户切换交易标的（选股联动：AI 托管决策也随选股切换） */
    public void setTradingSymbol(Session session, String symbol) {
        authService.requireValid(session);
        ensureTerminalAgent(session.getUser()).setTradingSymbol(symbol);
    }

    /** 用户撤掉自己未成交挂单 */
    public int cancelMyOrders(Session session) {
        authService.requireValid(session);
        String traderName = session.getUser().getTraderName();
        List<Order> orders = new ArrayList<>(simulation.openOrdersOf(traderName));
        int cancelled = 0;
        for (Order order : orders) {
            if (simulation.cancelOrder(order)) {
                cancelled++;
            }
        }
        return cancelled;
    }

    /** 切换 AI 托管 */
    public void setAiManaged(Session session, boolean managed) {
        authService.requireValid(session);
        ensureTerminalAgent(session.getUser()).setAiManaged(managed);
    }

    public boolean isAiManaged(Session session) {
        return ensureTerminalAgent(session.getUser()).isAiManaged();
    }

    /** 导出当前用户的决策记录为 CSV */
    public Path exportUserCsv(Session session) throws IOException {
        authService.requireValid(session);
        String traderName = session.getUser().getTraderName();
        List<Decision> decisions = simulation.getDecisions(traderName);
        Path file = Paths.get("data", traderName + "_decisions.csv");
        Files.createDirectories(file.getParent());
        List<String> lines = new ArrayList<>();
        lines.add("tick,time,agent,action,quantity,confidence,reason");
        int index = 0;
        for (Decision decision : decisions) {
            lines.add(String.join(",",
                    String.valueOf(index++),
                    decision.getTimestamp().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                    decision.getAgentName(),
                    String.valueOf(decision.getAction()),
                    String.valueOf(decision.getQuantity()),
                    String.format("%.2f", decision.getConfidence()),
                    csvEscape(decision.getReason())));
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
        return file;
    }

    private String csvEscape(String text) {
        String value = text == null ? "" : text.replace("\"", "\"\"");
        return "\"" + value + "\"";
    }

    // ---------------- 管理员专属能力 ----------------

    /** 人工发布新闻：仅管理员可用 */
    public NewsItem publishNews(Session session, String content) {
        authService.requireAdmin(session);
        return simulation.injectNews(content);
    }

    /** 随机新闻自动发布：本质上切换 NewsEngine 的发布概率 */
    public void setAutoNews(Session session, boolean enabled) {
        authService.requireAdmin(session);
        simulation.getNewsEngine().setProbability(enabled ? 0.30 : 0.0);
    }

    public double getAutoNewsProbability() {
        return simulation.getNewsEngine().getProbability();
    }

    // ---------------- 面板数据查询 ----------------

    /** v2.7：当前在线用户会话，供交易大厅把用户账户与九AI同列展示 */
    public Collection<Session> onlineSessions() {
        return authService.onlineSessions();
    }

    public Map<String, Account> getAccounts() {
        return simulation.getAccounts();
    }

    public MarketSimulation getSimulation() {
        return simulation;
    }

    public SimulationConfig getConfig() {
        return config;
    }

    public double getPrice() {
        return simulation.getPrice();
    }

    public double getPrice(String symbol) {
        return simulation.getPrice(symbol);
    }

    public Map<String, Double> getPrices() {
        return simulation.getPrices();
    }

    public String[] getSymbols() {
        return simulation.getSymbols();
    }

    /** 九AI 席位名（三性格 × 各 3 账户，如 保守派1…偏好派3），供交易大厅逐席位展示 */
    public String[] getAiPersonalities() {
        return PERSONALITIES;
    }

    /** 某标的的磋商 K 线（1 分钟蜡烛，由三 AI 买卖决定；首期前为空） */
    public List<SessionMarket.Candle> getSessionCandles(String symbol) {
        return sessionMarket == null ? List.of() : sessionMarket.candles(symbol);
    }

    /** 某标的价格初值（前一天开盘价，K 线涨幅基准） */
    public double getSeedPrice(String symbol) {
        return sessionMarket == null ? getPrice(symbol) : sessionMarket.seed(symbol);
    }

    /** 某标的的公司名称 */
    public String getStockName(String symbol) {
        return STOCK_NAMES.getOrDefault(symbol, symbol);
    }

    /** 三 AI 交易大厅的即时交易记录（最新在前） */
    public List<String> getTradeHistory() {
        return List.copyOf(tradeHistory);
    }

    public boolean isHalted() {
        return simulation.isHalted();
    }

    public void addTickListener(Runnable listener) {
        tickListeners.add(listener);
    }

    public void removeTickListener(Runnable listener) {
        tickListeners.remove(listener);
    }

    public void addNewsListener(NewsListener listener) {
        newsListeners.add(listener);
    }

    public void removeNewsListener(NewsListener listener) {
        newsListeners.remove(listener);
    }

    public NewsEngine getNewsEngine() {
        return simulation.getNewsEngine();
    }

    public AuthService getAuthService() {
        return authService;
    }

    public LLMClient getLlmClient() {
        return llmClient;
    }
}
