package com.trading.test;

import com.trading.agent.AiCustodyAgent;
import com.trading.agent.DecisionLog;
import com.trading.agent.MarketSnapshot;
import com.trading.agent.TradingApi;
import com.trading.behavior.BehaviorDrivenAgent;
import com.trading.behavior.BehaviorProfile;
import com.trading.llm.LLMClient;
import com.trading.market.PriceHistory;
import com.trading.model.Decision;
import com.trading.model.Order;
import com.trading.model.OrderType;
import com.trading.model.Side;
import com.trading.persistence.AccountStateStore;
import com.trading.persistence.MarketSnapshotStore;
import com.trading.simulation.MarketSimulation;
import com.trading.simulation.SimulationConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class BehaviorHistoryTest {
    public static void main(String[] args) throws Exception {
        check(custodyBuy(0, true, true) == 100, "neutral order");
        check(custodyBuy(-0.5, true, true) == 95, "moderate fear");
        check(custodyBuy(-1, true, true) == 90, "high fear");
        check(custodyBuy(-1, true, false) == 100, "sizing control");
        check(custodyBuy(-1, false, true) == 100, "all sentiment disabled");
        Path root = Files.createTempDirectory(Files.createDirectories(Path.of("target")), "history-test-");
        checkArchive(root);
        checkSettlement(root);
        checkSnapshotReplacement(root);
        System.out.println("BehaviorHistoryTest passed");
    }

    private static int custodyBuy(double mood, boolean sentiment, boolean sizing) {
        LLMClient fixed = new LLMClient() {
            public String complete(String system, String prompt) {
                return "ACTION=BUY QTY=100 CONFIDENCE=0.8 REASON=fixed signal";
            }
            public boolean isAvailable() { return true; }
        };
        List<Order> orders = new ArrayList<>();
        TradingApi api = new TradingApi() {
            public Order placeOrder(Order order) { orders.add(order); return order; }
            public boolean cancelOrder(Order order) { return false; }
        };
        MarketSnapshot snapshot = new MarketSnapshot("A", 1, 10, mood, sentiment, sizing,
                9, 11, 2, new PriceHistory(), 100_000, 0, 0, null);
        Decision result = new AiCustodyAgent("test", fixed).onTick(snapshot, api);
        check(orders.size() == 1 && orders.getFirst().getQuantity() == result.getQuantity(),
                "logged decision matches submitted order");
        return orders.getFirst().getQuantity();
    }

    private static void checkArchive(Path root) throws Exception {
        DecisionLog first = new DecisionLog(root, "repeat");
        first.logDecision(1, Decision.hold("测试", "one, \"two\"\nthree"));
        String original = Files.readString(first.getDecisionFile());
        DecisionLog second = new DecisionLog(root, "repeat");
        check(!first.getDecisionFile().equals(second.getDecisionFile()), "isolated runs");
        check(original.equals(Files.readString(first.getDecisionFile())), "first run preserved");
        check(original.contains("\"one, \"\"two\"\"\nthree\""), "CSV quoting");
        check(Files.readAllLines(second.getTradeFile()).size() == 1, "empty trade archive has header");
        long bytes = Files.size(first.getTradeFile()) + Files.size(first.getDecisionFile());
        check(first.summary().endsWith(bytes + " B"), "reported bytes match disk");
    }

    private static void checkSettlement(Path root) {
        SimulationConfig config = new SimulationConfig();
        config.symbols = new String[]{"A", "B"};
        config.symbolScopedNews = true;
        config.newsProbability = 0;
        config.volatility = 0;
        config.initialPrice = 10;
        MarketSimulation sim = new MarketSimulation(config, root);
        BehaviorDrivenAgent a = new BehaviorDrivenAgent("alpha", BehaviorProfile.gambler(), 1L);
        BehaviorDrivenAgent b = new BehaviorDrivenAgent("beta", BehaviorProfile.gambler(), 1L);
        sim.addAgent(a, "A");
        sim.addAgent(b, "B");
        sim.setExternalPrice("A", 10);
        sim.setExternalPrice("B", 10);
        sim.publishSymbolNews("A", "negative", -1);
        sim.step(1);
        Order bidA = sim.getEngine().getOrderBook("A").getBestBid();
        Order bidB = sim.getEngine().getOrderBook("B").getBestBid();
        check(bidA.getQuantity() < bidB.getQuantity(), "only A reduces its bid");
        check(a.getTradedNotional() == 0, "resting quote has no turnover");
        var fills = sim.submitOrder(new Order("A", Side.SELL, OrderType.LIMIT, bidA.getPrice(), 2, "seller"));
        check(fills.size() == 1 && fills.getFirst().getQuantity() == 2, "partial fill");
        check(a.getTradedNotional() == 2 * bidA.getPrice(), "only filled amount counts");
        check(sim.archiveSummary().contains("成交 1 笔"), "one fill in ledger");
    }

    private static void checkSnapshotReplacement(Path root) throws Exception {
        Path file = root.resolve("market-save.txt");
        MarketSnapshotStore store = new MarketSnapshotStore(file);
        var snapshot = new MarketSnapshotStore.Snapshot("demo", Map.of("A", 10.0), Map.of("A", 11.0),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(), Map.of("A", new String[]{"市场 | 行情", "-0.5"}));
        Files.writeString(file, "old");
        store.save(snapshot);
        check(store.load().orElseThrow().news().get("A")[0].equals("市场 | 行情"), "market news round trip");
        String valid = Files.readString(file);
        var invalid = new MarketSnapshotStore.Snapshot("demo", snapshot.seeds(), snapshot.prices(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(String.valueOf(Character.MIN_HIGH_SURROGATE)), Map.of());
        try {
            store.save(invalid);
            throw new AssertionError("invalid UTF-8 snapshot should fail");
        } catch (java.io.UncheckedIOException expected) {
            check(Files.readString(file).equals(valid), "failed save preserves previous snapshot");
        }
        Files.writeString(file, valid + "ai.trader=100,0\n");
        check(store.load().isEmpty(), "truncated market account rejected before restore");
        Files.writeString(root.resolve("trader.txt"), "cash=500\npos.A=2\n");
        check(new AccountStateStore(root).load("trader").isEmpty(), "truncated position handled");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
