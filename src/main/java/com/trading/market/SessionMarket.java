package com.trading.market;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仿真盘面（v2.0 三 AI 磋商定价模式）：
 * 每个标的从「昨开价」（{@link #seed(String)}）出发，价格完全由三个性格 AI
 * （保守派 / 激进派 / 偏好派）的订单簿磋商决定（无任何外部实时行情爬取）。
 *
 * <p>本类负责两件事：
 * <ul>
 *   <li>把逐期磋商价沉淀成 1 分钟 K 线蜡烛（时间 / 开 / 高 / 低 / 收 / 量）</li>
 *   <li>维护分钟成交量统计，供 AI 做「放量 / 缩量」判断</li>
 * </ul>
 *
 * <p>仿真时钟：第一根蜡烛标注今日 09:30，每 60 期（60 秒）推进一根，
 * 与 {@code CandleStickChart} 的时间解析约定（yyyyMMddHHmm）一致。
 */
public class SessionMarket {

    /** 1 分钟 K 线蜡烛（东方财富风格同构） */
    public record Candle(String time, double open, double high, double low, double close, double volume) {}

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final int MAX_CANDLES = 480;         // 蜡烛上限：超过丢弃最旧（K 线窗口滚动）
    private static final int MAX_VOLUME_BUCKETS = 60;   // 分钟成交量桶数上限

    private final Map<String, List<Candle>> candlesBySymbol = new LinkedHashMap<>();
    private final Map<String, Double> seeds = new LinkedHashMap<>();
    /** 分钟成交额（元）桶：供「2×均量」判断，按成交额口径在不同价位股票间可比 */
    private final Map<String, Deque<Double>> minuteNotionals = new LinkedHashMap<>();
    private final Map<String, Double> currentMinuteNotional = new LinkedHashMap<>();
    /** 分钟成交股数：K 线蜡烛的成交量字段（展示口径） */
    private final Map<String, Integer> currentMinuteShares = new LinkedHashMap<>();
    /** 每个标的当前蜡烛所处的仿真分钟（分钟推进时开新蜡烛） */
    private final Map<String, Integer> candleMinutes = new LinkedHashMap<>();
    private final LocalDate sessionDate = LocalDate.now();
    private final LocalTime sessionStart = LocalTime.of(9, 30);
    private int minutesElapsed = 0;
    private int lastWallMinute = -1;

    /** 记录某标的的价格初值（前一天开盘价） */
    public synchronized void seed(String symbol, double price) {
        seeds.put(symbol, price);
    }

    /** 某标的的价格初值（前一天开盘价） */
    public synchronized double seed(String symbol) {
        return seeds.getOrDefault(symbol, 10.0);
    }

    public synchronized boolean hasSeed(String symbol) {
        return seeds.containsKey(symbol);
    }

    /** 每期调用：把当期磋商价沉淀进当前分钟蜡烛（新分钟自动开新蜡烛） */
    public synchronized void onPrice(String symbol, double price) {
        rollMinuteIfNeeded();
        putPrice(symbol, price);
    }

    /** 每笔成交调用：成交量与成交价（成交价同样计入蜡烛高低） */
    public synchronized void onTrade(String symbol, double price, int quantity) {
        rollMinuteIfNeeded();
        currentMinuteShares.merge(symbol, quantity, Integer::sum);
        currentMinuteNotional.merge(symbol, price * quantity, Double::sum);
        putPrice(symbol, price);
    }

    private void putPrice(String symbol, double price) {
        List<Candle> list = candlesBySymbol.computeIfAbsent(symbol, k -> new ArrayList<>());
        int volume = currentMinuteShares.getOrDefault(symbol, 0);
        int candleMinute = candleMinutes.getOrDefault(symbol, -1);
        if (list.isEmpty() || candleMinute != minutesElapsed) {
            // 新仿真分钟：开新蜡烛（时间戳取当前分钟）
            list.add(new Candle(timeString(minutesElapsed), price, price, price, price, volume));
            candleMinutes.put(symbol, minutesElapsed);
        } else {
            Candle last = list.get(list.size() - 1);
            list.set(list.size() - 1, new Candle(last.time(), last.open(),
                    Math.max(last.high(), price), Math.min(last.low(), price), price, volume));
        }
        if (list.size() > MAX_CANDLES) {
            list.remove(0);
        }
    }

    /** 测试/演示用：强制推进一个仿真分钟（正常运行时由墙钟驱动） */
    public synchronized void forceMinuteRoll() {
        lastWallMinute = -1;
        rollMinuteIfNeeded();
    }

    /** 墙钟分钟推进时：把已完成分钟的成交量归档，并清空当前分钟计数 */
    private void rollMinuteIfNeeded() {
        LocalDateTime now = LocalDateTime.now();
        int wallMinute = now.getHour() * 60 + now.getMinute();
        if (wallMinute == lastWallMinute) {
            return;
        }
        lastWallMinute = wallMinute;
        minutesElapsed++;
        for (String symbol : candlesBySymbol.keySet()) {
            Deque<Double> buckets = minuteNotionals.computeIfAbsent(symbol, k -> new ArrayDeque<>());
            buckets.addLast(currentMinuteNotional.getOrDefault(symbol, 0.0));
            if (buckets.size() > MAX_VOLUME_BUCKETS) {
                buckets.pollFirst();
            }
        }
        currentMinuteNotional.clear();
        currentMinuteShares.clear();
    }

    /** 当前分钟已成交额（元，供「放量」判断） */
    public synchronized double notionalThisMinute(String symbol) {
        rollMinuteIfNeeded();
        return currentMinuteNotional.getOrDefault(symbol, 0.0);
    }

    /** 最近 n 个已完成分钟的均量（元/分钟；数据不足按 0 处理） */
    public synchronized double avgNotional(String symbol, int n) {
        rollMinuteIfNeeded();
        Deque<Double> buckets = minuteNotionals.get(symbol);
        if (buckets == null || buckets.isEmpty()) {
            return 0;
        }
        int count = Math.min(n, buckets.size());
        double sum = 0;
        int index = 0;
        for (Double value : buckets) {
            if (index++ >= buckets.size() - count) {
                sum += value;
            }
        }
        return sum / count;
    }

    /** 某标的全部 1 分钟蜡烛快照（旧→新） */
    public synchronized List<Candle> candles(String symbol) {
        return List.copyOf(candlesBySymbol.getOrDefault(symbol, List.of()));
    }

    /** 全部标的价格初值快照 */
    public synchronized Map<String, Double> seeds() {
        return Map.copyOf(seeds);
    }

    // ---------------- v2.2 封存 / 恢复 / 重置 ----------------

    /** 某标的已完成分钟的成交额桶快照（封存用） */
    public synchronized List<Double> notionalBuckets(String symbol) {
        Deque<Double> buckets = minuteNotionals.get(symbol);
        return buckets == null ? List.of() : List.copyOf(buckets);
    }

    /** 某标的当前分钟已成交额（封存用，不触发分钟推进） */
    public synchronized double currentNotionalOf(String symbol) {
        return currentMinuteNotional.getOrDefault(symbol, 0.0);
    }

    /** 某标的当前分钟成交股数（封存用） */
    public synchronized int currentSharesOf(String symbol) {
        return currentMinuteShares.getOrDefault(symbol, 0);
    }

    /** 某标的当前蜡烛所在仿真分钟序号（封存用） */
    public synchronized int candleMinuteOf(String symbol) {
        return candleMinutes.getOrDefault(symbol, -1);
    }

    /**
     * 封存恢复：整体恢复某标的的 K 线蜡烛、成交量统计与分钟推进状态。
     * 新蜡烛的分钟序号由 {@link #restoreClock()} 按当前墙钟重算，
     * 下一墙钟分钟（或分钟序号不同步时）自然开新蜡烛、接在存档 K 线之后。
     */
    public synchronized void restore(String symbol, double seedPrice, List<Candle> candles,
                                     List<Double> completedMinuteNotionals, double currentNotional,
                                     int currentShares, int candleMinute) {
        seeds.put(symbol, seedPrice);
        candlesBySymbol.put(symbol, new ArrayList<>(candles));
        minuteNotionals.put(symbol, new ArrayDeque<>(completedMinuteNotionals));
        currentMinuteNotional.put(symbol, currentNotional);
        currentMinuteShares.put(symbol, currentShares);
        candleMinutes.put(symbol, candleMinute);
    }

    /**
     * 封存恢复的时钟对齐：仿真分钟序号按「今天 09:30 到现在的墙钟分钟数」重算，
     * lastWallMinute 置为当前分钟——恢复后同分钟内继续沉淀最后那根蜡烛，
     * 下一墙钟分钟开新蜡烛（跨日恢复时新蜡烛按新的一天继续追加）。
     */
    public synchronized void restoreClock() {
        long wallMinutes = java.time.Duration.between(
                LocalDateTime.of(sessionDate, sessionStart), LocalDateTime.now()).toMinutes();
        this.minutesElapsed = (int) Math.max(0, wallMinutes);
        LocalDateTime now = LocalDateTime.now();
        this.lastWallMinute = now.getHour() * 60 + now.getMinute();
    }

    /** 市场重置：清空某标的的蜡烛、成交量统计与分钟状态（保留价格初值） */
    public synchronized void reset(String symbol) {
        candlesBySymbol.remove(symbol);
        minuteNotionals.remove(symbol);
        currentMinuteNotional.remove(symbol);
        currentMinuteShares.remove(symbol);
        candleMinutes.remove(symbol);
    }

    private String timeString(int minutes) {
        return sessionDate.atTime(sessionStart).plusMinutes(minutes).format(FMT);
    }
}
