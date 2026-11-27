package com.trading.market;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v2.4 前一天真实新闻接入（一次性取数，非实时爬取）：
 * 启动时向新浪财经个股新闻页拉取每个标的「前一个交易日」的新闻标题（带精确时分），
 * 过滤板块/大盘级噪音、问答式条目，按标题相似度去重，再用扩展中文财经词典打情绪分，
 * 返回按时间排序的 {@link TimedNews} 列表，供 GUI 映射到当日 1 分钟 K 线会话内触发。
 *
 * <p>与 v2.0 的「昨开价」同套路：只取一次、只取前一天，之后不再碰网络；
 * 网络失败返回空列表，市场照常磋商运行（新闻不是必需品，管理员手动发布/随机新闻仍可兜底）。
 * 控制台实验路径（com.trading.Main）完全不使用本类。
 */
public final class RealNewsFetcher {

    /** 单条真实新闻：原始发布时间（前一个交易日）+ 情绪分 impact ∈ [-1,1] */
    public record TimedNews(String symbol, String headline, double impact, LocalTime time) {
        public String describe() {
            return String.format("%02d:%02d %s (impact %+.2f)", time.getHour(), time.getMinute(), headline, impact);
        }
    }

    /** 每家公司每天最多接入的条数（防止同一主题刷屏、也避免开盘时新闻墙） */
    private static final int MAX_PER_SYMBOL = 5;

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 8000;

    private static final String SINA_URL =
            "https://vip.stock.finance.sina.com.cn/corp/view/vCB_AllNewsStock.php?symbol=%s&Page=%d";

    /** 最多翻到第几页（当天新闻会被当日新条目不断下挤，翻页才能拿到早盘条目） */
    private static final int MAX_PAGES = 3;

    /** 公司名提及过滤：标题必须提到公司简称或股票代码（滤掉「国家电网」「COP31」这类沾边新闻） */
    private static final Map<String, String[]> COMPANY_ALIASES = Map.of(
            "600519", new String[] { "茅台" },
            "600000", new String[] { "浦发" },
            "300750", new String[] { "宁德时代", "CATL" },   // 不加裸「宁德」：会误入「宁德市」「宁德分行」等无关新闻
            "002594", new String[] { "比亚迪" },
            "688981", new String[] { "中芯" });

    /** 板块/大盘级噪音：标题里出现这些字样的条目直接过滤（与公司级事件无关） */
    private static final String[] NOISE_PATTERNS = {
            "主力动向", "特大单", "资金流出榜", "资金流入榜", "净流出资金超", "净流入资金超",
            "盘后交易", "大宗交易", "百元股", "ETF", "龙虎榜", "收评", "复盘", "早报", "早参",
            "财闻联播", "融资融券", "融资客", "机构调研", "金价", "两市成交", "港股收盘",
            "港股周观点", "港股通活跃成交", "概念上涨", "概念下跌", "行业跟踪", "行业资金流出",
            "主力资金"
    };

    /** 中文利好词典：KeywordSentimentAnalyzer 中文词典的超集（仅本类使用，控制台不受影响） */
    private static final String[] POSITIVE_CN = {
            "回购", "增长", "超预期", "上调", "创新", "盈利", "利好", "大涨", "突破",
            "合作", "增持", "分红", "扭亏", "升级", "畅销", "强劲", "复苏", "签约",
            "领涨", "新高", "净买入", "加仓", "中标", "获批", "涨价", "放榜", "走强",
            "连涨", "增资", "红利", "扩产", "加码", "提速", "回暖", "落地", "斩获",
            "净流入", "续创", "提振", "订单增长", "供不应求", "涨停",
            "购回", "提价", "摘帽", "满产", "补货", "放量"
    };

    /** 中文利空词典：KeywordSentimentAnalyzer 中文词典的超集（仅本类使用，控制台不受影响） */
    private static final String[] NEGATIVE_CN = {
            "召回", "诉讼", "监管", "调查", "罚款", "下滑", "不及预期", "下调", "亏损",
            "裁员", "短缺", "暴跌", "违约", "减持", "丑闻", "故障", "退市", "疲软",
            "跌破", "新低", "致歉", "起火", "维权", "装反", "失误", "事故", "净流出",
            "缩水", "承压", "爆雷", "违规", "立案", "处罚", "投诉", "质疑", "出清",
            "降价", "抛售", "受限", "中止", "停产", "侵权", "索赔", "转亏", "跌停",
            "质押", "出质", "冻结", "查封", "爆炸", "解禁"
    };

    private RealNewsFetcher() {}

    /** 前一个交易日：从昨天往回走，跳过周六周日（节假日未内置，遇到长假新闻偏少、不影响运行） */
    public static LocalDate previousTradingDay() {
        LocalDate date = LocalDate.now().minusDays(1);
        while (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
            date = date.minusDays(1);
        }
        return date;
    }

    /**
     * 拉取全部标的在前一交易日的真实新闻（并发、单标的失败不影响其他）。
     * 返回按发布时间排序的列表；网络整体失败时返回空列表。
     */
    public static List<TimedNews> fetchAll(List<String> symbols) {
        LocalDate target = previousTradingDay();
        List<TimedNews> result = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(8, symbols.size())));
        List<Future<?>> futures = new ArrayList<>();
        for (String symbol : symbols) {
            futures.add(pool.submit(() -> {
                try {
                    result.addAll(fetchOne(symbol, target));
                } catch (Exception ignored) {
                    // 单标的抓取失败：静默跳过，市场照常运行
                }
            }));
        }
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (Exception ignored) {
                // 不应发生：任务内部已捕获异常
            }
        }
        pool.shutdown();
        result.sort(Comparator.comparing(TimedNews::time).thenComparing(TimedNews::symbol));
        return result;
    }

    /** 抓取单标的当日新闻并完成 过滤 → 去重 → 打分 → 截断 全流程 */
    private static List<TimedNews> fetchOne(String symbol, LocalDate target) throws Exception {
        // 页面形如：2026-11-11&nbsp;22:42&nbsp;&nbsp;<a target='_blank' href='…'>标题</a>
        Pattern row = Pattern.compile(
                Pattern.quote(target.toString()) + "&nbsp;(\\d{2}:\\d{2})&nbsp;&nbsp;<a[^>]*href='[^']+'>([^<]{4,90})</a>");
        List<TimedNews> kept = new ArrayList<>();
        for (int page = 1; page <= MAX_PAGES; page++) {
            Matcher matcher = row.matcher(fetchPage(symbol, page));
            boolean foundTargetDate = false;
            while (matcher.find()) {
                foundTargetDate = true;
                try {
                    LocalTime time = LocalTime.parse(matcher.group(1));
                    String headline = cleanTitle(matcher.group(2));
                    if (isNoise(headline) || isQuestionSpam(headline) || !mentionsCompany(symbol, headline)
                            || headline.length() < 6 || isDuplicate(kept, headline)) {
                        continue;
                    }
                    kept.add(new TimedNews(symbol, headline, score(headline), time));
                } catch (Exception ignored) {
                    // 时间解析失败的行跳过
                }
            }
            if (!foundTargetDate) {
                break;   // 该页已没有目标日的条目，停止翻页
            }
        }
        // 每公司最多 5 条：优先情绪分绝对值大的（更能驱动三 AI 反应），同分取更晚发布的
        kept.sort(Comparator.comparingDouble((TimedNews n) -> Math.abs(n.impact())).reversed()
                .thenComparing(Comparator.comparing(TimedNews::time).reversed()));
        return kept.size() > MAX_PER_SYMBOL ? new ArrayList<>(kept.subList(0, MAX_PER_SYMBOL)) : kept;
    }

    /** 抓取单页（GBK 解码） */
    private static String fetchPage(String symbol, int page) throws Exception {
        String apiCode = (symbol.startsWith("6") ? "sh" : "sz") + symbol;
        HttpURLConnection conn = (HttpURLConnection) new URL(String.format(SINA_URL, apiCode, page)).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), Charset.forName("GBK")))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        }
    }

    /** 公司名提及过滤：标题须提到公司简称或股票代码（未知标的不过滤） */
    private static boolean mentionsCompany(String symbol, String headline) {
        String[] aliases = COMPANY_ALIASES.get(symbol);
        if (aliases == null) {
            return true;
        }
        if (headline.contains(symbol)) {
            return true;
        }
        for (String alias : aliases) {
            if (headline.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    /** 标题清洗：去 HTML 实体与首尾空白 */
    private static String cleanTitle(String title) {
        return title.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").trim();
    }

    /** 板块/大盘噪音过滤 */
    private static boolean isNoise(String headline) {
        for (String pattern : NOISE_PATTERNS) {
            if (headline.contains(pattern)) {
                return true;
            }
        }
        return false;
    }

    /** 内容农场式问答条目（“××会不会××啊？”）：结尾是问句的直接过滤 */
    private static boolean isQuestionSpam(String headline) {
        return headline.endsWith("？") || headline.endsWith("?")
                || headline.endsWith("啊？") || headline.endsWith("吗？");
    }

    /** 标题相似度去重：字符二元组 Jaccard ≥ 0.25 视为同一主题（同题转载/后续报道只留第一条） */
    private static boolean isDuplicate(List<TimedNews> kept, String headline) {
        Set<String> grams = bigrams(headline);
        for (TimedNews item : kept) {
            if (bigramJaccard(grams, bigrams(item.headline())) >= 0.25) {
                return true;
            }
        }
        return false;
    }

    private static double bigramJaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 0;
        }
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return union.isEmpty() ? 0 : (double) inter.size() / union.size();
    }

    private static Set<String> bigrams(String text) {
        Set<String> grams = new HashSet<>();
        for (int i = 0; i + 1 < text.length(); i++) {
            grams.add(text.substring(i, i + 2));
        }
        return grams;
    }

    /** 扩展中文财经词典打分：公式与 KeywordSentimentAnalyzer 一致 —— (利好命中 − 利空命中) / 总命中 */
    private static double score(String headline) {
        int positive = countHits(POSITIVE_CN, headline);
        int negative = countHits(NEGATIVE_CN, headline);
        if (positive == 0 && negative == 0) {
            return 0;
        }
        return (double) (positive - negative) / (positive + negative);
    }

    private static int countHits(String[] words, String text) {
        int hits = 0;
        for (String word : words) {
            if (text.contains(word)) {
                hits++;
            }
        }
        return hits;
    }
}
