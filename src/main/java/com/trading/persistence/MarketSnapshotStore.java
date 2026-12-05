package com.trading.persistence;

import com.trading.market.SessionMarket;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 三 AI 磋商市场封存（v2.2 退出登录「保留数据」= 保留 AI 磋商数据）：
 * 把整个市场快照（K 线、三 AI 账户、价格、成交记录、新闻）落盘到
 * {@code data/market-save.txt}，下次登录/启动时整体恢复，在之前数据的基础上继续。
 *
 * <p>文件为 UTF-8 明文 key=value 行（人可读、可手工核对）：
 * <pre>
 * savedAt=2026-11-12 00:45:29
 * seed.600519=1445.0
 * price.600519=1428.53
 * candle.600519=202611120930,1445.0,1445.0,1445.0,1445.0,19.0
 * notional.600519=12345.67,9876.5
 * curNotional.600519=234.5
 * curShares.600519=3
 * candleMinute.600519=5
 * ai.保守派-600519=96446.67,-649.19,53.12,113
 * aipos.保守派-600519.600519=3,1440.87
 * trade.0=00:45:29 600519 保守派买入 3股 @1445.00（卖方：虚拟流动性）
 * news.600519=贵州茅台高管减持部分股份，市场情绪谨慎|-0.89
 * </pre>
 */
public class MarketSnapshotStore {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path file;

    public MarketSnapshotStore() {
        this(Paths.get("data", "market-save.txt"));
    }

    public MarketSnapshotStore(Path file) {
        this.file = file;
    }

    /**
     * 市场快照（纯数据）：
     * <ul>
     *   <li>{@code candles} 等按标的索引；{@code aiAccounts} 值 = {现金, 已实现, 手续费, 成交笔数}；
     *       {@code aiPositions} 值 = 标的 → {数量, 持仓均价}；{@code news} 值 = {标题, impact}</li>
     * </ul>
     */
    public record Snapshot(String savedAt,
                           Map<String, Double> seeds,
                           Map<String, Double> prices,
                           Map<String, List<SessionMarket.Candle>> candles,
                           Map<String, List<Double>> notionalBuckets,
                           Map<String, Double> currentNotional,
                           Map<String, Integer> currentShares,
                           Map<String, Integer> candleMinutes,
                           Map<String, double[]> aiAccounts,
                           Map<String, Map<String, double[]>> aiPositions,
                           List<String> tradeHistory,
                           Map<String, String[]> news) {}

    /** 封存：把市场快照写入存档文件（覆盖旧档） */
    public synchronized void save(Snapshot s) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("savedAt=").append(s.savedAt()).append('\n');
            for (Map.Entry<String, Double> entry : s.seeds().entrySet()) {
                sb.append("seed.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            for (Map.Entry<String, Double> entry : s.prices().entrySet()) {
                sb.append("price.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            for (Map.Entry<String, List<SessionMarket.Candle>> entry : s.candles().entrySet()) {
                for (SessionMarket.Candle candle : entry.getValue()) {
                    sb.append("candle.").append(entry.getKey()).append('=')
                            .append(candle.time()).append(',')
                            .append(candle.open()).append(',')
                            .append(candle.high()).append(',')
                            .append(candle.low()).append(',')
                            .append(candle.close()).append(',')
                            .append(candle.volume()).append('\n');
                }
            }
            for (Map.Entry<String, List<Double>> entry : s.notionalBuckets().entrySet()) {
                sb.append("notional.").append(entry.getKey()).append('=');
                sb.append(join(entry.getValue()));
                sb.append('\n');
            }
            for (Map.Entry<String, Double> entry : s.currentNotional().entrySet()) {
                sb.append("curNotional.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            for (Map.Entry<String, Integer> entry : s.currentShares().entrySet()) {
                sb.append("curShares.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            for (Map.Entry<String, Integer> entry : s.candleMinutes().entrySet()) {
                sb.append("candleMinute.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
            for (Map.Entry<String, double[]> entry : s.aiAccounts().entrySet()) {
                sb.append("ai.").append(entry.getKey()).append('=').append(join(entry.getValue())).append('\n');
            }
            for (Map.Entry<String, Map<String, double[]>> agentEntry : s.aiPositions().entrySet()) {
                for (Map.Entry<String, double[]> posEntry : agentEntry.getValue().entrySet()) {
                    sb.append("aipos.").append(agentEntry.getKey()).append('.')
                            .append(posEntry.getKey()).append('=')
                            .append(posEntry.getValue()[0]).append(',')
                            .append(posEntry.getValue()[1]).append('\n');
                }
            }
            int tradeIndex = 0;
            for (String line : s.tradeHistory()) {
                sb.append("trade.").append(tradeIndex++).append('=').append(line).append('\n');
            }
            for (Map.Entry<String, String[]> entry : s.news().entrySet()) {
                sb.append("news.").append(entry.getKey()).append('=')
                        .append(entry.getValue()[0]).append('|').append(entry.getValue()[1]).append('\n');
            }
            SnapshotFile.replace(file, sb);
        } catch (IOException e) {
            throw new UncheckedIOException("封存市场数据失败: " + file, e);
        }
    }

    /** 读取存档；无存档或存档损坏返回 empty（宁可当新市场，也不恢复出残缺数据） */
    public synchronized Optional<Snapshot> load() {
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            String savedAt = "";
            Map<String, Double> seeds = new LinkedHashMap<>();
            Map<String, Double> prices = new LinkedHashMap<>();
            Map<String, List<SessionMarket.Candle>> candles = new LinkedHashMap<>();
            Map<String, List<Double>> buckets = new LinkedHashMap<>();
            Map<String, Double> curNotional = new LinkedHashMap<>();
            Map<String, Integer> curShares = new LinkedHashMap<>();
            Map<String, Integer> candleMinutes = new LinkedHashMap<>();
            Map<String, double[]> aiAccounts = new LinkedHashMap<>();
            Map<String, Map<String, double[]>> aiPositions = new LinkedHashMap<>();
            List<String> tradeHistory = new ArrayList<>();
            Map<String, String[]> news = new LinkedHashMap<>();
            for (String line : lines) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                if (key.equals("savedAt")) {
                    savedAt = value;
                } else if (key.startsWith("seed.")) {
                    seeds.put(key.substring("seed.".length()), Double.parseDouble(value));
                } else if (key.startsWith("price.")) {
                    prices.put(key.substring("price.".length()), Double.parseDouble(value));
                } else if (key.startsWith("candle.")) {
                    String symbol = key.substring("candle.".length());
                    String[] parts = value.split(",");
                    candles.computeIfAbsent(symbol, k -> new ArrayList<>()).add(new SessionMarket.Candle(
                            parts[0], Double.parseDouble(parts[1]), Double.parseDouble(parts[2]),
                            Double.parseDouble(parts[3]), Double.parseDouble(parts[4]),
                            Double.parseDouble(parts[5])));
                } else if (key.startsWith("notional.")) {
                    buckets.put(key.substring("notional.".length()), parseDoubles(value));
                } else if (key.startsWith("curNotional.")) {
                    curNotional.put(key.substring("curNotional.".length()), Double.parseDouble(value));
                } else if (key.startsWith("curShares.")) {
                    curShares.put(key.substring("curShares.".length()), Integer.parseInt(value));
                } else if (key.startsWith("candleMinute.")) {
                    candleMinutes.put(key.substring("candleMinute.".length()), Integer.parseInt(value));
                } else if (key.startsWith("aipos.")) {
                    String rest = key.substring("aipos.".length());
                    int dot = rest.lastIndexOf('.');
                    String trader = rest.substring(0, dot);
                    String symbol = rest.substring(dot + 1);
                    String[] parts = value.split(",");
                    aiPositions.computeIfAbsent(trader, k -> new LinkedHashMap<>())
                            .put(symbol, new double[] { Double.parseDouble(parts[0]),
                                    Double.parseDouble(parts[1]) });
                } else if (key.startsWith("ai.")) {
                    double[] account = parseDoubleArray(value);
                    if (account.length < 4) {
                        throw new IllegalArgumentException("缺少 AI 账户字段");
                    }
                    aiAccounts.put(key.substring("ai.".length()), account);
                } else if (key.startsWith("trade.")) {
                    tradeHistory.add(value);
                } else if (key.startsWith("news.")) {
                    int bar = value.lastIndexOf('|');
                    if (bar > 0) {
                        news.put(key.substring("news.".length()),
                                new String[] { value.substring(0, bar), value.substring(bar + 1) });
                    }
                }
            }
            if (savedAt.isEmpty() || seeds.isEmpty()) {
                System.err.println("[封存] 市场存档缺少 savedAt/seed 字段，视为损坏: " + file);
                return Optional.empty();
            }
            return Optional.of(new Snapshot(savedAt, seeds, prices, candles, buckets, curNotional,
                    curShares, candleMinutes, aiAccounts, aiPositions, tradeHistory, news));
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException e) {
            System.err.println("[封存] 市场存档损坏，忽略: " + file + " (" + e.getMessage() + ")");
            return Optional.empty();
        }
    }

    /** 删除存档（选择「不保留」时调用） */
    public synchronized void delete() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("删除市场存档失败: " + file, e);
        }
    }

    /** 存档是否存在 */
    public synchronized boolean hasSave() {
        return Files.exists(file);
    }

    private static String join(double[] values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(values[i]);
        }
        return sb.toString();
    }

    private static String join(List<Double> values) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Double value : values) {
            if (!first) {
                sb.append(',');
            }
            sb.append(value);
            first = false;
        }
        return sb.toString();
    }

    private static List<Double> parseDoubles(String value) {
        List<Double> result = new ArrayList<>();
        if (value.isEmpty()) {
            return result;
        }
        for (String part : value.split(",")) {
            result.add(Double.parseDouble(part.trim()));
        }
        return result;
    }

    private static double[] parseDoubleArray(String value) {
        if (value.isEmpty()) {
            return new double[0];
        }
        String[] parts = value.split(",");
        double[] result = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            result[i] = Double.parseDouble(parts[i].trim());
        }
        return result;
    }
}
