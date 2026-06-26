package com.coinsbot;

import com.coinsbot.config.BotConfig;
import com.coinsbot.execution.SimulationTracker;
import com.coinsbot.execution.TradeExecutor;
import com.coinsbot.network.MarketDataService;
import com.coinsbot.strategy.Candle;
import com.coinsbot.strategy.DayTradingStrategy;
import com.coinsbot.strategy.DcaStrategy;
import com.coinsbot.strategy.MarketStateContext;
import com.coinsbot.strategy.Signal;
import com.coinsbot.strategy.TradingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main entry point for the CoinsPH Trading Bot.
 *
 * <h3>Bootstrap sequence</h3>
 * <ol>
 * <li>Load {@link BotConfig} — reads API credentials and flags from env vars.</li>
 * <li>Construct {@link MarketDataService} and {@link TradeExecutor} via DI.</li>
 * <li>If {@code DRY_RUN=true}, create a {@link SimulationTracker} for paper trading.</li>
 * <li>Select the active {@link TradingStrategy} via the {@code STRATEGY} env var.</li>
 * <li>Bootstrap historical candles into the strategy's {@link MarketStateContext}.</li>
 * <li>Enter the polling loop: orderbook → candle check → evaluate → act → sleep.</li>
 * </ol>
 */
public class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private static final String DEFAULT_STRATEGY = "DAY_TRADING";
    private static final long DEFAULT_POLL_INTERVAL = 60_000L;
    private static final String DEFAULT_ORDER_QUANTITY = "0.01";

    public static void main(String[] args) {
        log.info("╔══════════════════════════════════════╗");
        log.info("║   CoinsPH Trading Bot — Starting Up  ║");
        log.info("╚══════════════════════════════════════╝");

        // ── 1. Load configuration ──────────────────────────────────────────
        BotConfig config = BotConfig.getInstance();

        // ── 2. Wire services ───────────────────────────────────────────────
        MarketDataService marketData = new MarketDataService(config.getApiClient());
        TradeExecutor executor = new TradeExecutor(config.getApiClient());

        // ── 3. Paper-trading tracker (only used when DRY_RUN=true) ─────────
        SimulationTracker simulator = config.isDryRun()
                ? new SimulationTracker(config.getStartingCapital())
                : null;

        // ── 4. Select strategy ─────────────────────────────────────────────
        String strategyName = System.getenv().getOrDefault("STRATEGY", DEFAULT_STRATEGY);
        TradingStrategy strategy = resolveStrategy(strategyName);

        // ── 5. Resolve loop parameters ─────────────────────────────────────
        long pollIntervalMs = parseLong("POLL_INTERVAL_MS", DEFAULT_POLL_INTERVAL);
        String orderQuantity = System.getenv().getOrDefault("ORDER_QUANTITY", DEFAULT_ORDER_QUANTITY);

        // ── 6. Resolve Risk parameters (Stop Loss & Take Profit) ───────────
        double stopLossPct = parseDouble("STOP_LOSS_PCT", 0.0);
        double takeProfitPct = parseDouble("TAKE_PROFIT_PCT", 0.0);

        log.info("Strategy         : {}", strategy.getName());
        log.info("Trading pair     : {}", config.getTradingPair());
        log.info("Mode             : {}", config.isDryRun() ? "PAPER (DRY RUN)" : "LIVE");
        log.info("Poll interval    : {} ms", pollIntervalMs);
        log.info("Order quantity   : {}", orderQuantity);
        if (stopLossPct > 0.0)
            log.info("Stop Loss       : {}%", stopLossPct);
        if (takeProfitPct > 0.0)
            log.info("Take Profit     : {}%", takeProfitPct);
        log.info("Bot is running. Press Ctrl+C to stop.");

        // ── 7. Register shutdown hook for final simulation report ──────────
        if (simulator != null) {
            final SimulationTracker finalSim = simulator;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                log.info("Shutdown detected — printing final simulation report...");
                finalSim.printReport();
            }, "sim-shutdown-hook"));
        }

        // ── 8. Main polling loop ───────────────────────────────────────────
        runLoop(config, strategy, marketData, executor, simulator, orderQuantity,
                pollIntervalMs, stopLossPct, takeProfitPct);
    }

    // ── Strategy resolution ───────────────────────────────────────────────────

    private static TradingStrategy resolveStrategy(String name) {
        switch (name.toUpperCase()) {
            case "DAY_TRADING":
                return new DayTradingStrategy();
            case "DCA":
            default:
                return new DcaStrategy();
        }
    }

    // ── Main loop ─────────────────────────────────────────────────────────────

    private static void runLoop(BotConfig config,
            TradingStrategy strategy,
            MarketDataService marketData,
            TradeExecutor executor,
            SimulationTracker simulator,
            String orderQuantity,
            long pollIntervalMs,
            double stopLossPct,
            double takeProfitPct) {

        String symbol = config.getTradingPair();

        // ── Resolve the MarketStateContext if using DayTradingStrategy ─────
        MarketStateContext marketContext = null;
        if (strategy instanceof DayTradingStrategy) {
            marketContext = ((DayTradingStrategy) strategy).getMarketContext();
        }

        // ── Kline interval for candle tracking ────────────────────────────
        String candleInterval = System.getenv().getOrDefault("CANDLE_INTERVAL", "5m");
        int ofiDepthLimit = parseInt("OFI_DEPTH_LIMIT", 20);

        // ── 0. Bootstrap: seed MarketStateContext with historical candles ──
        if (marketContext != null) {
            try {
                int historyLimit = parseInt("CANDLE_HISTORY_LIMIT", 200);
                log.info("Bootstrapping MarketStateContext with {} historical {} candles...",
                        historyLimit, candleInterval);

                java.util.List<Candle> historicalCandles =
                        marketData.getHistoricalCandles(symbol, candleInterval, historyLimit);

                int seeded = 0;
                for (Candle c : historicalCandles) {
                    marketContext.onCandleClose(c);
                    // Also feed close prices into strategy.evaluate() for any internal warm-up
                    strategy.evaluate(c.getClose());
                    seeded++;
                }
                log.info("Bootstrap complete: seeded {} candles. "
                                + "Demand zones: {} | Supply zones: {} | Trend bias: {}",
                        seeded,
                        marketContext.getDemandZones().size(),
                        marketContext.getSupplyZones().size(),
                        marketContext.getMacroTrendBias());
            } catch (Exception e) {
                log.warn("Historical candle bootstrapping failed: {}", e.getMessage());
            }
        } else {
            // Legacy bootstrap for non-AMT strategies (DCA, etc.)
            boolean bootstrap = "true".equalsIgnoreCase(
                    System.getenv().getOrDefault("BOOTSTRAP_HISTORICAL", "true"));
            if (bootstrap) {
                try {
                    String interval = "1m";
                    if (pollIntervalMs >= 300_000L) interval = "5m";
                    if (pollIntervalMs >= 900_000L) interval = "15m";
                    if (pollIntervalMs >= 3_600_000L) interval = "1h";

                    java.util.List<Double> closes =
                            marketData.getHistoricalClosePrices(symbol, interval, 200);
                    for (double p : closes) {
                        strategy.evaluate(p);
                    }
                    log.info("Legacy bootstrap complete: seeded {} prices.", closes.size());
                } catch (Exception e) {
                    log.warn("Legacy bootstrapping failed: {}", e.getMessage());
                }
            }
        }

        // ── Convert CANDLE_INTERVAL string to milliseconds for clock gating ──
        long candleIntervalMs = parseCandleIntervalMs(candleInterval);
        long nextCandleFetchTime = System.currentTimeMillis() + candleIntervalMs;
        log.info("Candle update gated to every {} ms (interval={})", candleIntervalMs, candleInterval);

        // ── Stateful Position Tracking for LIVE mode ──────────────────────
        boolean liveInPosition = false;
        double liveEntryPrice = 0.0;

        // ══════════════════════════════════════════════════════════════════
        // MAIN POLLING LOOP
        // ══════════════════════════════════════════════════════════════════

        while (!Thread.currentThread().isInterrupted()) {
            try {
                // ── 1a. Fetch current price (1 API call) ────────────────────
                double price = marketData.getCurrentPrice(symbol);
                log.info("[ {} ] Current price: {}", symbol, price);

                // ── 1b. Feed order book snapshot to OFI analyzer (1 API call)
                if (marketContext != null) {
                    MarketDataService.OrderBookSnapshot obs =
                            marketData.getOrderBookArrays(symbol, ofiDepthLimit);
                    if (obs != null) {
                        double tickVolume = 0.0;
                        if (obs.bidQtys.length > 0) tickVolume += obs.bidQtys[0];
                        if (obs.askQtys.length > 0) tickVolume += obs.askQtys[0];

                        marketContext.onOrderBookSnapshot(
                                obs.bidPrices, obs.bidQtys,
                                obs.askPrices, obs.askQtys,
                                tickVolume);
                    }
                }

                // ── 1c. Clock-gated candle update (1 API call, only when
                //        the local clock crosses the candle interval boundary)
                if (marketContext != null) {
                    long now = System.currentTimeMillis();
                    if (now >= nextCandleFetchTime) {
                        try {
                            java.util.List<Candle> recent =
                                    marketData.getHistoricalCandles(symbol, candleInterval, 2);
                            if (recent != null && !recent.isEmpty()) {
                                Candle completedCandle = recent.get(0);
                                marketContext.onCandleClose(completedCandle);
                                log.info("[ {} ] New candle ingested | C={} | "
                                                + "DemandZones={} SupplyZones={} Trend={}",
                                        symbol, completedCandle.getClose(),
                                        marketContext.getDemandZones().size(),
                                        marketContext.getSupplyZones().size(),
                                        marketContext.getMacroTrendBias());
                            }
                        } catch (Exception e) {
                            log.warn("Clock-gated candle fetch failed: {}", e.getMessage());
                        }
                        // Advance the gate to the next interval boundary
                        nextCandleFetchTime = now + candleIntervalMs;
                    }
                }

                // ── 2. Resolve dynamic order quantity ──────────────────────
                String resolvedQtyStr = orderQuantity;
                if (orderQuantity.endsWith("%")) {
                    try {
                        double pct = Double.parseDouble(
                                orderQuantity.replace("%", "").trim());

                        double baseCapital;
                        if (config.isDryRun()) {
                            baseCapital = config.getStartingCapital();
                        } else {
                            baseCapital = executor.getAvailableBalance("PHP");
                            if (baseCapital <= 0.0) {
                                log.warn("Live PHP balance is 0 — falling back to starting capital.");
                                baseCapital = config.getStartingCapital();
                            }
                        }

                        double valInPhp = baseCapital * (pct / 100.0);
                        double calculatedQty = valInPhp / price;
                        resolvedQtyStr = String.format(
                                java.util.Locale.US, "%.4f", calculatedQty);
                    } catch (Exception e) {
                        log.error("Failed to parse ORDER_QUANTITY '{}': {}",
                                orderQuantity, e.getMessage());
                        resolvedQtyStr = "0.01";
                    }
                }

                // ── 3. Check position safety exit triggers (SL/TP) ─────────
                if (config.isDryRun()) {
                    boolean exited = simulator.checkSafetyExits(
                            price, symbol, resolvedQtyStr, stopLossPct, takeProfitPct);
                    if (exited) {
                        Thread.sleep(pollIntervalMs);
                        continue;
                    }
                } else if (liveInPosition) {
                    if (stopLossPct > 0.0
                            && price <= liveEntryPrice * (1.0 - stopLossPct / 100.0)) {
                        log.warn("[SAFETY] STOP LOSS | Entry={} Price={} Loss=-{}%",
                                liveEntryPrice, price, stopLossPct);
                        executor.placeMarketSell(symbol, resolvedQtyStr);
                        liveInPosition = false;
                        liveEntryPrice = 0.0;
                        Thread.sleep(pollIntervalMs);
                        continue;
                    }
                    if (takeProfitPct > 0.0
                            && price >= liveEntryPrice * (1.0 + takeProfitPct / 100.0)) {
                        log.info("[SAFETY] TAKE PROFIT | Entry={} Price={} Profit=+{}%",
                                liveEntryPrice, price, takeProfitPct);
                        executor.placeMarketSell(symbol, resolvedQtyStr);
                        liveInPosition = false;
                        liveEntryPrice = 0.0;
                        Thread.sleep(pollIntervalMs);
                        continue;
                    }
                }

                // ── 4. Evaluate active strategy ────────────────────────────
                Signal signal = strategy.evaluate(price);
                log.info("[ {} ] Signal: \u001B[32m{}\u001B[0m | Strategy: {}",
                        symbol, signal, strategy.getName());

                // ── 5. Execute trades (with orderbook liquidity check) ─────
                if (signal != Signal.HOLD) {
                    double requestedQtyVal = Double.parseDouble(resolvedQtyStr);
                    double maxSlippagePct = parseDouble("MAX_SLIPPAGE_PCT", 1.0);

                    log.info("[ {} ] Checking orderbook for {} {} units (max slip {}%)...",
                            symbol, signal, resolvedQtyStr, maxSlippagePct);

                    double fillPrice = marketData.checkOrderbookLiquidity(
                            symbol, signal.name(), requestedQtyVal, maxSlippagePct);

                    if (fillPrice < 0) {
                        log.warn("[ {} ] {} aborted — slippage/liquidity check failed.",
                                symbol, signal);
                    } else if (config.isDryRun()) {
                        simulator.simulate(signal, symbol, resolvedQtyStr, fillPrice);
                    } else {
                        switch (signal) {
                            case BUY:
                                if (liveInPosition) {
                                    log.debug("BUY ignored — already in position.");
                                } else {
                                    executor.placeMarketBuy(symbol, resolvedQtyStr);
                                    liveInPosition = true;
                                    liveEntryPrice = fillPrice;
                                }
                                break;
                            case SELL:
                                if (!liveInPosition) {
                                    log.debug("SELL ignored — no position to close.");
                                } else {
                                    executor.placeMarketSell(symbol, resolvedQtyStr);
                                    liveInPosition = false;
                                    liveEntryPrice = 0.0;
                                }
                                break;
                            default:
                                break;
                        }
                    }
                }

                Thread.sleep(pollIntervalMs);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.info("Bot interrupted — exiting loop.");
            } catch (Exception e) {
                log.error("Error in trading loop: {}", e.getMessage(), e);
                try {
                    Thread.sleep(Math.min(pollIntervalMs, 5_000L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        log.info("Bot stopped.");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static long parseLong(String envVar, long defaultValue) {
        String raw = System.getenv(envVar);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid {}: '{}'. Default: {}", envVar, raw, defaultValue);
            return defaultValue;
        }
    }

    private static int parseInt(String envVar, int defaultValue) {
        String raw = System.getenv(envVar);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid {}: '{}'. Default: {}", envVar, raw, defaultValue);
            return defaultValue;
        }
    }

    private static double parseDouble(String envVar, double defaultValue) {
        String raw = System.getenv(envVar);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid {}: '{}'. Default: {}", envVar, raw, defaultValue);
            return defaultValue;
        }
    }

    /**
     * Converts a kline interval string (e.g. "1m", "5m", "15m", "1h", "1d")
     * to its equivalent duration in milliseconds.
     */
    private static long parseCandleIntervalMs(String interval) {
        if (interval == null || interval.isBlank()) return 300_000L; // default 5m
        String trimmed = interval.trim().toLowerCase();
        try {
            if (trimmed.endsWith("m")) {
                int minutes = Integer.parseInt(trimmed.replace("m", ""));
                return minutes * 60_000L;
            } else if (trimmed.endsWith("h")) {
                int hours = Integer.parseInt(trimmed.replace("h", ""));
                return hours * 3_600_000L;
            } else if (trimmed.endsWith("d")) {
                int days = Integer.parseInt(trimmed.replace("d", ""));
                return days * 86_400_000L;
            }
        } catch (NumberFormatException e) {
            log.warn("Invalid CANDLE_INTERVAL '{}'. Defaulting to 5m.", interval);
        }
        return 300_000L;
    }
}
