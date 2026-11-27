package com.trading.ui;

import com.trading.account.Account;
import com.trading.agent.UserTerminalAgent;
import com.trading.auth.Session;
import com.trading.market.NewsItem;
import com.trading.market.NewsListener;
import com.trading.model.OrderType;
import com.trading.model.Side;
import com.trading.profile.UserProfile;
import com.trading.risk.SlippageEstimator;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 普通用户终端：
 * <ul>
 *   <li>实时行情面板：价格折线图 + 买卖五档盘口</li>
 *   <li>交易面板：限价单/市价单下单与撤单</li>
 *   <li>账户面板：现金、持仓、总权益、一键导出 CSV</li>
 *   <li>只读新闻滚动播报栏</li>
 *   <li>AI 智能托管开关（切换后由 AiCustodyAgent 接管决策）</li>
 * </ul>
 */
public class UserTerminalView {

    private final TradingPlatformApplication app;
    private final Session session;
    private final UserTerminalAgent agent;
    private final Stage stage;

    private final CandleStickChart candleChart = new CandleStickChart();
    private final ListView<String> bookList = new ListView<>();
    private final ListView<String> newsList = new ListView<>();
    private final Label accountLabel = new Label();
    private final Label statusLabel = new Label();
    /** 操作回报：下单/撤单/导出的结果提示——持久显示，不被每秒行情刷新覆盖 */
    private final Label actionFeedbackLabel = new Label("尚未下单");
    private final Label profileLabel = new Label("尚未开启 AI 托管");
    private final Label symbolTitle = new Label();
    private final NewsListener newsListener;
    private ComboBox<String> symbolBox;
    private TextField priceField;
    private AIMonitorView aiMonitor;
    /** v2.1 退出登录流程守卫：防止关闭请求/按钮重复触发确认弹窗 */
    private boolean loggingOut = false;

    public UserTerminalView(TradingPlatformApplication app, UserTerminalAgent agent, Session session) {
        this.app = app;
        this.agent = agent;
        this.session = session;
        this.stage = new Stage();
        this.newsListener = (NewsItem item) -> javafx.application.Platform.runLater(
                () -> pushNews(item.getHeadline() + "  (impact " + String.format("%+.2f", item.getImpact()) + ")"));
        app.addNewsListener(newsListener);
        build();
        app.addTickListener(this::refresh);
        refresh();
    }

    private void build() {
        // ---- 选股 ----
        String[] symbols = app.getSymbols();
        symbolBox = new ComboBox<>(FXCollections.observableArrayList(symbols));
        symbolBox.setValue(symbols.length > 0 ? symbols[0] : "");
        symbolBox.setOnAction(event -> {
            String symbol = selectedSymbol();
            app.setTradingSymbol(session, symbol);
            priceField.setText(String.format("%.2f", app.getPrice(symbol)));
            refresh();
        });

        // ---- 行情：东方财富风格 1 分钟 K 线图（十字光标，红涨绿跌） ----
        candleChart.setPrefHeight(320);

        // ---- 盘口 ----
        bookList.setPrefHeight(180);

        // ---- 交易面板 ----
        ComboBox<Side> sideBox = new ComboBox<>(FXCollections.observableArrayList(Side.BUY, Side.SELL));
        sideBox.setValue(Side.BUY);
        ComboBox<OrderType> typeBox = new ComboBox<>(FXCollections.observableArrayList(OrderType.LIMIT, OrderType.MARKET));
        typeBox.setValue(OrderType.LIMIT);
        TextField quantityField = new TextField("10");
        quantityField.setPrefWidth(70);
        priceField = new TextField(String.format("%.2f", app.getPrice(symbols[0])));
        priceField.setPrefWidth(80);

        Button submitButton = new Button("下单");
        submitButton.setOnAction(event -> {
            try {
                int quantity = Integer.parseInt(quantityField.getText().trim());
                double price = Double.parseDouble(priceField.getText().trim());
                OrderType type = typeBox.getValue();
                Side side = sideBox.getValue();
                if (type == OrderType.MARKET) {
                    price = app.getPrice(selectedSymbol());
                }
                TradingPlatformApplication.OrderResult result = app.placeUserOrder(
                        session, selectedSymbol(), side, type, Math.max(1, quantity), price);
                String action = side == Side.BUY ? "买入" : "卖出";
                if (result.filled() > 0) {
                    String msg = String.format("✅ 已成交：%s %d 股 @%.2f", action, result.filled(), result.avgFillPrice());
                    if (result.resting()) {
                        msg += String.format("；剩余 %d 股已挂入五档", result.remaining());
                    }
                    actionFeedbackLabel.setText(msg);
                } else if (result.resting()) {
                    actionFeedbackLabel.setText(String.format("📌 已挂单：%s %d 股 @%.2f，等市场走到你的价位",
                            action, result.remaining(), price));
                } else {
                    actionFeedbackLabel.setText("❌ 下单被拒：可能超出涨跌停价或熔断暂停中");
                }
            } catch (NumberFormatException e) {
                actionFeedbackLabel.setText("数量/价格格式错误");
            } catch (SecurityException e) {
                actionFeedbackLabel.setText("下单失败：" + e.getMessage());
            }
        });

        Button cancelButton = new Button("撤销我的挂单");
        cancelButton.setOnAction(event -> actionFeedbackLabel.setText("已撤销 " + app.cancelMyOrders(session) + " 笔挂单"));

        GridPane tradePane = new GridPane();
        tradePane.setHgap(8);
        tradePane.setVgap(8);
        tradePane.add(new Label("方向"), 0, 0);
        tradePane.add(sideBox, 1, 0);
        tradePane.add(new Label("类型"), 2, 0);
        tradePane.add(typeBox, 3, 0);
        tradePane.add(new Label("数量"), 0, 1);
        tradePane.add(quantityField, 1, 1);
        tradePane.add(new Label("价格"), 2, 1);
        tradePane.add(priceField, 3, 1);
        tradePane.add(submitButton, 4, 1);
        tradePane.add(cancelButton, 5, 1);

        // ---- AI 托管 ----
        CheckBox aiToggle = new CheckBox("AI 智能托管");
        aiToggle.setOnAction(event -> {
            boolean enabled = aiToggle.isSelected();
            app.setAiManaged(session, enabled);
            profileLabel.setText(enabled ? "AI 接管中，正在生成用户画像…" : "已切换回人工模式");
        });

        // ---- 账户区 ----
        Button exportButton = new Button("导出我的交易记录");
        exportButton.setOnAction(event -> export());

        Button logoutButton = new Button("退出登录");
        logoutButton.setOnAction(event -> confirmLogout());

        // ---- 九AI 交易大厅（v2.6：三性格 × 各 3 账户的即时交易记录与持仓盈亏） ----
        Button aiMonitorButton = new Button("进入九AI 交易大厅");
        aiMonitorButton.setOnAction(event -> {
            if (aiMonitor == null || !aiMonitor.isShowing()) {
                aiMonitor = new AIMonitorView(app);
                aiMonitor.show();
            } else {
                aiMonitor.toFront();
            }
        });

        VBox left = new VBox(8,
                new Label("【选择股票】"), symbolBox,
                new Label("【实时行情 · 1 分钟 K 线】（九AI 磋商定价）"), symbolTitle, candleChart,
                new Label("【买卖五档】"), bookList);
        actionFeedbackLabel.setWrapText(true);
        VBox right = new VBox(8,
                new Label("【账户】账号 " + session.getUser().getUsername()), accountLabel,
                new Label("【交易面板】"), tradePane,
                new Label("【操作回报】"), actionFeedbackLabel,
                statusLabel,
                new Label("【AI 智能投顾】"), aiToggle, profileLabel,
                new Label("【九AI 交易大厅】"), aiMonitorButton,
                new Label("【新闻播报 · 只读】"), newsList,
                new HBox(8, exportButton, logoutButton));
        left.setPrefWidth(540);
        right.setPrefWidth(430);
        left.setPadding(new Insets(10));
        right.setPadding(new Insets(10));

        this.stage.setScene(new Scene(new HBox(10, left, right), 980, 660));
        this.stage.setTitle("用户终端 - " + session.getUser().getUsername());
        this.stage.setOnCloseRequest(event -> {
            event.consume();  // v2.1：先弹「是否保留数据」，确认后才真正关闭
            confirmLogout();
        });
    }

    /**
     * v2.3 退出登录确认弹窗：是否封存九AI磋商数据（K线走势、九AI 持仓现金、即时成交记录）。
     * 保留 → 市场快照 + 账户落盘存档，市场停止在当期，下次登录/启动从停住的地方继续；
     * 不保留 → 删除全部存档，整个市场重置并停止（登录后重新集合竞价）；
     * 取消 → 留在终端。
     */
    private void confirmLogout() {
        if (loggingOut) {
            return;
        }
        // 已被其他终端踢下线：会话已失效，直接关闭，不再询问封存
        if (!session.isValid()) {
            loggingOut = true;
            if (aiMonitor != null && aiMonitor.isShowing()) {
                aiMonitor.close();
            }
            app.removeNewsListener(newsListener);
            stage.close();
            return;
        }
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle("退出登录");
        alert.setHeaderText("是否保留当前数据？（九AI 磋商数据）");
        String savedTip = app.hasSavedState(session.getUser().getUsername())
                ? "\n\n提示：该账号已有封存数据——选择「保留」将覆盖旧档，选择「不保留」将删除存档。"
                : "";
        alert.setContentText("当前市场：" + app.marketSummary() + "\n当前账户："
                + app.accountSummary(session) + "\n\n"
                + "· 保留数据并封存 → 九AI 磋商数据整体封存（K线走势、九AI 持仓现金、即时成交记录、最新价格），市场停止在当期不再后台运行；下次登录/启动在之前数据的基础上继续（K线接着长、九AI 接着磋商）；\n"
                + "· 不保留，重新开始 → 九AI 磋商数据清空，市场整体重置并停止（登录后重新集合竞价、K线清空、账户回到初始 10 万现金）。" + savedTip);
        ButtonType keepButton = new ButtonType("保留数据并封存", ButtonBar.ButtonData.YES);
        ButtonType resetButton = new ButtonType("不保留，重新开始", ButtonBar.ButtonData.NO);
        ButtonType cancelButton = new ButtonType("取消", ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(keepButton, resetButton, cancelButton);
        Optional<ButtonType> choice = alert.showAndWait();
        if (choice.isEmpty() || choice.get() == cancelButton) {
            return;  // 取消：留在用户终端
        }
        loggingOut = true;
        // 三AI 交易大厅随终端一起关闭：市场停止在当期，大厅不再展示
        if (aiMonitor != null && aiMonitor.isShowing()) {
            aiMonitor.close();
        }
        app.removeNewsListener(newsListener);
        app.logoutWithChoice(session, choice.get() == keepButton);
        stage.close();
    }

    /** 当前选中的股票代码（下拉未就绪时回退 Agent 绑定标的） */
    private String selectedSymbol() {
        String symbol = symbolBox == null ? null : symbolBox.getValue();
        return symbol == null || symbol.isEmpty() ? agent.getTradingSymbol() : symbol;
    }

    private void refresh() {
        if (!session.isValid()) {
            return;
        }
        String symbol = selectedSymbol();
        if (symbol == null || symbol.isEmpty()) {
            return;
        }
        double price = app.getPrice(symbol);
        // 1 分钟 K 线：三 AI 磋商产生的蜡烛 + 昨开价基准（涨幅 = 相对前一天开盘初值）
        candleChart.setData(symbol, app.getSessionCandles(symbol), app.getSeedPrice(symbol), price);
        double seed = app.getSeedPrice(symbol);
        symbolTitle.setText(String.format("%s %s 最新价 %.2f（%+.2f%%）",
                symbol, app.getStockName(symbol), price, seed > 0 ? (price - seed) / seed * 100 : 0));

        ObservableList<String> book = FXCollections.observableArrayList();
        var orderBook = app.getSimulation().getEngine().getOrderBook(symbol);
        List<double[]> asks = SlippageEstimator.topLevels(orderBook, Side.SELL, 5);
        List<double[]> bids = SlippageEstimator.topLevels(orderBook, Side.BUY, 5);
        book.add(String.format("%-12s %8s | %-12s %8s", "ASK(sell)", "Size", "BID(buy)", "Size"));
        for (int i = 0; i < 5; i++) {
            String ask = i < asks.size() ? String.format("%10.2f %8.0f", asks.get(i)[0], asks.get(i)[1]) : "";
            String bid = i < bids.size() ? String.format("%10.2f %8.0f", bids.get(i)[0], bids.get(i)[1]) : "";
            book.add(String.format("%-30s | %-30s", ask, bid));
        }
        bookList.setItems(book);

        Account account = app.getAccounts().get(session.getUser().getTraderName());
        double base = app.getConfig().initialCash;
        if (account != null) {
            double equity = account.equity(app.getPrices());
            int openOrders = app.getSimulation().openOrdersOf(session.getUser().getTraderName()).size();
            StringBuilder positionText = new StringBuilder();
            for (Map.Entry<String, Integer> entry : account.getPositions().entrySet()) {
                if (positionText.length() > 0) {
                    positionText.append(" / ");
                }
                positionText.append(entry.getKey()).append(":").append(entry.getValue());
            }
            if (positionText.length() == 0) {
                positionText.append("无");
            }
            accountLabel.setText(String.format(
                    "现金 %.2f | 持仓 [%s] | 总权益 %.2f | 收益率 %+.2f%%\n"
                            + "累计已实现 %.2f | 手续费 %.2f | 成交 %d 笔 | 在途挂单 %d",
                    account.getCash(), positionText, equity,
                    base > 0 ? (equity - base) / base * 100 : 0,
                    account.getRealizedPnl(), account.getTotalFees(), account.getTradeCount(), openOrders));
        }
        statusLabel.setText(String.format("%s 最新价 %.2f | %s | %s",
                symbol, price,
                LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")),
                app.getSimulation().isHalted(symbol) ? "熔断暂停中" : "正常交易"));

        UserProfile profile = agent.getCustodyAgent().getProfile();
        if (agent.isAiManaged() && profile != null) {
            profileLabel.setText(String.format("画像：%s | 换手率 %.2f | 相对大盘 %+.2f%% | 胜率 %.0f%%",
                    profile.getTag().getChineseName(), profile.getTurnoverRate(),
                    profile.getExcessReturn() * 100, profile.getWinRate() * 100));
        }
    }

    private void pushNews(String text) {
        newsList.getItems().add(0, text);
        if (newsList.getItems().size() > 50) {
            newsList.getItems().remove(50, newsList.getItems().size());
        }
    }

    private void export() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("导出我的交易记录");
        chooser.setInitialFileName(session.getUser().getTraderName() + "_decisions.csv");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV 文件", "*.csv"));
        File target = chooser.showSaveDialog(stage);
        if (target == null) {
            return;
        }
        try {
            Path generated = app.exportUserCsv(session);
            Files.copy(generated, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            actionFeedbackLabel.setText("已导出到 " + target.getAbsolutePath());
        } catch (SecurityException e) {
            actionFeedbackLabel.setText("导出失败：" + e.getMessage());
        } catch (Exception e) {
            actionFeedbackLabel.setText("导出失败：" + e.getMessage());
        }
    }

    public void show() {
        stage.show();
    }
}
