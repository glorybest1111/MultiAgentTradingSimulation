package com.trading.behavior;

import com.trading.agent.MarketMakerAgent;
import com.trading.simulation.MarketSimulation;
import com.trading.simulation.PerformanceTracker;
import com.trading.simulation.SimulationConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * 平行实验入口：四类实证行为画像同场竞赛 + 做市商开关对照。
 * 复用 {@link MarketSimulation} 的完整引擎。
 *
 * <p>运行：
 * <pre>
 *   java -cp target/classes com.trading.behavior.BehaviorExperimentMain
 * </pre>
 */
public final class BehaviorExperimentMain {

    public static void main(String[] args) {
        System.out.println("======================================================================");
        System.out.println("  Behavior-Profile Experiment  |  四类行为画像");
        System.out.println("======================================================================");
        System.out.println();

        // 实验 A：四类画像 + 做市商同场竞赛
        MarketSimulation.Result competition = runCompetition(true);
        printCompetition(competition);
        MarketSimulation.Result control = runCompetition(false);
        System.out.printf("仅切换恐惧预算规则，同种子、同新闻：开启成交 %,d 股，关闭成交 %,d 股%n",
                competition.totalVolume, control.totalVolume);
        System.out.println();

        // 实验 B：做市商开关 × 主导画像
        printMarketMakerComparison();
    }

    private static MarketSimulation.Result runCompetition(boolean fearSizing) {
        SimulationConfig config = new SimulationConfig();
        config.ticks = 300;
        config.seed = 42;
        config.experimentName = fearSizing ? "behavior-competition" : "behavior-competition-fear-off";
        config.fearSizingEnabled = fearSizing;
        config.dashboardInterval = 0;

        MarketSimulation sim = new MarketSimulation(config);
        sim.addAgent(new BehaviorDrivenAgent("OverconfidentTrader",
                BehaviorProfile.preset("overconfident"), 1001L));
        sim.addAgent(new BehaviorDrivenAgent("LossAverseTrader",
                BehaviorProfile.preset("lossaverse"), 1002L));
        sim.addAgent(new BehaviorDrivenAgent("GamblerTrader",
                BehaviorProfile.preset("gambler"), 1003L));
        sim.addAgent(new BehaviorDrivenAgent("ContrarianTrader",
                BehaviorProfile.preset("contrarian"), 1004L));
        sim.addAgent(new MarketMakerAgent());
        return sim.run();
    }

    private static void printCompetition(MarketSimulation.Result result) {
        System.out.println("【实验 A】四类行为画像竞赛 (300 期, seed=42, 初始 $100,000)");
        System.out.println();
        String[] header = {"Rank", "Archetype", "Return", "MaxDD", "Trades",
                "FinalEquity", "Fees"};
        List<String[]> rows = new ArrayList<>();
        List<PerformanceTracker.Stats> ranking = result.ranking;
        for (int i = 0; i < ranking.size(); i++) {
            PerformanceTracker.Stats s = ranking.get(i);
            rows.add(new String[]{
                    String.valueOf(i + 1),
                    s.name,
                    String.format("%+.2f%%", s.returnRate * 100),
                    String.format("%.2f%%", s.maxDrawdown * 100),
                    String.valueOf(s.tradeCount),
                    String.format("$%,.2f", s.finalEquity),
                    String.format("$%,.2f", s.totalFees)
            });
        }
        printTable(header, rows);
        System.out.println();
        System.out.printf("市场统计: 期末价 %.2f | 波动率 %.2f%% | 平均价差 %s | 总成交量 %d 股%n",
                result.finalPrice, result.priceVolatility * 100,
                Double.isNaN(result.avgSpread) ? "N/A" : String.format("%.2f", result.avgSpread),
                result.totalVolume);
        System.out.printf("风控统计: 拒单 %d | 强制平仓 %d | 熔断 %d | 借券利息 $%.2f%n",
                result.rejectedOrders, result.liquidations,
                result.circuitBreakerHits, result.borrowInterest);
        System.out.println();

    }

    private static void printMarketMakerComparison() {
        System.out.println("【实验 B】做市商开关 × 不同主导画像");
        System.out.println();
        String[] header = {"Dominant", "MM", "TotalVolume", "AvgSpread", "AvgReturn", "Volatility"};
        List<String[]> rows = new ArrayList<>();
        for (String dominant : new String[]{"overconfident", "lossaverse", "contrarian"}) {
            for (boolean withMM : new boolean[]{false, true}) {
                MarketSimulation.Result r = runSingleDominant(dominant, withMM);
                rows.add(new String[]{
                        dominant,
                        withMM ? "ON" : "OFF",
                        String.valueOf(r.totalVolume),
                        Double.isNaN(r.avgSpread) ? "N/A" : String.format("%.2f", r.avgSpread),
                        String.format("%+.2f%%", avgTakerReturn(r) * 100),
                        String.format("%.2f%%", r.priceVolatility * 100)
                });
            }
        }
        printTable(header, rows);
        System.out.println();

    }

    private static MarketSimulation.Result runSingleDominant(String key, boolean withMM) {
        SimulationConfig config = new SimulationConfig();
        config.ticks = 300;
        config.seed = 42;
        config.dashboardInterval = 0;
        config.experimentName = "behavior-mm-" + key + (withMM ? "-on" : "-off");
        MarketSimulation sim = new MarketSimulation(config);
        for (int i = 1; i <= 4; i++) {
            sim.addAgent(new BehaviorDrivenAgent(key + "#" + i,
                    BehaviorProfile.preset(key), 2000L + i));
        }
        if (withMM) sim.addAgent(new MarketMakerAgent());
        return sim.run();
    }

    private static double avgTakerReturn(MarketSimulation.Result result) {
        double sum = 0; int n = 0;
        for (PerformanceTracker.Stats s : result.ranking) {
            if (!s.name.equals("MarketMaker")) { sum += s.returnRate; n++; }
        }
        return n == 0 ? Double.NaN : sum / n;
    }

    // ---- 表格工具（Main 里是 private，这里自带一份，不修改原文件） ----
    private static void printTable(String[] header, List<String[]> rows) {
        int columns = header.length;
        int[] widths = new int[columns];
        for (int c = 0; c < columns; c++) widths[c] = header[c].length();
        for (String[] row : rows)
            for (int c = 0; c < columns; c++) widths[c] = Math.max(widths[c], row[c].length());
        StringBuilder line = new StringBuilder();
        for (int c = 0; c < columns; c++) line.append('+').append("-".repeat(widths[c] + 2));
        line.append('+');
        String sep = line.toString();
        System.out.println(sep);
        printRow(header, widths);
        System.out.println(sep);
        for (String[] row : rows) printRow(row, widths);
        System.out.println(sep);
    }

    private static void printRow(String[] cells, int[] widths) {
        StringBuilder sb = new StringBuilder("|");
        for (int c = 0; c < cells.length; c++)
            sb.append(' ').append(pad(cells[c], widths[c])).append(" |");
        System.out.println(sb);
    }

    private static String pad(String text, int width) {
        return text.length() >= width ? text : text + " ".repeat(width - text.length());
    }
}