package com.coinsbot;

import com.coins.api.model.NewOrderResponse;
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
        String livePositionQty = null; // actual held qty (adjusted on partial fills)

        // Flag: if crash recovery detects a surviving position, this is set
        // to true so the first tick of the live loop can anchor the entry
        // price to the current midPrice (since the historical entry price
        // is lost on crash).
        boolean needsEntryPriceFromFirstTick = false;

        // ══════════════════════════════════════════════════════════════════
        // STARTUP RECONCILIATION (LIVE mode only)
        // Queries the exchange API to rebuild position state from the
        // actual ledger, making the bot resilient against blackouts,
        // server crashes, and manual restarts.
        // ══════════════════════════════════════════════════════════════════
        if (!config.isDryRun()) {
            log.info("╔══════════════════════════════════════╗");
            log.info("║   LIVE MODE — Starting Reconciliation ║");
            log.info("╚══════════════════════════════════════╝");

            // Step 1: Cancel ALL orphaned open orders from any previous
            //         session. These could fill at stale prices if left
            //         unmanaged on the exchange order book.
            try {
                int cancelled = executor.cancelAllOpenOrders(symbol);
                if (cancelled > 0) {
                    log.warn("[RECONCILE] Cleared {} orphaned orders — "
                            + "order book is now clean.", cancelled);
                }
            } catch (Exception e) {
                log.error("[RECONCILE] Failed to clear orphaned orders: {}",
                        e.getMessage());
            }

            // Step 2: Query the exchange for the base asset balance.
            //         Extract the crypto ticker from the trading pair
            //         (e.g. "BCH" from "BCHPHP", "BTC" from "BTCPHP").
            String cryptoAsset = symbol.replace("PHP", "")
                    .replace("USDT", "").replace("BUSD", "");
            double dustThreshold = parseDouble("DUST_THRESHOLD", 0.0001);

            try {
                double fetchedBalance = executor.getAssetBalance(cryptoAsset);

                if (fetchedBalance > dustThreshold) {
                    // CRASH RECOVERY: The bot has detected a surviving
                    // position from a previous session. Reconstruct
                    // local state from the exchange's actual ledger.
                    liveInPosition = true;
                    livePositionQty = String.format(
                            java.util.Locale.US, "%.4f", fetchedBalance);
                    needsEntryPriceFromFirstTick = true;

                    log.warn("╔══════════════════════════════════════════════╗");
                    log.warn("║       CRASH RECOVERY DETECTED                ║");
                    log.warn("╚══════════════════════════════════════════════╝");
                    log.warn("[RECONCILE] Reconstructed position size: "
                            + "{} {}.", livePositionQty, cryptoAsset);
                    log.warn("[RECONCILE] Re-attaching safety exits using "
                            + "current market price as fallback baseline.");
                    log.warn("[RECONCILE] Entry price will be set to the "
                            + "first tick's midPrice on loop start.");
                } else {
                    // Bot crashed while flat — no position to recover.
                    liveInPosition = false;
                    liveEntryPrice = 0.0;
                    livePositionQty = null;
                    log.info("[RECONCILE] {} balance={} (below dust "
                            + "threshold {}). Bot was flat — starting "
                            + "clean.", cryptoAsset, fetchedBalance,
                            dustThreshold);
                }
            } catch (Exception e) {
                log.error("[RECONCILE] Failed to query {} balance: {}. "
                        + "Assuming flat position.", cryptoAsset,
                        e.getMessage());
                liveInPosition = false;
                liveEntryPrice = 0.0;
                livePositionQty = null;
            }

            log.info("[RECONCILE] Startup reconciliation complete. "
                    + "inPosition={} qty={} entryPrice={}",
                    liveInPosition, livePositionQty, liveEntryPrice);
        }

        // ── Order Book consumed-volume tracking for Fix 3 ─────────────────
        // Tracks previous best bid/ask resting depth to compute consumed
        // liquidity delta (proxy for actual trade execution volume).
        double prevBestBidQty = Double.NaN;
        double prevBestAskQty = Double.NaN;

        // ── Cached best bid/ask prices for LIMIT_MAKER order placement ────
        double lastBestBid = Double.NaN;
        double lastBestAsk = Double.NaN;

        // ── Active LIMIT_MAKER Order Tracking ─────────────────────────────
        // Tracks the currently open limit order so we can cancel it if the
        // market moves away and the order fails to fill within the timeout.
        Long   openOrderId              = null;
        long   orderPlacedTimestampMs   = 0L;
        String pendingOrderSide         = null;   // "BUY" or "SELL"
        String pendingOrderQty          = null;   // quantity string for the pending order

        long orderTimeoutMs = parseLong("ORDER_TIMEOUT_MS", 15_000L);
        log.info("LIMIT_MAKER order timeout: {} ms", orderTimeoutMs);

        // ══════════════════════════════════════════════════════════════════
        // MAIN POLLING LOOP
        // ══════════════════════════════════════════════════════════════════

        while (!Thread.currentThread().isInterrupted()) {
            try {
                // ── 0. Active Order Timeout / Cancel-and-Chase Check ─────────
                // Before doing anything else, check if we have a pending
                // LIMIT_MAKER order that has exceeded its fill timeout.
                // If so, cancel it to release locked capital and allow the
                // bot to re-evaluate the market on this tick.
                if (openOrderId != null) {
                    long elapsed = System.currentTimeMillis()
                            - orderPlacedTimestampMs;
                    if (elapsed >= orderTimeoutMs) {
                        log.warn("[TIMEOUT] orderId={} side={} aged {} ms "
                                        + "(threshold={} ms) — cancelling.",
                                openOrderId, pendingOrderSide, elapsed,
                                orderTimeoutMs);

                        com.coins.api.model.CancelOrderResponse cancelResp =
                                executor.cancelOrder(openOrderId);

                        if (cancelResp != null) {
                            // Cancel confirmed — check for partial fills
                            java.math.BigDecimal executedQty =
                                    cancelResp.getExecutedQty();
                            boolean partialFill = executedQty != null
                                    && executedQty.compareTo(
                                            java.math.BigDecimal.ZERO) > 0;

                            if (partialFill) {
                                double filledQty = executedQty.doubleValue();
                                log.warn("[TIMEOUT] Partial fill: {} of {} "
                                        + "filled before cancel.",
                                        filledQty, pendingOrderQty);

                                if ("BUY".equals(pendingOrderSide)) {
                                    // Partial BUY: we now hold the filled
                                    // fraction. Keep position open with
                                    // the partial quantity.
                                    liveInPosition = true;
                                    // liveEntryPrice was set at placement
                                    livePositionQty = String.format(
                                            java.util.Locale.US, "%.4f",
                                            filledQty);
                                    log.info("[TIMEOUT] Partial BUY fill — "
                                            + "holding {} units at entry={}",
                                            livePositionQty, liveEntryPrice);
                                } else if ("SELL".equals(pendingOrderSide)) {
                                    // Partial SELL: we sold some but still
                                    // hold the remainder.
                                    double origQty = Double.parseDouble(
                                            pendingOrderQty);
                                    double remainingQty =
                                            origQty - filledQty;
                                    if (remainingQty > 0.0001) {
                                        liveInPosition = true;
                                        livePositionQty = String.format(
                                                java.util.Locale.US,
                                                "%.4f", remainingQty);
                                        log.info("[TIMEOUT] Partial SELL "
                                                + "fill — still holding {} "
                                                + "units.",
                                                livePositionQty);
                                    } else {
                                        liveInPosition = false;
                                        liveEntryPrice = 0.0;
                                        livePositionQty = null;
                                        log.info("[TIMEOUT] Partial SELL "
                                                + "effectively closed "
                                                + "position.");
                                    }
                                }
                            } else {
                                // No fill at all — clean revert
                                log.info("[TIMEOUT] orderId={} cancelled. "
                                        + "No fill — capital released.",
                                        openOrderId);

                                if ("BUY".equals(pendingOrderSide)
                                        && liveInPosition) {
                                    liveInPosition = false;
                                    liveEntryPrice = 0.0;
                                    livePositionQty = null;
                                    log.info("[TIMEOUT] Reverted BUY "
                                            + "position flag.");
                                }
                                if ("SELL".equals(pendingOrderSide)
                                        && !liveInPosition) {
                                    liveInPosition = true;
                                    // liveEntryPrice and livePositionQty
                                    // stay at their previous values
                                    log.info("[TIMEOUT] Reverted SELL "
                                            + "position flag — still "
                                            + "holding.");
                                }
                            }
                        } else {
                            // Cancel failed — order may have filled in the
                            // meantime. Keep position state as-is.
                            log.info("[TIMEOUT] Cancel failed for orderId={}"
                                    + " — order may have filled. Keeping "
                                    + "position state as-is.", openOrderId);
                        }

                        // Clear tracking regardless
                        openOrderId            = null;
                        orderPlacedTimestampMs  = 0L;
                        pendingOrderSide       = null;
                        pendingOrderQty        = null;

                    } else {
                        // Order is still within the timeout window — skip
                        // strategy evaluation to avoid stacking orders.
                        log.debug("[PENDING] orderId={} side={} waiting "
                                        + "({}/{} ms elapsed)",
                                openOrderId, pendingOrderSide, elapsed,
                                orderTimeoutMs);
                        Thread.sleep(pollIntervalMs);
                        continue;
                    }
                }

                // ── 1a. Fetch current price (1 API call) ────────────────────
                double price = marketData.getCurrentPrice(symbol);
                log.info("[ {} ] Current price: {}", symbol, price);

                // ── 1a½. Fallback entry price anchor (crash recovery) ────
                // If startup reconciliation detected a surviving position,
                // we don't know the historical entry price. Use the first
                // live market price as the SL/TP anchor point.
                if (needsEntryPriceFromFirstTick && liveInPosition) {
                    liveEntryPrice = price;
                    needsEntryPriceFromFirstTick = false;
                    log.warn("[RECONCILE] Anchored fallback entry price to "
                            + "current market price: {}. SL/TP safety "
                            + "exits are now active.", liveEntryPrice);
                }

                // ── 1b. Feed order book snapshot to OFI analyzer (1 API call)
                //        Also cache best bid/ask for LIMIT_MAKER placement
                //        and compute consumed-liquidity tickVolume proxy.
                if (marketContext != null) {
                    MarketDataService.OrderBookSnapshot obs =
                            marketData.getOrderBookArrays(symbol, ofiDepthLimit);
                    if (obs != null
                            && obs.bidPrices.length > 0
                            && obs.askPrices.length > 0
                            && obs.bidQtys.length > 0
                            && obs.askQtys.length > 0) {
                        // Cache best bid/ask prices for LIMIT_MAKER orders
                        lastBestBid = obs.bidPrices[0];
                        lastBestAsk = obs.askPrices[0];

                        // Compute tickVolume as consumed liquidity delta:
                        // The decrease in resting depth at the best bid/ask
                        // between successive snapshots proxies actual trade
                        // execution volume eating into the order book.
                        double currentBestBidQty = obs.bidQtys[0];
                        double currentBestAskQty = obs.askQtys[0];

                        double tickVolume = 0.0;
                        if (!Double.isNaN(prevBestBidQty)
                                && !Double.isNaN(prevBestAskQty)) {
                            double bidConsumed = Math.max(0.0,
                                    prevBestBidQty - currentBestBidQty);
                            double askConsumed = Math.max(0.0,
                                    prevBestAskQty - currentBestAskQty);
                            tickVolume = bidConsumed + askConsumed;
                        }

                        prevBestBidQty = currentBestBidQty;
                        prevBestAskQty = currentBestAskQty;

                        marketContext.onOrderBookSnapshot(
                                obs.bidPrices, obs.bidQtys,
                                obs.askPrices, obs.askQtys,
                                tickVolume);
                    } else if (obs != null) {
                        log.warn("Order book empty on one side — skipping "
                                + "OFI. bids={} asks={}",
                                obs.bidPrices.length, obs.askPrices.length);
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
                            baseCapital = simulator.getCapital();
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
                        // CRITICAL: Use MARKET order for stop loss to
                        // guarantee instant execution. Accepting taker
                        // fees + slippage is strictly preferable to the
                        // catastrophic risk of chasing a crash with
                        // unfilled LIMIT_MAKER orders.
                        String slQty = (livePositionQty != null)
                                ? livePositionQty : resolvedQtyStr;
                        executor.placeMarketSell(symbol, slQty);
                        // MARKET fills instantly — no order tracking needed
                        liveInPosition = false;
                        liveEntryPrice = 0.0;
                        livePositionQty = null;
                        Thread.sleep(pollIntervalMs);
                        continue;
                    }
                    if (takeProfitPct > 0.0
                            && price >= liveEntryPrice * (1.0 + takeProfitPct / 100.0)) {
                        log.info("[SAFETY] TAKE PROFIT | Entry={} Price={} Profit=+{}%",
                                liveEntryPrice, price, takeProfitPct);
                        // Take Profit uses LIMIT_MAKER to capture maker
                        // fee benefits — no urgency, can wait for fill.
                        double sellPrice = !Double.isNaN(lastBestAsk)
                                ? lastBestAsk : price;
                        String tpQty = (livePositionQty != null)
                                ? livePositionQty : resolvedQtyStr;
                        NewOrderResponse tpResp =
                                executor.placeLimitMakerSell(symbol,
                                        tpQty, sellPrice);
                        openOrderId           = tpResp.getOrderId();
                        orderPlacedTimestampMs = System.currentTimeMillis();
                        pendingOrderSide      = "SELL";
                        pendingOrderQty       = tpQty;
                        liveInPosition = false;
                        liveEntryPrice = 0.0;
                        livePositionQty = null;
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
                                    double buyLimitPrice =
                                            !Double.isNaN(lastBestBid)
                                                    ? lastBestBid : fillPrice;
                                    NewOrderResponse buyResp =
                                            executor.placeLimitMakerBuy(
                                                    symbol, resolvedQtyStr,
                                                    buyLimitPrice);
                                    openOrderId           = buyResp.getOrderId();
                                    orderPlacedTimestampMs = System.currentTimeMillis();
                                    pendingOrderSide      = "BUY";
                                    pendingOrderQty       = resolvedQtyStr;
                                    liveInPosition = true;
                                    liveEntryPrice = buyLimitPrice;
                                    livePositionQty = resolvedQtyStr;
                                }
                                break;
                            case SELL:
                                if (!liveInPosition) {
                                    log.debug("SELL ignored — no position to close.");
                                } else {
                                    double sellLimitPrice =
                                            !Double.isNaN(lastBestAsk)
                                                    ? lastBestAsk : fillPrice;
                                    String sellQty = (livePositionQty != null)
                                            ? livePositionQty : resolvedQtyStr;
                                    NewOrderResponse sellResp =
                                            executor.placeLimitMakerSell(
                                                    symbol, sellQty,
                                                    sellLimitPrice);
                                    openOrderId           = sellResp.getOrderId();
                                    orderPlacedTimestampMs = System.currentTimeMillis();
                                    pendingOrderSide      = "SELL";
                                    pendingOrderQty       = sellQty;
                                    liveInPosition = false;
                                    liveEntryPrice = 0.0;
                                    livePositionQty = null;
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
