package com.coinsbot.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Institutional-grade Day Trading strategy driven entirely by
 * {@link MarketStateContext} pre-calculated metrics.
 *
 * <h3>Signal Logic (Order Flow + Auction Market Theory)</h3>
 * <ul>
 *   <li><b>BUY</b> — Price is inside an active Macro Demand Zone, AND the macro
 *       trend bias is stable/bullish (≥ 0), AND the rolling OFI average exceeds
 *       a positive threshold (1.5× OFI σ), AND passive absorption confirms sell
 *       pressure exhaustion.</li>
 *   <li><b>SELL</b> — Price is inside an active Macro Supply Zone, AND the rolling
 *       OFI average is below a negative threshold (-1.5× OFI σ), confirming
 *       buy momentum has been absorbed by institutional selling.</li>
 *   <li><b>HOLD</b> — Default. No confluence = no signal.</li>
 * </ul>
 *
 * <p>This class is stateless with respect to market data. All analytical state
 * lives inside the {@link MarketStateContext} instance, which must be updated
 * externally by the main loop before each {@code evaluate()} call.
 */
public class DayTradingStrategy implements TradingStrategy {

    private static final Logger log = LoggerFactory.getLogger(DayTradingStrategy.class);

    private static final String NAME =
            "Day Trading (Order Flow + Auction Market Theory)";

    // ── Configurable thresholds (via env vars) ──────────────────────────────

    /**
     * Multiplier applied to the OFI rolling standard deviation to derive
     * the directional conviction threshold. A value of 1.5 means the net
     * OFI must exceed 1.5σ above (BUY) or below (SELL) the rolling mean.
     */
    private final double ofiSigmaMultiplier;

    /**
     * Minimum number of OFI ticks and candle history entries required
     * before the engine is considered "warmed up" and may emit signals.
     */
    private final int minWarmupTicks;
    private final int minCandleHistory;

    // ── External analytical engine ──────────────────────────────────────────

    private final MarketStateContext marketContext;

    // ── Internal sample counter for warm-up ─────────────────────────────────

    private int samplesProcessed = 0;

    // ═══════════════════════════════════════════════════════════════════════════
    // CONSTRUCTORS
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Creates the strategy with a pre-built {@link MarketStateContext}.
     *
     * @param marketContext the shared analytical engine (must not be null).
     */
    public DayTradingStrategy(MarketStateContext marketContext) {
        if (marketContext == null) {
            throw new IllegalArgumentException("MarketStateContext must not be null.");
        }
        this.marketContext      = marketContext;
        this.ofiSigmaMultiplier = parseDouble("OFI_SIGMA_MULTIPLIER", 1.5);
        this.minWarmupTicks     = parseInt("OFI_MIN_WARMUP_TICKS", 20);
        this.minCandleHistory   = parseInt("MIN_CANDLE_HISTORY", 30);

        log.info("DayTradingStrategy initialised | ofiSigma={} warmupTicks={} minCandles={}",
                ofiSigmaMultiplier, minWarmupTicks, minCandleHistory);
    }

    /** No-arg constructor that creates its own default MarketStateContext. */
    public DayTradingStrategy() {
        this(new MarketStateContext());
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // TradingStrategy INTERFACE
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Evaluates current market conditions using the pre-calculated metrics
     * inside the {@link MarketStateContext}.
     *
     * <p>The main loop is responsible for calling
     * {@link MarketStateContext#onCandleClose(Candle)} and
     * {@link MarketStateContext#onOrderBookSnapshot} before invoking this method.
     *
     * @param currentPrice the latest traded price for the configured symbol.
     * @return {@link Signal#BUY}, {@link Signal#SELL}, or {@link Signal#HOLD}.
     */
    @Override
    public Signal evaluate(double currentPrice) {
        samplesProcessed++;

        // ── 1. Warm-up gate ─────────────────────────────────────────────
        if (marketContext.getOfiTickCount() < minWarmupTicks
                || marketContext.getCandleHistorySize() < minCandleHistory) {
            log.debug("DayTrading warm-up | ofiTicks={}/{} candles={}/{}",
                    marketContext.getOfiTickCount(), minWarmupTicks,
                    marketContext.getCandleHistorySize(), minCandleHistory);
            return Signal.HOLD;
        }

        // ── 2. Read pre-calculated metrics ──────────────────────────────
        double rollingOfi = marketContext.getRollingOfiAverage();
        double ofiStdDev  = marketContext.getOfiStdDev();
        int    trendBias  = marketContext.getMacroTrendBias();

        boolean inDemandZone = marketContext.isInsideDemandZone(currentPrice);
        boolean inSupplyZone = marketContext.isInsideSupplyZone(currentPrice);
        boolean absorbed     = marketContext.isPassiveAbsorptionDetected();

        // ── 3. Compute directional OFI thresholds ───────────────────────
        // Threshold = ofiSigmaMultiplier × σ(OFI)
        // If σ is near zero (dead market), use a small absolute fallback
        double ofiThreshold = ofiStdDev > 1e-9
                ? ofiSigmaMultiplier * ofiStdDev
                : 0.01;

        boolean ofiBullish = rollingOfi > ofiThreshold;
        boolean ofiBearish = rollingOfi < -ofiThreshold;

        log.debug("DayTrading eval | price={} trend={} inDZ={} inSZ={} "
                        + "OFI={:.4f} σ={:.4f} thresh={:.4f} absorbed={} "
                        + "ofiBull={} ofiBear={}",
                currentPrice, trendBias, inDemandZone, inSupplyZone,
                rollingOfi, ofiStdDev, ofiThreshold, absorbed,
                ofiBullish, ofiBearish);

        // ── 4. BUY signal ───────────────────────────────────────────────
        // ALL of the following must be true:
        //   a) Price is inside an active Demand Zone
        //   b) Macro trend bias is bullish or neutral (≥ 0)
        //   c) Net OFI is heavily positive (above +threshold)
        //   d) Passive absorption confirms sell pressure exhaustion
        if (inDemandZone && trendBias >= 0 && ofiBullish && absorbed) {
            log.info("▲ BUY SIGNAL | price={} DemandZone=YES trend={} "
                            + "OFI={:.4f} > thresh={:.4f} absorption={}ticks",
                    currentPrice, trendBias, rollingOfi, ofiThreshold,
                    marketContext.getConsecutiveAbsorptionTicks());
            return Signal.BUY;
        }

        // ── 5. SELL signal ──────────────────────────────────────────────
        // ALL of the following must be true:
        //   a) Price is inside an active Supply Zone
        //   b) Net OFI is heavily negative (below -threshold)
        //      confirming buy momentum has hit an institutional wall
        if (inSupplyZone && ofiBearish) {
            log.info("▼ SELL SIGNAL | price={} SupplyZone=YES "
                            + "OFI={:.4f} < thresh={:.4f}",
                    currentPrice, rollingOfi, -ofiThreshold);
            return Signal.SELL;
        }

        // ── 6. Default: no confluence ───────────────────────────────────
        return Signal.HOLD;
    }

    @Override
    public String getName() {
        return NAME;
    }

    /** Provides external access to the analytical engine. */
    public MarketStateContext getMarketContext() {
        return marketContext;
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // ENV VAR HELPERS
    // ═══════════════════════════════════════════════════════════════════════════

    private static int parseInt(String envVar, int defaultValue) {
        String raw = System.getenv(envVar);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static double parseDouble(String envVar, double defaultValue) {
        String raw = System.getenv(envVar);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
