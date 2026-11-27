package com.trading.market;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一次性「昨开价」取数（v2.0 三 AI 磋商模式的初值来源）：
 * 启动时向腾讯日 K 接口拉取每个标的上一交易日（严格早于今天的最后一根日 K）
 * 的开盘价，作为三 AI 磋商市场的价格初值。
 *
 * <p>只取一次、只取开盘价，不参与任何实时刷新——v2.0 已删除全部实时行情爬取，
 * 之后的价格完全由三个性格 AI 的买卖订单决定。网络失败时退回内置常量
 * （2026-11-10 五家公司开盘价快照，保证离线可演示）。
 */
public final class OpenSeedFetcher {

    /** 离线兜底：2026-11-10（前一交易日）五家公司开盘价 */
    private static final Map<String, Double> FALLBACK = Map.of(
            "600519", 1438.23,   // 贵州茅台
            "600000", 10.06,     // 浦发银行
            "300750", 253.11,    // 宁德时代
            "002594", 84.80,     // 比亚迪
            "688981", 110.61);   // 中芯国际

    /** 日 K 行：["2026-11-10","1438.230","…","…","…","…"]，第 2 个字段为开盘价 */
    private static final Pattern ROW = Pattern.compile(
            "\"(\\d{4}-\\d{2}-\\d{2})\",\"([\\d.]+)\",\"[\\d.]+\",\"[\\d.]+\",\"[\\d.]+\",\"[\\d.]+\"");

    private OpenSeedFetcher() {}

    /** 拉取全部标的的昨开价；单标的失败时该标的退回内置常量 */
    public static Map<String, Double> fetchAll(List<String> symbols) {
        Map<String, Double> result = new LinkedHashMap<>();
        LocalDate today = LocalDate.now();
        for (String symbol : symbols) {
            Double open = fetchOne(symbol, today);
            result.put(symbol, open != null ? open : FALLBACK.getOrDefault(symbol, 10.0));
        }
        return result;
    }

    private static Double fetchOne(String symbol, LocalDate today) {
        String apiCode = (symbol.startsWith("6") ? "sh" : "sz") + symbol;
        String url = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param="
                + apiCode + ",day,,,16,qfq";
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line);
                }
                return parseLastOpenBefore(body.toString(), today);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** 从日 K JSON 里找出严格早于今天、日期最晚的一根的开盘价 */
    private static Double parseLastOpenBefore(String json, LocalDate today) {
        LocalDate bestDate = null;
        Double bestOpen = null;
        Matcher matcher = ROW.matcher(json);
        while (matcher.find()) {
            try {
                LocalDate date = LocalDate.parse(matcher.group(1));
                double open = Double.parseDouble(matcher.group(2));
                if (!date.isBefore(today)) {
                    continue;
                }
                if (bestDate == null || date.isAfter(bestDate)) {
                    bestDate = date;
                    bestOpen = open;
                }
            } catch (Exception ignored) {
                // 跳过格式不符的行
            }
        }
        return bestOpen;
    }
}
