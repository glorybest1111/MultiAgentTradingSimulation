package com.trading.agent;

import com.trading.market.NewsItem;
import com.trading.market.PriceHistory;

import java.util.List;

/**
 * 三种性格 AI（保守派 / 激进派 / 偏好派）的公共工具：
 * 新闻分类（硬负面 / 软负面 / 利好 / 传闻）、RSI、突破检测与反方证据池。
 */
public final class PersonalityUtils {

    /** 新闻性质分类：三种性格 AI 各自按规则对不同类别差异化响应 */
    public enum NewsClass { NONE, POSITIVE, SOFT_NEGATIVE, HARD_NEGATIVE, RUMOR }

    private PersonalityUtils() {}

    /**
     * 新闻分类。优先顺序：硬负面 &gt; 传闻 &gt; 软负面 &gt; 利好；
     * 无关键词命中时按情绪分符号兜底（|impact| &gt; 0.1）。
     */
    public static NewsClass classify(NewsItem item) {
        if (item == null) {
            return NewsClass.NONE;
        }
        String text = item.getHeadline() == null ? "" : item.getHeadline().toLowerCase();
        if (containsAny(text,
                "造假", "退市", "处罚", "立案", "爆雷", "停产", "召回", "审计", "违规", "调查", "重大",
                "fraud", "delist", "penalt", "recall", "investigat", "scandal", "bankrupt", "lawsuit", "probe")) {
            return NewsClass.HARD_NEGATIVE;
        }
        if (containsAny(text,
                "传闻", "消息人士", "据传", "疑似", "或将", "市场消息", "据说",
                "rumor", "sources say", "speculat", "reportedly")) {
            return NewsClass.RUMOR;
        }
        if (containsAny(text,
                "减持", "下滑", "不及预期", "疲软", "波动", "高管", "行业", "谨慎", "警示", "下调",
                "miss", "weak", "downgrade", "scrutiny", "cautious", "selloff", "shortage")) {
            return NewsClass.SOFT_NEGATIVE;
        }
        if (containsAny(text,
                "超预期", "突破", "中标", "回购", "增持", "合作", "升级", "增长", "创新", "利好", "签署",
                "beat", "upgrade", "buyback", "breakthrough", "record", "unveil", "wins", "buy", "growth")) {
            return NewsClass.POSITIVE;
        }
        if (item.getImpact() > 0.1) {
            return NewsClass.POSITIVE;
        }
        if (item.getImpact() < -0.1) {
            return NewsClass.SOFT_NEGATIVE;
        }
        return NewsClass.NONE;
    }

    /** n 期 RSI（0~100）；数据不足返回 NaN */
    public static double rsi(PriceHistory history, int n) {
        List<Double> window = history.recent(n + 1);
        if (window.size() < n + 1) {
            return Double.NaN;
        }
        double gain = 0;
        double loss = 0;
        for (int i = 1; i < window.size(); i++) {
            double change = window.get(i) - window.get(i - 1);
            if (change > 0) {
                gain += change;
            } else {
                loss -= change;
            }
        }
        if (loss == 0) {
            return gain == 0 ? 50 : 100;
        }
        if (gain == 0) {
            return 0;
        }
        double rs = (gain / n) / (loss / n);
        return 100 - 100 / (1 + rs);
    }

    /** 收盘确认突破：现价高于前 n 期最高收盘价 */
    public static boolean breakout(PriceHistory history, int n) {
        List<Double> window = history.recent(n + 1);
        if (window.size() < n + 1) {
            return false;
        }
        double current = window.get(window.size() - 1);
        double max = 0;
        for (int i = 0; i < window.size() - 1; i++) {
            max = Math.max(max, window.get(i));
        }
        return current > max;
    }

    /**
     * 放量判断（成交额口径，跨价位可比）：当前分钟成交额 ≥ max(300 元, 2 × 均量)。
     * 均量下限 100 元防除零：三 AI 微市场里第一笔有意义的成交即可视为放量，
     * 此后按 2 倍均量严格判定。
     */
    public static boolean volumeSurge(double notionalNow, double avgNotional) {
        return notionalNow >= Math.max(300, 2 * Math.max(avgNotional, 100));
    }

    /** 偏好派「每次加仓前必须列出至少两条反方证据」的证据池（轮换取两条） */
    public static String[] counterArgs(int seedIndex) {
        String[] pool = {
                "近期涨幅已大，存在回踩风险",
                "行业整体情绪偏弱，放量持续性存疑",
                "短期均线乖离率偏高，追入性价比一般",
                "市场风险偏好波动，黑天鹅不可排除"};
        int i = Math.floorMod(seedIndex, pool.length);
        int j = Math.floorMod(seedIndex + 1 + seedIndex / pool.length, pool.length);
        if (j == i) {
            j = Math.floorMod(i + 1, pool.length);
        }
        return new String[] { pool[i], pool[j] };
    }

    /** 价格取整到 0.01 */
    public static double round2(double value) {
        return Math.round(value * 100) / 100.0;
    }

    public static double clamp(double value, double lo, double hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
