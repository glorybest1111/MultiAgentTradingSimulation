package com.trading.agent;

import com.trading.model.Decision;
import com.trading.model.Trade;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** 一个仿真实例对应一个独立归档目录，逐笔写入 UTF-8 CSV。 */
public class DecisionLog {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path dir;
    private final String experiment;
    private final Path decisionFile;
    private final Path tradeFile;
    private long decisionCount;
    private long tradeCount;

    public DecisionLog(Path dir) {
        this(dir, "simulation");
    }

    public DecisionLog(Path dir, String experiment) {
        this.experiment = sanitize(experiment);
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        try {
            Path runs = Files.createDirectories(dir.resolve("runs"));
            this.dir = Files.createTempDirectory(runs, this.experiment + "-" + timestamp + "-");
            this.decisionFile = this.dir.resolve("decisions.csv");
            this.tradeFile = this.dir.resolve("trades.csv");
            Files.writeString(decisionFile, "experiment,tick,time,agent,action,quantity,confidence,reason,"
                    + "symbol,price,sentiment_bias,buy_budget_factor\n", StandardCharsets.UTF_8);
            Files.writeString(tradeFile, "experiment,tick,time,symbol,price,quantity,buyer,seller,reason\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建交易归档 " + dir, e);
        }
    }

    public void logDecision(int tick, Decision decision) {
        logDecision(tick, decision, null);
    }

    public synchronized void logDecision(int tick, Decision decision, MarketSnapshot snapshot) {
        List<String> row = List.of(
                experiment,
                String.valueOf(tick),
                decision.getTimestamp().format(TIME_FORMAT),
                decision.getAgentName(),
                String.valueOf(decision.getAction()),
                String.valueOf(decision.getQuantity()),
                String.format(Locale.ROOT, "%.2f", decision.getConfidence()),
                decision.getReason(),
                snapshot == null ? "" : snapshot.getSymbol(),
                snapshot == null ? "" : Double.toString(snapshot.getPrice()),
                snapshot == null ? "" : Double.toString(snapshot.getSentimentBias()),
                snapshot == null ? "" : Double.toString(snapshot.buyBudgetFactor()));
        appendCsv(decisionFile, row);
        decisionCount++;
    }

    public synchronized void logTrade(int tick, Trade trade) {
        List<String> row = List.of(
                experiment,
                String.valueOf(tick),
                trade.getTimestamp().format(TIME_FORMAT),
                trade.getSymbol(),
                Double.toString(trade.getPrice()),
                String.valueOf(trade.getQuantity()),
                trade.getBuyTrader(),
                trade.getSellTrader(),
                trade.getReason());
        appendCsv(tradeFile, row);
        tradeCount++;
    }

    public String getExperiment() {
        return experiment;
    }

    public Path getDecisionFile() {
        return decisionFile;
    }

    public Path getTradeFile() {
        return tradeFile;
    }

    public synchronized String summary() {
        try {
            long tradeBytes = Files.size(tradeFile);
            long decisionBytes = Files.size(decisionFile);
            return String.format(Locale.ROOT, "归档 %s | 成交 %d 笔 / %d B | 决策 %d 条 / %d B | 合计 %d B",
                    dir, tradeCount, tradeBytes, decisionCount, decisionBytes, tradeBytes + decisionBytes);
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取归档大小 " + dir, e);
        }
    }

    private void appendCsv(Path file, List<String> row) {
        try {
            Files.writeString(file, toCsvLine(row) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("无法写入交易归档 " + file, e);
        }
    }

    private String toCsvLine(List<String> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String cell = cells.get(i) == null ? "" : cells.get(i);
            if (cell.contains(",") || cell.contains("\"") || cell.contains("\r") || cell.contains("\n")) {
                sb.append('"').append(cell.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(cell);
            }
        }
        return sb.toString();
    }

    /** 实验名落盘为文件名前需做安全化处理 */
    private static String sanitize(String name) {
        String cleaned = name == null ? "simulation" : name.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        return cleaned.isEmpty() ? "simulation" : cleaned.toLowerCase(Locale.ROOT);
    }
}
