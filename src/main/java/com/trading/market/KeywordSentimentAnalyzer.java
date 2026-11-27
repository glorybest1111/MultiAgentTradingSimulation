package com.trading.market;

/**
 * 新闻情绪分析器默认实现：基于关键词规则打分（支持英文 + 中文）。
 * 无外部依赖、离线可运行、结果可复现，适合课程实验与回测。
 * 示例：新闻 "Apple sales increase" → score = +1.0；
 *       新闻 "苹果宣布大规模回购" → score = +1.0。
 */
public class KeywordSentimentAnalyzer implements SentimentAnalyzer {

    private static final String[] POSITIVE_WORDS = {
            "record", "upgrade", "beat", "buyback", "growth", "increase",
            "strong", "profit", "partnership", "innovation", "surge", "sales"
    };

    private static final String[] NEGATIVE_WORDS = {
            "recall", "lawsuit", "regulatory", "miss", "drop", "weak",
            "decline", "crash", "layoff", "shortage", "probe", "fine",
            "scandal", "faulty", "selloff", "cautious"
    };

    /** 中文利好关键词（常见财经新闻用语） */
    private static final String[] POSITIVE_WORDS_CN = {
            "回购", "增长", "超预期", "上调", "创新", "盈利", "利好",
            "大涨", "突破", "合作", "增持", "分红", "扭亏", "升级",
            "畅销", "强劲", "复苏", "签约", "领涨", "新高"
    };

    /** 中文利空关键词（常见财经新闻用语） */
    private static final String[] NEGATIVE_WORDS_CN = {
            "召回", "诉讼", "监管", "调查", "罚款", "下滑", "不及预期",
            "下调", "亏损", "裁员", "短缺", "暴跌", "违约", "减持",
            "丑闻", "故障", "退市", "疲软", "跌破", "新低"
    };

    @Override
    public double analyze(String headline) {
        if (headline == null || headline.isBlank()) {
            return 0;
        }
        String text = headline.toLowerCase();
        int positive = countHits(POSITIVE_WORDS, text) + countHits(POSITIVE_WORDS_CN, text);
        int negative = countHits(NEGATIVE_WORDS, text) + countHits(NEGATIVE_WORDS_CN, text);
        if (positive == 0 && negative == 0) {
            return 0;
        }
        return (double) (positive - negative) / (positive + negative);
    }

    private int countHits(String[] words, String text) {
        int hits = 0;
        for (String word : words) {
            if (text.contains(word)) {
                hits++;
            }
        }
        return hits;
    }
}
