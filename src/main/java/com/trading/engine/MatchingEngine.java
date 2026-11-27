package com.trading.engine;

import com.trading.model.Order;
import com.trading.model.OrderType;
import com.trading.model.Side;
import com.trading.model.Trade;
import com.trading.risk.MarketContext;
import com.trading.risk.OrderValidator;
import com.trading.risk.SlippageModel;
import com.trading.risk.ValidationResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 撮合引擎：按「价格优先 + 时间优先」撮合买卖双方。
 * 支持限价单、市价单（簿深不足时用滑点模型模拟更深层流动性）、
 * 止损单（市价触及触发价后自动转市价单）、IOC（未成交部分立即取消）、冰山单（分批可见）。
 *
 * <p>多股票支持：订单簿 / 最新价 / 虚拟深度按订单标的（{@link Order#getSymbol()}）
 * 分别维护，订单天然携带标的，同一引擎可撮合任意数量的股票。
 * 无参兼容 API（{@link #getOrderBook()} / {@link #setLastPrice(double)} 等）
 * 作用于「首个使用的标的」。
 *
 * <p>并发模型：GUI 线程、Timer 线程、AI 托管线程可能同时下单，
 * 因此所有会修改订单簿状态的入口（submitOrder / cancelOrder / triggerStopOrders）
 * 都用同一把锁串行化，保证「检查最优价→成交→减仓」是原子的。
 *
 * <p>扩展点（默认关闭，注入后才生效）：
 * <ul>
 *   <li>{@link OrderValidator}：撮合前的风控拦截（涨跌停 / 熔断）</li>
 *   <li>{@link ShortSellPolicy}：做空权限与保证金校验</li>
 * </ul>
 */
public class MatchingEngine {

    /** 虚拟流动性提供方名称：簿深耗尽时的成交对手 */
    public static final String LIQUIDITY_POOL = "LIQUIDITY_POOL";

    /** 无参兼容 API 的默认标的（主标的未确定时的回退） */
    private static final String DEFAULT_SYMBOL = "AAPL";

    private final Map<String, OrderBook> books = new HashMap<>();
    private final List<Order> stopOrders = new ArrayList<>();
    private final SlippageModel slippage;
    private final Object bookLock = new Object();

    private final Map<String, Double> lastPrices = new HashMap<>();          // 各标的市价
    private final Map<String, Integer> virtualUsedBySymbol = new HashMap<>(); // 各标的已消耗虚拟深度（每期重置）
    private volatile String primarySymbol;          // 首个使用的标的（无参兼容 API 的对象）
    private volatile double legacyLastPrice = Double.NaN; // 兼容 setLastPrice(double)：无标的归属时的回退市价

    private volatile OrderValidator validator;
    private volatile ShortSellPolicy shortSellPolicy;
    private int rejectedCount;

    public MatchingEngine() {
        this(new SlippageModel(0.10));
    }

    public MatchingEngine(SlippageModel slippage) {
        this.slippage = slippage;
    }

    /** 注入风控拦截器（涨跌停 / 熔断），null 表示不启用风控 */
    public void setValidator(OrderValidator validator) {
        this.validator = validator;
    }

    /** 注入做空策略，null 表示不做做空校验 */
    public void setShortSellPolicy(ShortSellPolicy policy) {
        this.shortSellPolicy = policy;
    }

    /** 风控拒单计数（GUI 风控面板展示用） */
    public int getRejectedCount() {
        return rejectedCount;
    }

    /** 更新最新市价（兼容旧单标的用法：写入回退市价；若主标的已确定则同步写入主标的） */
    public void setLastPrice(double price) {
        legacyLastPrice = price;
        synchronized (bookLock) {
            if (primarySymbol != null) {
                lastPrices.put(primarySymbol, price);
            }
        }
    }

    /** 多股票版：更新指定标的最新市价（首个标的自动成为无参兼容 API 的主标的） */
    public void setLastPrice(String symbol, double price) {
        synchronized (bookLock) {
            if (primarySymbol == null) {
                primarySymbol = symbol;
            }
            lastPrices.put(symbol, price);
        }
    }

    /** 重置本期的虚拟流动性深度（每期开始交易前调用，重置全部标的） */
    public void resetVirtualDepth() {
        synchronized (bookLock) {
            virtualUsedBySymbol.clear();
        }
    }

    /** 主标的市价（兼容旧单标的用法；未确定时为 NaN） */
    public double getLastPrice() {
        synchronized (bookLock) {
            Double price = primarySymbol == null ? null : lastPrices.get(primarySymbol);
            return price == null ? legacyLastPrice : price;
        }
    }

    /** 指定标的市价；从未更新过时返回 NaN */
    public double getLastPrice(String symbol) {
        synchronized (bookLock) {
            Double price = lastPrices.get(symbol);
            return price == null ? legacyLastPrice : price;
        }
    }

    /** 取（必要时创建）某标的的订单簿；调用方须持有 bookLock */
    private OrderBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, key -> new OrderBook());
    }

    /**
     * 提交订单并撮合。
     * 主动方吃掉对手盘挂单时按挂单价成交（限价单获得价格改善）；
     * 市价单在簿深不足时进入有限容量的虚拟深度逐层成交（滑点模型），
     * 虚拟深度耗尽后剩余部分取消（模拟流动性不足）。
     *
     * @return 本次产生的成交；被风控拒绝时返回空列表
     */
    public List<Trade> submitOrder(Order order) {
        return submitOrder(order, -1, System.currentTimeMillis());
    }

    /**
     * @param referencePrice 参考价（初始价），用于风控上下文；传负数表示不启用
     * @param nowMillis      当前时间戳
     */
    public List<Trade> submitOrder(Order order, double referencePrice, long nowMillis) {
        return submitOrder(order, referencePrice, nowMillis, 0);
    }

    /**
     * @param tick 当前仿真周期，供风控规则（熔断）判断用
     */
    public List<Trade> submitOrder(Order order, double referencePrice, long nowMillis, int tick) {
        return submitOrderInternal(order, referencePrice, nowMillis, tick);
    }

    private List<Trade> submitOrderInternal(Order order, double referencePrice, long nowMillis, int tick) {
        // 止损单先挂起，等待市价触发
        if (order.getType() == OrderType.STOP) {
            synchronized (bookLock) {
                stopOrders.add(order);
            }
            return Collections.emptyList();
        }

        String symbol = order.getSymbol();
        OrderValidator currentValidator = validator;
        if (currentValidator != null && referencePrice > 0) {
            MarketContext context = new MarketContext(symbol, getLastPrice(symbol), referencePrice, tick, nowMillis);
            ValidationResult result = currentValidator.validate(order, context);
            if (!result.isAccepted()) {
                rejectedCount++;
                return Collections.emptyList();
            }
        }

        ShortSellPolicy policy = shortSellPolicy;
        if (policy != null && order.getSide() == Side.SELL) {
            double reference = Double.isNaN(order.getPrice()) || order.getPrice() <= 0
                    ? getLastPrice(symbol) : order.getPrice();
            ValidationResult result = policy.checkSell(order.getTraderName(), symbol,
                    reference, order.getQuantity());
            if (!result.isAccepted()) {
                rejectedCount++;
                return Collections.emptyList();
            }
        }

        List<Trade> trades = new ArrayList<>();
        boolean isMarket = order.getType() == OrderType.MARKET;
        boolean isBuy = order.getSide() == Side.BUY;
        String aggressorReason = order.isStopTriggered()
                ? "stop-loss triggered, converted to market order"
                : "aggressor crossed the spread";

        synchronized (bookLock) {
            OrderBook orderBook = bookFor(symbol);
            if (primarySymbol == null) {
                primarySymbol = symbol;
            }
            double lastPrice = getLastPrice(symbol);
            if (Double.isNaN(lastPrice) && Double.isFinite(order.getPrice()) && order.getPrice() > 0) {
                lastPrices.put(symbol, order.getPrice());
                lastPrice = order.getPrice();
            }
            int virtualUsed = virtualUsedBySymbol.getOrDefault(symbol, 0);

            while (order.getQuantity() > 0) {
                Order best = isBuy ? orderBook.getBestAsk() : orderBook.getBestBid();
                boolean priceCross = best != null && (isMarket
                        || (isBuy ? order.getPrice() >= best.getPrice() : order.getPrice() <= best.getPrice()));

                if (priceCross) {
                    int quantity = Math.min(order.getQuantity(), best.effectiveQuantity());
                    double tradePrice = best.getPrice();
                    Trade trade = isBuy
                            ? new Trade(order, best, tradePrice, quantity, aggressorReason)
                            : new Trade(best, order, tradePrice, quantity, aggressorReason);
                    trades.add(trade);
                    order.reduceQuantity(quantity);
                    best.reduceQuantity(quantity);
                    lastPrices.put(symbol, tradePrice);
                    lastPrice = tradePrice;   // 滑点阶梯锚定本次撮合的最新成交价（与旧版单标的行为一致）
                    if (best.getQuantity() == 0) {
                        orderBook.removeOrder(best);
                    }
                    // 冰山单：effectiveQuantity 自动补充下一个切片，无需额外处理
                    if (!isBuy && shortSellPolicy != null) {
                        shortSellPolicy.onSellFill(order.getTraderName(), symbol, tradePrice, quantity);
                    }
                } else if (isMarket && virtualUsed < slippage.virtualCapacity()) {
                    // 簿深不足：进入有限容量的虚拟深度，逐层恶化成交价（按 0.01 最小变动价位取整）
                    int level = slippage.levelFor(virtualUsed);
                    int quantity = Math.min(order.getQuantity(), slippage.remainingInLevel(virtualUsed));
                    double execPrice = Math.round(slippage.priceAfterLevels(lastPrice, level, order.getSide()) * 100) / 100.0;
                    Order counterparty = new Order(
                            symbol,
                            isBuy ? Side.SELL : Side.BUY,
                            OrderType.MARKET,
                            execPrice,
                            quantity,
                            LIQUIDITY_POOL);
                    Trade trade = isBuy
                            ? new Trade(order, counterparty, execPrice, quantity,
                                    "slippage: order book depth exhausted, virtual level " + level)
                            : new Trade(counterparty, order, execPrice, quantity,
                                    "slippage: order book depth exhausted, virtual level " + level);
                    trades.add(trade);
                    order.reduceQuantity(quantity);
                    virtualUsed += quantity;
                    // 注意：虚拟成交不更新 lastPrice——价格阶梯锚定本期市场价格，
                    // 避免基础价漂移导致重复加价
                } else {
                    // 限价单不交叉或流动性耗尽（市价单剩余取消）
                    break;
                }
            }
            virtualUsedBySymbol.put(symbol, virtualUsed);

            // 剩余部分：限价单挂入订单簿；IOC 与市价单直接取消
            if (order.getQuantity() > 0 && !isMarket && order.getType() != OrderType.IOC) {
                orderBook.addOrder(order);
            }
        }
        return trades;
    }

    /**
     * 检查所有止损单，市价触及触发价后转为市价单执行。
     *
     * @param marketPrice     当前市价
     * @param referencePrice  参考价（用于风控上下文），传负数表示不启用
     */
    public List<Trade> triggerStopOrders(double marketPrice, double referencePrice, long nowMillis) {
        List<Trade> triggeredTrades = new ArrayList<>();
        List<Order> toTrigger = new ArrayList<>();
        synchronized (bookLock) {
            Iterator<Order> iterator = stopOrders.iterator();
            while (iterator.hasNext()) {
                Order stopOrder = iterator.next();
                boolean triggered = (stopOrder.getSide() == Side.SELL && marketPrice <= stopOrder.getStopPrice())
                        || (stopOrder.getSide() == Side.BUY && marketPrice >= stopOrder.getStopPrice());
                if (triggered) {
                    iterator.remove();
                    toTrigger.add(stopOrder);
                }
            }
        }
        for (Order stopOrder : toTrigger) {
            Order marketOrder = new Order(
                    stopOrder.getSymbol(),
                    stopOrder.getSide(),
                    OrderType.MARKET,
                    stopOrder.getStopPrice(),
                    stopOrder.getQuantity(),
                    stopOrder.getTraderName());
            marketOrder.markStopTriggered();
            triggeredTrades.addAll(submitOrder(marketOrder, referencePrice, nowMillis));
        }
        return triggeredTrades;
    }

    /**
     * 多股票版止损触发：每个标的按自己的市价/参考价判断。
     * 价格表中缺失的标的（如熔断暂停的股票）本期不触发。
     */
    public List<Trade> triggerStopOrders(Map<String, Double> marketPrices, Map<String, Double> referencePrices,
                                         long nowMillis) {
        List<Trade> triggeredTrades = new ArrayList<>();
        List<Order> toTrigger = new ArrayList<>();
        synchronized (bookLock) {
            Iterator<Order> iterator = stopOrders.iterator();
            while (iterator.hasNext()) {
                Order stopOrder = iterator.next();
                Double marketPrice = marketPrices.get(stopOrder.getSymbol());
                if (marketPrice == null) {
                    continue; // 该标的暂停交易，本期不检查
                }
                boolean triggered = (stopOrder.getSide() == Side.SELL && marketPrice <= stopOrder.getStopPrice())
                        || (stopOrder.getSide() == Side.BUY && marketPrice >= stopOrder.getStopPrice());
                if (triggered) {
                    iterator.remove();
                    toTrigger.add(stopOrder);
                }
            }
        }
        for (Order stopOrder : toTrigger) {
            Order marketOrder = new Order(
                    stopOrder.getSymbol(),
                    stopOrder.getSide(),
                    OrderType.MARKET,
                    stopOrder.getStopPrice(),
                    stopOrder.getQuantity(),
                    stopOrder.getTraderName());
            marketOrder.markStopTriggered();
            double reference = referencePrices.getOrDefault(stopOrder.getSymbol(), -1.0);
            triggeredTrades.addAll(submitOrder(marketOrder, reference, nowMillis));
        }
        return triggeredTrades;
    }

    /** 兼容旧签名（无风控上下文） */
    public List<Trade> triggerStopOrders(double marketPrice) {
        return triggerStopOrders(marketPrice, -1, System.currentTimeMillis());
    }

    /** 撤单（支持挂单与待触发止损单） */
    public boolean cancelOrder(Order order) {
        if (order == null) {
            return false;
        }
        synchronized (bookLock) {
            if (order.getType() == OrderType.STOP) {
                return stopOrders.remove(order);
            }
            OrderBook orderBook = books.get(order.getSymbol());
            return orderBook != null && orderBook.removeOrder(order);
        }
    }

    /** 主标的的订单簿（兼容旧单标的 API；从未交易时为默认标的的空簿） */
    public OrderBook getOrderBook() {
        synchronized (bookLock) {
            if (primarySymbol == null) {
                primarySymbol = books.isEmpty() ? DEFAULT_SYMBOL : books.keySet().iterator().next();
            }
            return bookFor(primarySymbol);
        }
    }

    /** 指定标的的订单簿（不存在时返回空簿） */
    public OrderBook getOrderBook(String symbol) {
        synchronized (bookLock) {
            return bookFor(symbol);
        }
    }

    /** 某一交易员当前的全部挂单（跨全部标的；AI 托管自动撤单用） */
    public List<Order> openOrdersOf(String traderName) {
        synchronized (bookLock) {
            List<Order> result = new ArrayList<>();
            for (OrderBook orderBook : books.values()) {
                result.addAll(orderBook.ordersOf(traderName));
            }
            return result;
        }
    }
}
