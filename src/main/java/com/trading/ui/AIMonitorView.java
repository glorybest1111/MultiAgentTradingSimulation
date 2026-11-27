package com.trading.ui;

import com.trading.account.Account;
import com.trading.auth.Session;
import com.trading.model.Decision;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.util.ArrayList;
import java.util.List;

/**
 * 九AI 交易大厅（v2.0，v2.6 扩为九席位）：
 * <ul>
 *   <li>【九AI 持仓盈亏】九 AI 席位（保守派1-3/激进派1-3/偏好派1-3）实时持仓与盈亏</li>
 *   <li>【即时交易记录】九 AI 磋商产生的每一笔成交（时间/标的/方向/数量/价格/对手方）</li>
 *   <li>【九AI 最新决策】各 AI 席位的决策输出字段（决策/目标仓位/置信度/触发条件/止损/证伪条件等）</li>
 * </ul>
 * K 线走势完全由这九个 AI 席位的买卖订单决定，本窗口就是它们的「磋商过程」直播。
 * 每秒随仿真节拍自动刷新。
 */
public class AIMonitorView {

    private static final String MONO = "-fx-font-family: 'Menlo'; -fx-font-size: 12px;";

    private final TradingPlatformApplication app;
    private final Stage stage;
    private final ComboBox<String> symbolBox;
    private final ListView<String> positionsList = new ListView<>();
    private final ListView<String> tradesList = new ListView<>();
    private final TextArea decisionsArea = new TextArea();

    public AIMonitorView(TradingPlatformApplication app) {
        this.app = app;
        this.stage = new Stage();
        List<String> options = new ArrayList<>();
        options.add("全部");
        options.addAll(List.of(app.getSymbols()));
        symbolBox = new ComboBox<>(FXCollections.observableArrayList(options));
        symbolBox.setValue("全部");
        symbolBox.setOnAction(event -> refresh());
        build();
        app.addTickListener(this::refresh);
        refresh();
    }

    private void build() {
        Label title = new Label("【九AI 交易大厅】保守派×3 / 激进派×3 / 偏好派×3 实时磋商，K 线仅由它们的买卖决定");
        title.setStyle("-fx-font-weight: bold;");

        positionsList.setStyle(MONO);
        positionsList.setPrefHeight(150);
        tradesList.setStyle(MONO);
        tradesList.setPrefHeight(260);
        decisionsArea.setStyle(MONO);
        decisionsArea.setEditable(false);
        decisionsArea.setPrefHeight(220);
        decisionsArea.setWrapText(false);

        VBox root = new VBox(8,
                title,
                new HBox(8, new Label("选择股票："), symbolBox),
                new Label("【持仓盈亏】（九AI 席位 + 在线用户账户：现金 / 持仓 / 成本 / 现价 / 浮动盈亏 / 已实现 / 总盈亏 / 收益率）"),
                positionsList,
                new Label("【即时交易记录】（每笔成交：时间 标的 买方 数量@价格 ← 卖方）"),
                tradesList,
                new Label("【九AI 最新决策】（决策 / 目标仓位 / 置信度 / 触发条件 / 止损 / 证伪条件）"),
                decisionsArea);
        root.setPadding(new Insets(10));

        this.stage.setScene(new Scene(root, 960, 780));
        this.stage.setTitle("九AI 交易大厅");
        this.stage.setOnCloseRequest(event -> app.removeTickListener(this::refresh));
    }

    private void refresh() {
        String selected = symbolBox.getValue();
        boolean all = selected == null || selected.equals("全部");
        List<String> symbols = all ? List.of(app.getSymbols()) : List.of(selected);

        // ---- 持仓盈亏 ----
        ObservableList<String> rows = FXCollections.observableArrayList();
        rows.add(String.format("%-10s %-6s %12s %8s %10s %10s %10s %10s %10s %10s %6s",
                "交易者", "标的", "现金", "持仓", "成本", "现价", "浮动盈亏", "已实现", "总盈亏", "收益率", "成交"));
        double base = app.getConfig().initialCash;
        for (String symbol : symbols) {
            if (all) {
                rows.add("── " + app.getStockName(symbol) + "（" + symbol + "） ───────────────────────────────────────────────");
            }
            for (String personality : app.getAiPersonalities()) {
                String aiName = personality + "-" + symbol;
                Account account = app.getAccounts().get(aiName);
                if (account == null) {
                    continue;
                }
                double price = app.getPrice(symbol);
                int position = account.getPositions().getOrDefault(symbol, 0);
                double avgCost = account.getAvgCost(symbol);
                double equity = account.equity(app.getPrices());
                double floating = position * (price - avgCost);
                double realized = account.getRealizedPnl();
                rows.add(String.format("%-10s %-6s %12.2f %8d %10s %10.2f %10s %10s %10s %9.2f%% %6d",
                        personality, symbol, account.getCash(), position,
                        position > 0 ? String.format("%.2f", avgCost) : "-",
                        price,
                        String.format("%+.2f", floating),
                        String.format("%+.2f", realized),
                        String.format("%+.2f", floating + realized),
                        base > 0 ? (equity - base) / base * 100 : 0,
                        account.getTradeCount()));
            }
            // v2.7：在线用户账户与九AI同列展示（名字为账户名，如 trader/Alice）
            for (Session session : app.onlineSessions()) {
                Account account = app.getAccounts().get(session.getUser().getTraderName());
                if (account == null) {
                    continue;
                }
                double price = app.getPrice(symbol);
                int position = account.getPositions().getOrDefault(symbol, 0);
                double avgCost = account.getAvgCost(symbol);
                double equity = account.equity(app.getPrices());
                double floating = position * (price - avgCost);
                double realized = account.getRealizedPnl();
                rows.add(String.format("%-10s %-6s %12.2f %8d %10s %10.2f %10s %10s %10s %9.2f%% %6d",
                        session.getUser().getUsername(), symbol, account.getCash(), position,
                        position > 0 ? String.format("%.2f", avgCost) : "-",
                        price,
                        String.format("%+.2f", floating),
                        String.format("%+.2f", realized),
                        String.format("%+.2f", floating + realized),
                        base > 0 ? (equity - base) / base * 100 : 0,
                        account.getTradeCount()));
            }
        }
        positionsList.setItems(rows);

        // ---- 即时交易记录 ----
        ObservableList<String> trades = FXCollections.observableArrayList();
        int count = 0;
        for (String line : app.getTradeHistory()) {
            if (!all) {
                // 行格式「HH:mm:ss 600519 …」：按标的过滤
                if (line.length() < 9 || !line.substring(9).startsWith(selected)) {
                    continue;
                }
            }
            trades.add(line);
            if (++count >= 400) {
                break;
            }
        }
        if (trades.isEmpty()) {
            trades.add("（暂无成交——九个 AI 与在线用户正在挂单磋商，出现分歧时会自动成交）");
        }
        tradesList.setItems(trades);

        // ---- 最新决策 ----
        StringBuilder decisionText = new StringBuilder();
        for (String symbol : symbols) {
            for (String personality : app.getAiPersonalities()) {
                String aiName = personality + "-" + symbol;
                List<Decision> decisions = app.getSimulation().getDecisions(aiName);
                if (decisions.isEmpty()) {
                    continue;
                }
                Decision latest = decisions.get(decisions.size() - 1);
                if (all) {
                    decisionText.append(String.format("【%s(%s)】%s  %s%n",
                            personality, symbol,
                            latest.getTimestamp().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")),
                            latest.getReason()));
                } else {
                    decisionText.append(String.format("【%s】%s%n%s%n%n",
                            personality,
                            latest.getTimestamp().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")),
                            latest.getReason()));
                }
            }
        }
        if (decisionText.length() == 0) {
            decisionText.append("（暂无决策——等待仿真推进）");
        }
        decisionsArea.setText(decisionText.toString());
    }

    public void show() {
        stage.show();
    }

    /** 关闭窗口（v2.3 用户退出登录时随终端一起关闭——市场停止在当期，大厅不再展示） */
    public void close() {
        stage.close();
    }

    public boolean isShowing() {
        return stage.isShowing();
    }

    public void toFront() {
        stage.toFront();
    }
}
