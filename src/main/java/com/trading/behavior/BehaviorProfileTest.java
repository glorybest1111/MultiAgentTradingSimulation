package com.trading.behavior;

/**
 * 验证四类模拟画像的参数范围和相对顺序。
 * 不跑仿真、不依赖引擎，可立即运行。
 *
 * <p>运行：{@code java -cp target/classes com.trading.behavior.BehaviorProfileTest}
 */
public final class BehaviorProfileTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testTurnoverSeparation();
        testDispositionMonotonicity();
        testLossAversionRange();
        testNewsBiasSigns();
        testRiskBounds();
        testArchetypeUniqueness();
        System.out.printf("%nBehaviorProfileTest: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    static void testTurnoverSeparation() {
        double over = BehaviorProfile.overconfidentMomentum().monthlyTurnoverTarget;
        double gamble = BehaviorProfile.gambler().monthlyTurnoverTarget;
        double loss = BehaviorProfile.lossAverseConservative().monthlyTurnoverTarget;
        double contra = BehaviorProfile.informedContrarian().monthlyTurnoverTarget;
        check("overconfident preset > 8.8%", over > 0.088);
        check("gambler > 8.8%", gamble > 0.088);
        check("lossaverse < 8.8%", loss < 0.088);
        check("contrarian < 8.8%", contra < 0.088);
        check("overconfident > lossaverse * 3", over > loss * 3);
    }

    static void testDispositionMonotonicity() {
        double loss = BehaviorProfile.lossAverseConservative().dispositionStrength;
        double over = BehaviorProfile.overconfidentMomentum().dispositionStrength;
        double contra = BehaviorProfile.informedContrarian().dispositionStrength;
        check("lossaverse disposition highest", loss > over && loss > contra);
        check("contrarian disposition lowest", contra < over && contra < loss);
    }

    static void testLossAversionRange() {
        double loss = BehaviorProfile.lossAverseConservative().lossAversionLambda;
        check("lossaverse lambda in [2.0, 2.5] (Tversky-Kahneman)", loss >= 2.0 && loss <= 2.5);
        for (String k : new String[]{"overconfident", "gambler", "contrarian"}) {
            double v = BehaviorProfile.preset(k).lossAversionLambda;
            check(k + " lambda >= 1.0", v >= 1.0);
            check(k + " lambda < lossaverse", v < loss);
        }
    }

    static void testNewsBiasSigns() {
        check("contrarian bias < 0 (逆向解读)", BehaviorProfile.informedContrarian().newsDirectionBias < 0);
        check("overconfident bias > 0 (顺势)", BehaviorProfile.overconfidentMomentum().newsDirectionBias > 0);
        check("gambler bias > overconfident (过度外推)",
                BehaviorProfile.gambler().newsDirectionBias
                        > BehaviorProfile.overconfidentMomentum().newsDirectionBias);
        check("contrarian newsSensitivity highest",
                BehaviorProfile.informedContrarian().newsSensitivity
                        > BehaviorProfile.overconfidentMomentum().newsSensitivity);
    }

    static void testRiskBounds() {
        for (String k : new String[]{"overconfident", "lossaverse", "gambler", "contrarian"}) {
            BehaviorProfile p = BehaviorProfile.preset(k);
            check(k + ": maxPos + minCash <= 1", p.maxSinglePositionPct + p.minCashBufferPct <= 1.0);
            check(k + ": maxPos in (0, 0.30]", p.maxSinglePositionPct > 0 && p.maxSinglePositionPct <= 0.30);
        }
        BehaviorProfile loss = BehaviorProfile.lossAverseConservative();
        BehaviorProfile over = BehaviorProfile.overconfidentMomentum();
        check("lossaverse cash buffer > overconfident", loss.minCashBufferPct > over.minCashBufferPct);
        check("lossaverse max position < overconfident", loss.maxSinglePositionPct < over.maxSinglePositionPct);
        check("gambler allows averaging", BehaviorProfile.gambler().downsideAveraging);
        check("lossaverse forbids averaging", !BehaviorProfile.lossAverseConservative().downsideAveraging);
        check("contrarian forbids averaging", !BehaviorProfile.informedContrarian().downsideAveraging);
    }

    static void testArchetypeUniqueness() {
        BehaviorProfile.Archetype o = BehaviorProfile.overconfidentMomentum().archetype;
        BehaviorProfile.Archetype l = BehaviorProfile.lossAverseConservative().archetype;
        BehaviorProfile.Archetype g = BehaviorProfile.gambler().archetype;
        BehaviorProfile.Archetype c = BehaviorProfile.informedContrarian().archetype;
        check("four distinct archetypes",
                o != l && o != g && o != c && l != g && l != c && g != c);
    }

    private static void check(String label, boolean ok) {
        if (ok) { passed++; System.out.println("  PASS  " + label); }
        else    { failed++; System.out.println("  FAIL  " + label); }
    }
}