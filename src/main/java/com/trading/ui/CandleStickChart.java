package com.trading.ui;

import com.trading.market.SessionMarket;

import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;

import java.util.List;

/**
 * 东方财富风格 1 分钟 K 线图（纯 Canvas 自绘，无第三方依赖）：
 * <ul>
 *   <li>每根蜡烛 = 1 分钟（v2.0：由三 AI 磋商价实时生成，09:30 起连续推进）</li>
 *   <li>红涨绿跌；上/下影线为该分钟最高/最低价</li>
 *   <li>左纵轴 = 价格，右纵轴 = 涨幅（相对昨收，0% 处有灰色基准线）</li>
 *   <li>十字光标：鼠标划过任意位置显示横/纵虚线，并高亮：
 *       横坐标 = 该分钟时间（HH:MM），纵轴左 = 价格，纵轴右 = 涨幅；
 *       左上角信息框显示该根蜡烛的 开/高/低/收 与涨幅</li>
 * </ul>
 */
public class CandleStickChart extends Region {

    private static final Color UP = Color.web("#d33a2c");        // 红涨
    private static final Color DOWN = Color.web("#1e9e5a");      // 绿跌
    private static final Color GRID = Color.web("#e8eaed");
    private static final Color AXIS_TEXT = Color.web("#5f6368");
    private static final Color PREV_LINE = Color.web("#c9ccd1");
    private static final Color CROSS = Color.web("#3c4043");
    private static final Color TAG_BG = Color.web("#3c4043");
    private static final Color TAG_TEXT = Color.WHITE;
    private static final Color INFO_BG = Color.web("#f8f9fa");
    private static final Color INFO_BORDER = Color.web("#dadce0");
    private static final Color INFO_TEXT = Color.web("#202124");

    private static final double PAD_L = 64;
    private static final double PAD_R = 64;
    private static final double PAD_T = 10;
    private static final double PAD_B = 26;

    private final Canvas canvas = new Canvas();
    private List<SessionMarket.Candle> candles = List.of();
    private double prevClose = 1;
    private int hoverIndex = -1;
    private double hoverY = -1;

    public CandleStickChart() {
        getChildren().add(canvas);
        canvas.widthProperty().bind(widthProperty());
        canvas.heightProperty().bind(heightProperty());
        widthProperty().addListener((obs, oldV, newV) -> draw());
        heightProperty().addListener((obs, oldV, newV) -> draw());
        setOnMouseMoved(event -> {
            if (candles.isEmpty() || getWidth() < 140 || getHeight() < 80) {
                hoverIndex = -1;
                hoverY = -1;
                return;
            }
            double plotW = getWidth() - PAD_L - PAD_R;
            double barW = plotW / candles.size();
            int idx = (int) Math.floor((event.getX() - PAD_L) / barW);
            hoverIndex = Math.max(0, Math.min(candles.size() - 1, idx));
            hoverY = event.getY();
            draw();
        });
        setOnMouseExited(event -> {
            hoverIndex = -1;
            hoverY = -1;
            draw();
        });
    }

    /** 更新数据并重绘（GUI 每期调用） */
    public void setData(String symbol, List<SessionMarket.Candle> data, double prevClose, double lastPrice) {
        this.candles = data == null ? List.of() : data;
        if (prevClose > 0) {
            this.prevClose = prevClose;
        } else {
            this.prevClose = this.candles.isEmpty() ? Math.max(lastPrice, 1) : this.candles.get(0).open();
        }
        if (this.prevClose <= 0) {
            this.prevClose = 1;
        }
        draw();
    }

    /** 测试辅助：直接设定十字光标位置（正常交互由鼠标事件驱动） */
    public void debugHover(int index, double y) {
        this.hoverIndex = index;
        this.hoverY = y;
        draw();
    }

    private void draw() {
        GraphicsContext g = canvas.getGraphicsContext2D();
        double w = getWidth();
        double h = getHeight();
        g.clearRect(0, 0, w, h);
        if (w < 140 || h < 80) {
            return;
        }
        double plotW = w - PAD_L - PAD_R;
        double plotH = h - PAD_T - PAD_B;
        double x0 = PAD_L;
        double y0 = PAD_T;

        if (candles.isEmpty()) {
            g.setFill(AXIS_TEXT);
            g.setFont(Font.font(13));
            g.fillText("暂无 1 分钟 K 线（等待三 AI 磋商开盘…）", x0 + 24, y0 + plotH / 2);
            return;
        }

        // ---- 价格范围（含昨收，保证 0% 基准线可见） ----
        double min = Double.MAX_VALUE;
        double max = -Double.MIN_VALUE;
        for (SessionMarket.Candle candle : candles) {
            min = Math.min(min, candle.low());
            max = Math.max(max, candle.high());
        }
        min = Math.min(min, prevClose);
        max = Math.max(max, prevClose);
        double pad = Math.max((max - min) * 0.04, Math.max(prevClose * 0.001, 0.01));
        min -= pad;
        max += pad;

        double tick = niceTick((max - min) / 6);
        double tickStart = Math.ceil(min / tick) * tick;

        // ---- 网格 + 左右纵轴刻度 ----
        g.setFont(Font.font(11));
        for (double p = tickStart; p <= max + tick * 1e-6; p += tick) {
            double y = yOf(y0, plotH, min, max, p);
            g.setFill(GRID);
            hLine(g, x0, x0 + plotW, y);
            g.setFill(AXIS_TEXT);
            g.fillText(fmtPrice(p), 6, y + 4);
            double pct = (p - prevClose) / prevClose * 100;
            g.fillText(String.format("%+.2f%%", pct), x0 + plotW + 6, y + 4);
        }

        // ---- 横轴时间刻度 + 竖网格：固定画在 K 线上，不随鼠标移动 ----
        // 两遍处理：先算刻度集合（每 30 分钟，过密自动跳档；最新蜡烛的"当前时间"
        // 刻度固定保留——与上一档过近时顶掉上一档），再统一绘制
        double barW = plotW / candles.size();
        java.util.List<double[]> labels = new java.util.ArrayList<>();
        double lastLabelX = -1e9;
        for (int i = 0; i < candles.size(); i++) {
            String t = candles.get(i).time();
            int mm = Integer.parseInt(t.substring(10));
            boolean isEdge = i == 0 || i == candles.size() - 1;
            if (!isEdge && mm % 30 != 0) {
                continue;
            }
            double cx = x0 + (i + 0.5) * barW;
            if (cx - lastLabelX < 46) {
                if (!isEdge) {
                    continue;
                }
                if (!labels.isEmpty()) {
                    labels.remove(labels.size() - 1);   // 当前时间标签顶掉过近的上一档
                }
            }
            lastLabelX = cx;
            labels.add(new double[] { cx, i });
        }
        for (double[] lb : labels) {
            int i = (int) lb[1];
            double cx = lb[0];
            String t = candles.get(i).time();
            g.setFill(GRID);
            vLine(g, cx, y0, y0 + plotH);
            boolean current = i == candles.size() - 1;
            if (current) {
                g.setFill(UP);                            // 最新蜡烛时间：红色加粗固定标注
                g.setFont(Font.font("System", FontWeight.BOLD, 11));
            } else {
                g.setFill(AXIS_TEXT);
                g.setFont(Font.font(11));
            }
            g.fillText(t.substring(8, 10) + ":" + t.substring(10), cx - 12, h - PAD_B + 16);
        }

        // ---- 蜡烛（红涨绿跌） ----
        double barGap = Math.min(6, Math.max(1, barW * 0.3));
        for (int i = 0; i < candles.size(); i++) {
            SessionMarket.Candle candle = candles.get(i);
            double cx = x0 + (i + 0.5) * barW;
            double yH = yOf(y0, plotH, min, max, candle.high());
            double yL = yOf(y0, plotH, min, max, candle.low());
            double yO = yOf(y0, plotH, min, max, candle.open());
            double yC = yOf(y0, plotH, min, max, candle.close());
            Color color = candle.close() >= candle.open() ? UP : DOWN;
            g.setFill(color);
            vLine(g, cx, yH, yL);          // 上下影线
            double top = Math.min(yO, yC);
            double bodyH = Math.max(1, Math.abs(yO - yC));
            g.fillRect(cx - barW / 2 + barGap / 2, top, Math.max(1, barW - barGap), bodyH);
        }

        // ---- 昨收基准线（0%，虚线） ----
        double yPrev = yOf(y0, plotH, min, max, prevClose);
        g.setFill(PREV_LINE);
        dashedHLine(g, x0, x0 + plotW, yPrev);

        // ---- 十字光标 ----
        if (hoverIndex >= 0 && hoverIndex < candles.size() && hoverY >= 0) {
            SessionMarket.Candle candle = candles.get(hoverIndex);
            double cx = x0 + (hoverIndex + 0.5) * barW;
            double hy = Math.max(y0, Math.min(y0 + plotH, hoverY));
            g.setFill(CROSS);
            dashedVLine(g, cx, y0, y0 + plotH);
            dashedHLine(g, x0, x0 + plotW, hy);

            // 纵坐标左：价格；纵坐标右：涨幅（均随鼠标 Y 移动）
            double price = min + (max - min) * (1 - (hy - y0) / plotH);
            double pct = (price - prevClose) / prevClose * 100;
            drawTag(g, x0, hy, fmtPrice(price), -1, false);
            drawTag(g, x0 + plotW, hy, String.format("%+.2f%%", pct), 1, false);

            // 左上信息框：该分钟 开/高/低/收 + 涨幅
            String info = String.format("时间 %s:%s   开 %.2f  高 %.2f  低 %.2f  收 %.2f   涨幅 %+.2f%%",
                    candle.time().substring(8, 10), candle.time().substring(10),
                    candle.open(), candle.high(), candle.low(), candle.close(),
                    (candle.close() - prevClose) / prevClose * 100);
            double tw = textWidth(info, 12);
            g.setFill(INFO_BG);
            g.fillRect(x0 + 8, y0 + 8, tw + 16, 24);
            g.setFill(INFO_BORDER);
            hLine(g, x0 + 8, x0 + 24 + tw, y0 + 8);
            hLine(g, x0 + 8, x0 + 24 + tw, y0 + 32);
            vLine(g, x0 + 8, y0 + 8, y0 + 32);
            vLine(g, x0 + 24 + tw, y0 + 8, y0 + 32);
            g.setFill(INFO_TEXT);
            g.setFont(Font.font(12));
            g.fillText(info, x0 + 16, y0 + 25);
        }
    }

    private static double yOf(double y0, double plotH, double min, double max, double price) {
        return y0 + (max - price) / (max - min) * plotH;
    }

    // ---- 轴对齐线绘制（fillRect 实现，规避本机 JavaFX Metal 管线 Canvas 笔画不渲染的缺陷；
    //      坐标取整保证 1px 线落在整数像素上全强度渲染，不产生半透明淡线） ----

    /** 竖线：x 固定，y1→y2 */
    private static void vLine(GraphicsContext g, double x, double y1, double y2) {
        g.fillRect(Math.round(x), y1, 1, Math.max(1, Math.round(y2 - y1)));
    }

    /** 横线：y 固定，x1→x2 */
    private static void hLine(GraphicsContext g, double x1, double x2, double y) {
        g.fillRect(x1, Math.round(y), Math.max(1, Math.round(x2 - x1)), 1);
    }

    /** 竖虚线：4 亮 4 灭 */
    private static void dashedVLine(GraphicsContext g, double x, double y1, double y2) {
        double seg = 4;
        for (double y = y1; y < y2; y += seg * 2) {
            vLine(g, x, y, Math.min(y + seg, y2));
        }
    }

    /** 横虚线：4 亮 4 灭 */
    private static void dashedHLine(GraphicsContext g, double x1, double x2, double y) {
        double seg = 4;
        for (double x = x1; x < x2; x += seg * 2) {
            hLine(g, x, Math.min(x + seg, x2), y);
        }
    }

    /** 轴侧高亮小标签：anchor<0 靠右（左轴）、>0 靠左（右轴）、=0 居中（横轴） */
    private static void drawTag(GraphicsContext g, double anchorX, double anchorY,
                                String text, int anchor, boolean below) {
        double tw = textWidth(text, 11);
        double th = 17;
        double x;
        if (anchor < 0) {
            x = anchorX - tw - 10;
        } else if (anchor > 0) {
            x = anchorX + 6;
        } else {
            x = anchorX - tw / 2;
        }
        double y = below ? anchorY : anchorY - th / 2;
        g.setFill(TAG_BG);
        g.fillRect(x, y, tw + 8, th);
        g.setFill(TAG_TEXT);
        g.setFont(Font.font(11));
        g.fillText(text, x + 4, y + 12);
    }

    /** 取 1/2/5 × 10^k 的整洁刻度间距（与真实行情软件刻度风格一致） */
    private static double niceTick(double rough) {
        double step = Math.pow(10, Math.floor(Math.log10(Math.max(rough, 1e-9))));
        double norm = rough / step;
        return (norm >= 5 ? 5 : norm >= 2 ? 2 : 1) * step;
    }

    private static String fmtPrice(double price) {
        return String.format("%.2f", price);
    }

    private static double textWidth(String text, double size) {
        Text node = new Text(text);
        node.setFont(Font.font(size));
        return node.getLayoutBounds().getWidth();
    }
}
