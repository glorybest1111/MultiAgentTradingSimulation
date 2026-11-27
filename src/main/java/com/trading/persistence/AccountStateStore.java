package com.trading.persistence;

import com.trading.account.Account;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 账户数据封存（v2.1 退出登录「保留数据」续玩）：
 * 把某登录用户的现金 / 持仓 / 盈亏统计落盘到 {@code data/user-states/<用户名>.txt}，
 * 下次登录同一账号时恢复，在之前数据的基础上继续交易。
 *
 * <p>文件为 UTF-8 明文 key=value 行（人可读、可手工核对）：
 * <pre>
 * savedAt=2026-11-12 00:31:26
 * cash=96446.67
 * realizedPnl=-649.19
 * totalFees=53.12
 * tradeCount=113
 * pos.600519=3,1440.87
 * pos.600000=20,10.22
 * </pre>
 * 未成交挂单不封存（订单簿随应用重启清空，与真实券商跨日撤单一致）。
 */
public class AccountStateStore {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path dir;

    public AccountStateStore() {
        this(Paths.get("data", "user-states"));
    }

    public AccountStateStore(Path dir) {
        this.dir = dir;
    }

    /** 存档内容（纯数据）；positions 值 = {数量, 持仓均价} */
    public record State(String username, String savedAt, double cash, double realizedPnl,
                        double totalFees, int tradeCount, Map<String, double[]> positions) {}

    /** 封存：把账户当前状态写入存档文件（覆盖旧档） */
    public synchronized void save(String username, Account account) {
        try {
            Files.createDirectories(dir);
            StringBuilder sb = new StringBuilder();
            sb.append("savedAt=").append(LocalDateTime.now().format(FMT)).append('\n');
            sb.append("cash=").append(account.getCash()).append('\n');
            sb.append("realizedPnl=").append(account.getRealizedPnl()).append('\n');
            sb.append("totalFees=").append(account.getTotalFees()).append('\n');
            sb.append("tradeCount=").append(account.getTradeCount()).append('\n');
            for (Map.Entry<String, Integer> entry : account.getPositions().entrySet()) {
                if (entry.getValue() == 0) {
                    continue;
                }
                double avgCost = account.getAvgCost(entry.getKey());
                sb.append("pos.").append(entry.getKey()).append('=')
                        .append(entry.getValue()).append(',').append(avgCost).append('\n');
            }
            Files.writeString(fileFor(username), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("封存账户数据失败: " + username, e);
        }
    }

    /** 读取存档；无存档返回 empty */
    public synchronized Optional<State> load(String username) {
        Path file = fileFor(username);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            double cash = 0, realizedPnl = 0, totalFees = 0;
            int tradeCount = 0;
            String savedAt = "";
            Map<String, double[]> positions = new LinkedHashMap<>();
            boolean sawCash = false;
            for (String line : lines) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                switch (key) {
                    case "savedAt" -> savedAt = value;
                    case "cash" -> {
                        cash = Double.parseDouble(value);
                        sawCash = true;
                    }
                    case "realizedPnl" -> realizedPnl = Double.parseDouble(value);
                    case "totalFees" -> totalFees = Double.parseDouble(value);
                    case "tradeCount" -> tradeCount = Integer.parseInt(value);
                    default -> {
                        if (key.startsWith("pos.")) {
                            String symbol = key.substring("pos.".length());
                            String[] parts = value.split(",");
                            int qty = (int) Double.parseDouble(parts[0].trim());
                            double cost = Double.parseDouble(parts[1].trim());
                            positions.put(symbol, new double[] { qty, cost });
                        }
                    }
                }
            }
            // 没有一条有效 cash 行的文件视为损坏：宁可当无存档，也不能把账户恢复成 0 现金
            if (!sawCash) {
                System.err.println("[封存] 存档缺少 cash 字段，视为损坏: " + file);
                return Optional.empty();
            }
            return Optional.of(new State(username, savedAt, cash, realizedPnl, totalFees,
                    tradeCount, positions));
        } catch (IOException | NumberFormatException e) {
            System.err.println("[封存] 存档损坏，忽略: " + file + " (" + e.getMessage() + ")");
            return Optional.empty();
        }
    }

    /** 删除存档（选择「不保留」时调用） */
    public synchronized void delete(String username) {
        try {
            Files.deleteIfExists(fileFor(username));
        } catch (IOException e) {
            throw new UncheckedIOException("删除存档失败: " + username, e);
        }
    }

    /** 存档是否存在 */
    public synchronized boolean hasSave(String username) {
        return Files.exists(fileFor(username));
    }

    private Path fileFor(String username) {
        String safe = username.replaceAll("[^A-Za-z0-9_-]", "_");
        return dir.resolve(safe + ".txt");
    }
}
