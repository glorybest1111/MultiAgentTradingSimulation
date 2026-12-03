package com.trading.behavior;

/**
 * 四类行为画像的实验预设。文献、机制及参数适用范围见 README-behavior.md。
 * 各画像的仓位、新闻权重和交易阈值属于课程实验设定。
 */
public final class BehaviorProfile {

    /** 四类实证画像的标签，供 Agent 内部差异化分派使用。 */
    public enum Archetype {
        OVERCONFIDENT, LOSS_AVERSE, GAMBLER, CONTRARIAN
    }

    public Archetype archetype;

    // ---- 第一层：偏差强度 ----
    public double newsSensitivity;      // 0..1
    public double newsDirectionBias;    // -1 逆向 .. +1 顺势
    public double dispositionStrength;  // 0..1
    public double lossAversionLambda;   // 1.0 .. 2.5
    public double lotteryPreference;    // 0..1

    // ---- 第二层：交易行为 ----
    public double monthlyTurnoverTarget;   // 换手目标（相对权益）
    public int    entryConfirmationBars;   // 入场价格确认
    public double realizeGainThreshold;    // 卖盈阈值
    public double realizeLossReluctance;   // 0..1，越高越扛亏

    // ---- 第三层：风控 ----
    public double maxSinglePositionPct;
    public double minCashBufferPct;
    public boolean downsideAveraging;

    // ---- 运行期换算 ----
    /** 多少个 tick 视为"一个月"。默认与 Main 的 300 期实验对齐。 */
    public int ticksPerMonth = 300;

    public static BehaviorProfile overconfidentMomentum() {
        BehaviorProfile p = new BehaviorProfile();
        p.archetype = Archetype.OVERCONFIDENT;
        p.newsSensitivity = 0.25; p.newsDirectionBias = 0.3;
        p.dispositionStrength = 0.70; p.lossAversionLambda = 1.50;
        p.lotteryPreference = 0.35;
        p.monthlyTurnoverTarget = 0.18; p.entryConfirmationBars = 0;
        p.realizeGainThreshold = 0.04; p.realizeLossReluctance = 0.70;
        p.maxSinglePositionPct = 0.20; p.minCashBufferPct = 0.05;
        p.downsideAveraging = true;
        return p;
    }

    public static BehaviorProfile lossAverseConservative() {
        BehaviorProfile p = new BehaviorProfile();
        p.archetype = Archetype.LOSS_AVERSE;
        p.newsSensitivity = 0.40; p.newsDirectionBias = 0.0;
        p.dispositionStrength = 0.95; p.lossAversionLambda = 2.25;
        p.lotteryPreference = 0.05;
        p.monthlyTurnoverTarget = 0.03; p.entryConfirmationBars = 3;
        p.realizeGainThreshold = 0.10; p.realizeLossReluctance = 0.90;
        p.maxSinglePositionPct = 0.08; p.minCashBufferPct = 0.30;
        p.downsideAveraging = false;
        return p;
    }

    public static BehaviorProfile gambler() {
        BehaviorProfile p = new BehaviorProfile();
        p.archetype = Archetype.GAMBLER;
        p.newsSensitivity = 0.60; p.newsDirectionBias = 0.6;
        p.dispositionStrength = 0.50; p.lossAversionLambda = 1.75;
        p.lotteryPreference = 0.90;
        p.monthlyTurnoverTarget = 0.14; p.entryConfirmationBars = 1;
        p.realizeGainThreshold = 0.05; p.realizeLossReluctance = 0.60;
        p.maxSinglePositionPct = 0.15; p.minCashBufferPct = 0.10;
        p.downsideAveraging = true;
        return p;
    }

    public static BehaviorProfile informedContrarian() {
        BehaviorProfile p = new BehaviorProfile();
        p.archetype = Archetype.CONTRARIAN;
        p.newsSensitivity = 0.85; p.newsDirectionBias = -0.5;
        p.dispositionStrength = 0.25; p.lossAversionLambda = 1.75;
        p.lotteryPreference = 0.10;
        p.monthlyTurnoverTarget = 0.06; p.entryConfirmationBars = 2;
        p.realizeGainThreshold = 0.15; p.realizeLossReluctance = 0.30;
        p.maxSinglePositionPct = 0.12; p.minCashBufferPct = 0.15;
        p.downsideAveraging = false;
        return p;
    }

    public static BehaviorProfile preset(String key) {
        switch (key) {
            case "overconfident": return overconfidentMomentum();
            case "lossaverse":    return lossAverseConservative();
            case "gambler":       return gambler();
            case "contrarian":    return informedContrarian();
            default: throw new IllegalArgumentException("unknown profile: " + key);
        }
    }
}