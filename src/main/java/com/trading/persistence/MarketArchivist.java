package com.trading.persistence;

import com.trading.account.Account;
import com.trading.market.NewsItem;
import com.trading.market.SessionMarket;
import com.trading.simulation.MarketSimulation;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 三 AI 磋商市场的封存 / 恢复编排（v2.2，无 JavaFX 依赖，可无头验证）：
 * <ul>
 *   <li>{@link #capture}：把市场现状（K 线、量能、价格、三 AI 账户、成交记录、新闻）打包成快照；</li>
 *   <li>{@link #restore}：把快照整体覆盖到另一个（或重启后的）市场实例，在之前数据的基础上继续。</li>
 * </ul>
 * 账户部分只覆盖「交易者名单」里的账户（三 AI 与各登录用户），其余账户不受影响；
 * 用户自己的账户由 {@link AccountStateStore} 按账号单独封存。
 */
public final class MarketArchivist {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private MarketArchivist() {
    }

    /** 采集市场快照（调用方保证：市场不再推进或单线程采集） */
    public static MarketSnapshotStore.Snapshot capture(MarketSimulation sim, SessionMarket market,
                                                       Collection<String> symbols,
                                                       Collection<String> traders,
                                                       List<String> tradeHistory) {
        Map<String, Double> seeds = new LinkedHashMap<>(market.seeds());
        Map<String, Double> prices = new LinkedHashMap<>();
        for (String symbol : symbols) {
            prices.put(symbol, sim.getPrice(symbol));
        }
        Map<String, List<SessionMarket.Candle>> candles = new LinkedHashMap<>();
        Map<String, List<Double>> buckets = new LinkedHashMap<>();
        Map<String, Double> curNotional = new LinkedHashMap<>();
        Map<String, Integer> curShares = new LinkedHashMap<>();
        Map<String, Integer> candleMinutes = new LinkedHashMap<>();
        for (String symbol : symbols) {
            candles.put(symbol, market.candles(symbol));
            buckets.put(symbol, market.notionalBuckets(symbol));
            curNotional.put(symbol, market.currentNotionalOf(symbol));
            curShares.put(symbol, market.currentSharesOf(symbol));
            candleMinutes.put(symbol, market.candleMinuteOf(symbol));
        }
        Map<String, double[]> aiAccounts = new LinkedHashMap<>();
        Map<String, Map<String, double[]>> aiPositions = new LinkedHashMap<>();
        for (String trader : traders) {
            Account account = sim.getAccount(trader);
            if (account == null) {
                continue;
            }
            aiAccounts.put(trader, new double[] { account.getCash(), account.getRealizedPnl(),
                    account.getTotalFees(), account.getTradeCount() });
            Map<String, double[]> positions = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> entry : account.getPositions().entrySet()) {
                if (entry.getValue() != 0) {
                    positions.put(entry.getKey(),
                            new double[] { entry.getValue(), account.getAvgCost(entry.getKey()) });
                }
            }
            aiPositions.put(trader, positions);
        }
        Map<String, String[]> news = new LinkedHashMap<>();
        for (Map.Entry<String, NewsItem> entry : sim.getNewsBySymbol().entrySet()) {
            news.put(entry.getKey(), new String[] { entry.getValue().getHeadline(),
                    String.valueOf(entry.getValue().getImpact()) });
        }
        return new MarketSnapshotStore.Snapshot(LocalDateTime.now().format(FMT), seeds, prices,
                candles, buckets, curNotional, curShares, candleMinutes, aiAccounts, aiPositions,
                new ArrayList<>(tradeHistory), news);
    }

    /** 把快照整体恢复到市场实例（价格/K 线/量能/三 AI 账户/新闻；账户需已注册开户） */
    public static void restore(MarketSimulation sim, SessionMarket market,
                               MarketSnapshotStore.Snapshot s) {
        // 时钟对齐：新蜡烛的分钟序号从当前墙钟重算，接在存档 K 线之后继续生长
        market.restoreClock();
        for (Map.Entry<String, Double> seedEntry : s.seeds().entrySet()) {
            String symbol = seedEntry.getKey();
            double price = s.prices().getOrDefault(symbol, seedEntry.getValue());
            market.restore(symbol, seedEntry.getValue(),
                    s.candles().getOrDefault(symbol, List.of()),
                    s.notionalBuckets().getOrDefault(symbol, List.of()),
                    s.currentNotional().getOrDefault(symbol, 0.0),
                    s.currentShares().getOrDefault(symbol, 0),
                    s.candleMinutes().getOrDefault(symbol, -1));
            sim.resetPriceTo(symbol, price);
        }
        for (Map.Entry<String, double[]> entry : s.aiAccounts().entrySet()) {
            Account account = sim.getAccount(entry.getKey());
            if (account == null) {
                continue;
            }
            Map<String, Integer> positions = new HashMap<>();
            Map<String, Double> avgCosts = new HashMap<>();
            for (Map.Entry<String, double[]> posEntry
                    : s.aiPositions().getOrDefault(entry.getKey(), Map.of()).entrySet()) {
                positions.put(posEntry.getKey(), (int) posEntry.getValue()[0]);
                avgCosts.put(posEntry.getKey(), posEntry.getValue()[1]);
            }
            double[] values = entry.getValue();
            account.restoreState(values[0], positions, avgCosts, values[1], values[2], (int) values[3]);
        }
        Map<String, NewsItem> news = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> entry : s.news().entrySet()) {
            try {
                news.put(entry.getKey(), new NewsItem(entry.getValue()[0],
                        Double.parseDouble(entry.getValue()[1]), entry.getKey()));
            } catch (NumberFormatException ignored) {
                // 单条新闻损坏不影响整体恢复
            }
        }
        sim.restoreSymbolNews(news);
    }
}
