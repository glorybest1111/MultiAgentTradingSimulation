package com.trading.account;

import com.trading.model.Side;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 交易账户：现金 + 持仓 + 已实现盈亏 + 手续费 + 空头/保证金。
 *
 * <p>持仓按股票标的分别记账（{@code positions}/{@code avgCosts} 两表），
 * 多头用正数表示，空头用负数表示；{@link #getPosition(String)} 返回某标的净持仓，
 * 无参的 {@link #getPosition()} 返回全部标的净持仓之和（兼容旧单标的 API）。
 * 空头相关的 {@code shortPosition} / {@code borrowedShares} / {@code margin} /
 * {@code loanInterest} 四个字段仍为账户级汇总，用于做空额度、保证金占用与强平风控。
 *
 * <p>账户状态是本系统的「钱」，所有变更方法均为线程安全
 * （GUI 线程、Timer 线程、AI 托管线程可能并发操作同一账户）。
 */
public class Account {

    /** 无参兼容 API 的默认标的（旧版单标的行为） */
    public static final String DEFAULT_SYMBOL = "AAPL";

    private final ReentrantLock lock = new ReentrantLock();

    private final String name;
    private double cash;
    private final Map<String, Integer> positions = new HashMap<>(); // 各标的净持仓：正 = 多头，负 = 空头
    private final Map<String, Double> avgCosts = new HashMap<>();   // 各标的持仓均价（加权平均成本）
    private double realizedPnl;      // 已实现盈亏
    private double totalFees;        // 累计手续费
    private int tradeCount;          // 累计成交笔数

    // ---------------- 做空相关 ----------------
    private int shortPosition;       // 当前空头持仓绝对数量（借券未平数量）
    private int borrowedShares;      // 累计借入股票数量
    private double margin;           // 被占用的保证金
    private double loanInterest;     // 累计借券利息

    public Account(String name, double initialCash) {
        this.name = name;
        this.cash = initialCash;
    }

    // ---------------- 结算 ----------------

    /**
     * 结算一笔成交：买方按成交额 + 手续费扣现金，卖方按成交额 - 手续费收现金。
     */
    public void applyFill(Side side, double price, int quantity, double fee) {
        applyFill(DEFAULT_SYMBOL, side, price, quantity, fee);
    }

    /** 多股票版结算：按订单标的记入对应持仓 */
    public void applyFill(String symbol, Side side, double price, int quantity, double fee) {
        lock.lock();
        try {
            totalFees += fee;
            tradeCount++;
            if (side == Side.BUY) {
                buy(symbol, price, quantity);
                cash -= price * quantity + fee;
            } else {
                sell(symbol, price, quantity);
                cash += price * quantity - fee;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 状态封存恢复（v2.1 退出登录「保留数据」续玩）：把现金 / 各标的持仓与成本 /
     * 盈亏统计整体覆盖为存档值。做空相关状态清零（图形界面未开做空）。
     */
    public void restoreState(double cash, Map<String, Integer> positions,
                             Map<String, Double> avgCosts, double realizedPnl,
                             double totalFees, int tradeCount) {
        lock.lock();
        try {
            this.cash = cash;
            this.positions.clear();
            this.positions.putAll(positions);
            this.avgCosts.clear();
            this.avgCosts.putAll(avgCosts);
            this.realizedPnl = realizedPnl;
            this.totalFees = totalFees;
            this.tradeCount = tradeCount;
            this.shortPosition = 0;
            this.borrowedShares = 0;
            this.margin = 0;
            this.loanInterest = 0;
        } finally {
            lock.unlock();
        }
    }

    private void buy(String symbol, double price, int quantity) {
        int position = positions.getOrDefault(symbol, 0);
        double avgCost = avgCosts.getOrDefault(symbol, 0.0);
        if (position < 0) {
            // 先平空头（买券还券）
            int cover = Math.min(-position, quantity);
            realizedPnl += (avgCost - price) * cover;
            position += cover;
            shortPosition = Math.max(0, shortPosition - cover);
            releaseMargin(cover, avgCost);
            positions.put(symbol, position);
            if (position == 0) {
                avgCosts.remove(symbol);
            }
            int rest = quantity - cover;
            if (rest > 0) {
                openPosition(symbol, price, rest);
            }
        } else {
            openPosition(symbol, price, quantity);
        }
    }

    private void sell(String symbol, double price, int quantity) {
        int position = positions.getOrDefault(symbol, 0);
        double avgCost = avgCosts.getOrDefault(symbol, 0.0);
        if (position > 0) {
            // 先平多头
            int close = Math.min(position, quantity);
            realizedPnl += (price - avgCost) * close;
            position -= close;
            positions.put(symbol, position);
            if (position == 0) {
                avgCosts.remove(symbol);
            }
            int rest = quantity - close;
            if (rest > 0) {
                openShort(symbol, price, rest);
            }
        } else {
            // 已有空头或空仓 → 建立/加大空头
            openShort(symbol, price, quantity);
        }
    }

    private void openPosition(String symbol, double price, int quantity) {
        int position = positions.getOrDefault(symbol, 0);
        double oldQuantity = position;
        double avgCost = avgCosts.getOrDefault(symbol, 0.0);
        double newAvgCost = (avgCost * oldQuantity + price * quantity) / (oldQuantity + quantity);
        avgCosts.put(symbol, newAvgCost);
        positions.put(symbol, position + quantity);
    }

    private void openShort(String symbol, double price, int quantity) {
        int position = positions.getOrDefault(symbol, 0);
        double avgCost = avgCosts.getOrDefault(symbol, 0.0);
        if (position < 0) {
            avgCosts.put(symbol, (avgCost * (-position) + price * quantity) / (-position + quantity));
        } else {
            avgCosts.put(symbol, price);
        }
        positions.put(symbol, position - quantity);
        shortPosition += quantity;
        borrowedShares += quantity;
    }

    private void releaseMargin(int coveredQuantity, double avgPrice) {
        if (margin <= 0 || borrowedShares <= 0) {
            return;
        }
        double released = avgPrice * coveredQuantity * (margin / Math.max(1, borrowedShares * avgPrice));
        margin = Math.max(0, margin - released);
    }

    // ---------------- 保证金 ----------------

    /** 卖出开仓（或加大空头）所需的持仓保证金总额 */
    public double requiredMargin(double price, int additionalShortQuantity) {
        lock.lock();
        try {
            int projectedShort = shortPosition + additionalShortQuantity;
            return projectedShort * price * initialMarginRate;
        } finally {
            lock.unlock();
        }
    }

    private double initialMarginRate = 0.50;
    private double maintenanceMarginRate = 0.30;

    public void setInitialMarginRate(double rate) {
        lock.lock();
        try {
            this.initialMarginRate = rate;
        } finally {
            lock.unlock();
        }
    }

    public void setMaintenanceMarginRate(double rate) {
        lock.lock();
        try {
            this.maintenanceMarginRate = rate;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 冻结并占用开空所需的保证金。若现金不足以缴纳则失败。
     */
    public boolean reserveMargin(double price, int quantity) {
        lock.lock();
        try {
            double need = price * quantity * initialMarginRate;
            if (cash < need) {
                return false;
            }
            cash -= need;
            margin += need;
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 归还保证金（平空后由外部调用） */
    public double releaseAllMargin() {
        lock.lock();
        try {
            double released = margin;
            cash += released;
            margin = 0;
            return released;
        } finally {
            lock.unlock();
        }
    }

    /** 计提一期借券利息 */
    public double accrueBorrowInterest(double price, double perTickRate) {
        lock.lock();
        try {
            if (shortPosition <= 0) {
                return 0;
            }
            double interest = shortPosition * price * perTickRate;
            loanInterest += interest;
            cash -= interest;
            return interest;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 维持保证金检查：权益 / 空头市值 低于维持比例时判定为爆仓。
     * 无空头时永远返回 false。
     */
    public boolean isMarginCall(double markPrice) {
        lock.lock();
        try {
            if (shortPosition <= 0) {
                return false;
            }
            double exposure = shortPosition * markPrice;
            if (exposure <= 0) {
                return false;
            }
            double equityValue = equity(markPrice) + margin;
            return equityValue / exposure < maintenanceMarginRate;
        } finally {
            lock.unlock();
        }
    }

    // ---------------- 查询 ----------------

    /** 净值 = 现金 + 各标的持仓市值（全部标的按同一市价标记；单标的场景与旧版一致） */
    public double equity(double markPrice) {
        lock.lock();
        try {
            double value = cash;
            for (Map.Entry<String, Integer> entry : positions.entrySet()) {
                value += entry.getValue() * markPrice;
            }
            return value;
        } finally {
            lock.unlock();
        }
    }

    /** 多股票版净值：每个标的按各自市价标记；价格表中缺失的标的按 0 计价 */
    public double equity(Map<String, Double> markPrices) {
        lock.lock();
        try {
            double value = cash;
            for (Map.Entry<String, Integer> entry : positions.entrySet()) {
                Double price = markPrices.get(entry.getKey());
                value += entry.getValue() * (price == null ? 0.0 : price);
            }
            return value;
        } finally {
            lock.unlock();
        }
    }

    /** 总权益 = 现金 + 各标的市值 + 被占用的保证金 */
    public double totalEquity(double markPrice) {
        lock.lock();
        try {
            double value = cash + margin;
            for (Map.Entry<String, Integer> entry : positions.entrySet()) {
                value += entry.getValue() * markPrice;
            }
            return value;
        } finally {
            lock.unlock();
        }
    }

    /** 收益率 = (净值 - 初始资金) / 初始资金 */
    public double returnRate(double initialCash, double markPrice) {
        return (equity(markPrice) - initialCash) / initialCash;
    }

    public String getName() {
        return name;
    }

    public double getCash() {
        lock.lock();
        try {
            return cash;
        } finally {
            lock.unlock();
        }
    }

    /** 某一标的的净持仓（正 = 多头，负 = 空头；未持有返回 0） */
    public int getPosition(String symbol) {
        lock.lock();
        try {
            return positions.getOrDefault(symbol, 0);
        } finally {
            lock.unlock();
        }
    }

    /** 全部标的净持仓之和（兼容旧单标的 API） */
    public int getPosition() {
        lock.lock();
        try {
            int total = 0;
            for (int position : positions.values()) {
                total += position;
            }
            return total;
        } finally {
            lock.unlock();
        }
    }

    /** 各标的持仓明细（管理员监控/用户终端展示用） */
    public Map<String, Integer> getPositions() {
        lock.lock();
        try {
            return new HashMap<>(positions);
        } finally {
            lock.unlock();
        }
    }

    /** 某一标的的持仓均价（未持有返回 0） */
    public double getAvgCost(String symbol) {
        lock.lock();
        try {
            return avgCosts.getOrDefault(symbol, 0.0);
        } finally {
            lock.unlock();
        }
    }

    /** 持仓均价（多标的时返回第一个记账标的的均价，兼容旧单标的 API） */
    public double getAvgCost() {
        lock.lock();
        try {
            return avgCosts.isEmpty() ? 0.0 : avgCosts.values().iterator().next();
        } finally {
            lock.unlock();
        }
    }

    public double getRealizedPnl() {
        lock.lock();
        try {
            return realizedPnl;
        } finally {
            lock.unlock();
        }
    }

    public double getTotalFees() {
        lock.lock();
        try {
            return totalFees;
        } finally {
            lock.unlock();
        }
    }

    public int getTradeCount() {
        lock.lock();
        try {
            return tradeCount;
        } finally {
            lock.unlock();
        }
    }

    public int getShortPosition() {
        lock.lock();
        try {
            return shortPosition;
        } finally {
            lock.unlock();
        }
    }

    public int getBorrowedShares() {
        lock.lock();
        try {
            return borrowedShares;
        } finally {
            lock.unlock();
        }
    }

    public double getMargin() {
        lock.lock();
        try {
            return margin;
        } finally {
            lock.unlock();
        }
    }

    public double getLoanInterest() {
        lock.lock();
        try {
            return loanInterest;
        } finally {
            lock.unlock();
        }
    }

    public double getMaintenanceMarginRate() {
        lock.lock();
        try {
            return maintenanceMarginRate;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String toString() {
        return String.format("Account{%s cash=%.2f pos=%d short=%d margin=%.2f pnl=%.2f}",
                name, getCash(), getPosition(), getShortPosition(), getMargin(), getRealizedPnl());
    }
}
