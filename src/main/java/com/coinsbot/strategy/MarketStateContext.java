package com.coinsbot.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stateful analytical engine that tracks macro market structure zones and
 * real-time order flow imbalance independently of any strategy.
 *
 * <h3>Subsystems</h3>
 * <ol>
 *   <li><b>Macro Zone Tracker</b> — maintains a sliding window of candle history,
 *       identifies structural swing highs/lows, detects Market Structure Shifts (MSS),
 *       and maps Supply/Demand zones with automatic mitigation.</li>
 *   <li><b>Order Flow Imbalance (OFI) Analyzer</b> — compares successive order book
 *       snapshots tick-by-tick to compute net order flow delta, passive absorption
 *       detection, and a 20-period volume SMA for fakeout filtering.</li>
 * </ol>
 *
 * <p>All public query methods are thread-safe. Mutation methods should be called
 * from the main polling thread.
 */
public class MarketStateContext {

    private static final Logger log = LoggerFactory.getLogger(MarketStateContext.class);

    // ═══════════════════════════════════════════════════════════════════════════
    // §1  MACRO ZONE TRACKER
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Immutable record of a price zone derived from the source candle of a
     * Market Structure Shift. A Supply zone caps price from above; a Demand
     * zone supports price from below.
     */
    public static final class PriceZone {
        public final double high;
        public final double low;
        public final long   sourceTimestampMs;

        public PriceZone(double high, double low, long sourceTimestampMs) {
            this.high = high;
            this.low  = low;
            this.sourceTimestampMs = sourceTimestampMs;
        }

        /** Returns true if {@code price} falls within [low, high] inclusive. */
        public boolean contains(double price) {
            return price >= low && price <= high;
        }

        @Override
        public String toString() {
            return String.format("Zone[%.4f – %.4f]", low, high);
        }
    }

    // ── Configuration ────────────────────────────────────────────────────────

    /** Maximum number of candles retained for structural analysis. */
    private final int maxCandleHistory;

    /**
     * Number of candles on each side of a pivot to confirm a swing high/low.
     * A swing high at index i requires that candle[i].high is strictly greater
     * than candle[j].high for all j in [i-swingLookback, i+swingLookback], j!=i.
     */
    private final int swingLookback;

    // ── State ────────────────────────────────────────────────────────────────

    /** Rolling candle history, oldest-first. */
    private final Deque<Candle> candleHistory;

    /** Confirmed swing high prices (most recent last). */
    private final Deque<Double> swingHighs = new ArrayDeque<>();

    /** Confirmed swing low prices (most recent last). */
    private final Deque<Double> swingLows = new ArrayDeque<>();

    /** Active macro supply zones (thread-safe for concurrent reads). */
    private final CopyOnWriteArrayList<PriceZone> supplyZones = new CopyOnWriteArrayList<>();

    /** Active macro demand zones (thread-safe for concurrent reads). */
    private final CopyOnWriteArrayList<PriceZone> demandZones = new CopyOnWriteArrayList<>();

    /**
     * Macro trend bias derived from swing structure.
     * +1 = bullish (higher highs / higher lows), -1 = bearish, 0 = neutral.
     */
    private volatile int macroTrendBias = 0;

    // ═══════════════════════════════════════════════════════════════════════════
    // §2  ORDER FLOW IMBALANCE (OFI) ANALYZER
    // ═══════════════════════════════════════════════════════════════════════════

    /** Number of order book tiers tracked on each side. */
    private final int ofiDepthTiers;

    // Previous tick's bid/ask arrays (price, qty interleaved per tier)
    private double[] prevBidPrices = null;
    private double[] prevBidQtys  = null;
    private double[] prevAskPrices = null;
    private double[] prevAskQtys  = null;

    /** Cumulative net OFI since last reset / startup. */
    private volatile double cumulativeOfi = 0.0;

    /** Rolling OFI window for short-term momentum reads (last 20 ticks). */
    private final Deque<Double> ofiWindow = new ArrayDeque<>();
    private static final int OFI_WINDOW_SIZE = 20;

    // ── Volume SMA ───────────────────────────────────────────────────────────

    /** Rolling trade volume window for 20-period SMA calculation. */
    private final Deque<Double> volumeWindow = new ArrayDeque<>();
    private static final int VOLUME_SMA_PERIOD = 20;
    private volatile double volumeSma = 0.0;

    // ── Absorption detection state ───────────────────────────────────────────

    /**
     * Number of consecutive ticks where aggressive sell volume exceeded
     * the absorption threshold while price barely moved downward.
     */
    private volatile int consecutiveAbsorptionTicks = 0;
    private static final int    ABSORPTION_TICK_THRESHOLD = 3;
    private static final double ABSORPTION_PRICE_MOVE_MAX_PCT = 0.05;
    private static final double ABSORPTION_VOLUME_MIN_MULTIPLE = 2.0;

    private double prevAbsorptionPrice = Double.NaN;

    // ═══════════════════════════════════════════════════════════════════════════
    // CONSTRUCTOR
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * @param maxCandleHistory maximum candles retained (e.g. 288 for 24h of 5m candles).
     * @param swingLookback    candles on each side of a pivot (e.g. 5).
     * @param ofiDepthTiers    order book depth tiers per side (e.g. 10 or 20).
     */
    public MarketStateContext(int maxCandleHistory, int swingLookback, int ofiDepthTiers) {
        this.maxCandleHistory = maxCandleHistory;
        this.swingLookback    = swingLookback;
        this.ofiDepthTiers    = ofiDepthTiers;
        this.candleHistory    = new ArrayDeque<>(maxCandleHistory + 1);

        log.info("MarketStateContext initialised | history={} swingLB={} ofiTiers={}",
                maxCandleHistory, swingLookback, ofiDepthTiers);
    }

    /** Convenience constructor with sensible defaults. */
    public MarketStateContext() {
        this(576, 5, 20);  // 48h of 5m candles, 5-bar pivots, 20-tier OFI
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // §1  MACRO ZONE TRACKER — MUTATION
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Ingests a new completed candle into the macro structure engine.
     * Call this once per candle close from the main loop.
     *
     * <p>Sequence: append → mitigate stale zones → detect new swing pivots →
     * detect MSS → create new zones → update trend bias.
     */
    public synchronized void onCandleClose(Candle candle) {
        if (candle == null) return;

        // ── 1. Append to history, evict oldest if over capacity ──────────
        candleHistory.addLast(candle);
        if (candleHistory.size() > maxCandleHistory) {
            candleHistory.pollFirst();
        }

        // ── 2. Mitigate (invalidate) zones breached by this candle ──────
        mitigateZones(candle);

        // ── 3. Detect new swing pivots at the confirmation point ─────────
        // The pivot candidate is at index (size - 1 - swingLookback) because
        // we need swingLookback candles AFTER the candidate to confirm it.
        int histSize = candleHistory.size();
        int candidateIdx = histSize - 1 - swingLookback;
        if (candidateIdx < swingLookback) {
            return; // not enough history on the left side
        }

        // Convert deque to array for indexed random access
        Candle[] arr = candleHistory.toArray(new Candle[0]);
        Candle candidate = arr[candidateIdx];

        boolean isSwingHigh = true;
        boolean isSwingLow  = true;

        for (int offset = 1; offset <= swingLookback; offset++) {
            Candle left  = arr[candidateIdx - offset];
            Candle right = arr[candidateIdx + offset];

            if (candidate.getHigh() <= left.getHigh() || candidate.getHigh() <= right.getHigh()) {
                isSwingHigh = false;
            }
            if (candidate.getLow() >= left.getLow() || candidate.getLow() >= right.getLow()) {
                isSwingLow = false;
            }
        }

        // ── 4. Detect Market Structure Shift (MSS) BEFORE pushing pivots ─
        //    Evaluate against the EXISTING swing points so the newly
        //    confirmed pivot does not self-compare against itself.
        // Bullish MSS: candle close breaches the most recent swing high
        // Bearish MSS: candle close breaches the most recent swing low
        if (!swingHighs.isEmpty() && candle.getClose() > swingHighs.peekLast()) {
            double brokenHigh = swingHighs.peekLast();
            log.info("MSS BULLISH | Close {} broke swing high {}", candle.getClose(), brokenHigh);

            // Create Demand Zone from the source candle of the bullish break
            // The source is the lowest candle in the swing that preceded the breakout
            Candle sourceCandle = findLowestCandleBefore(arr, candidateIdx);
            if (sourceCandle != null) {
                PriceZone dz = new PriceZone(sourceCandle.getHigh(), sourceCandle.getLow(),
                        sourceCandle.getTimestampMs());
                demandZones.add(dz);
                log.info("DEMAND ZONE created: {}", dz);
            }
        }

        if (!swingLows.isEmpty() && candle.getClose() < swingLows.peekLast()) {
            double brokenLow = swingLows.peekLast();
            log.info("MSS BEARISH | Close {} broke swing low {}", candle.getClose(), brokenLow);

            // Create Supply Zone from the source candle of the bearish break
            // The source is the highest candle in the swing that preceded the breakdown
            Candle sourceCandle = findHighestCandleBefore(arr, candidateIdx);
            if (sourceCandle != null) {
                PriceZone sz = new PriceZone(sourceCandle.getHigh(), sourceCandle.getLow(),
                        sourceCandle.getTimestampMs());
                supplyZones.add(sz);
                log.info("SUPPLY ZONE created: {}", sz);
            }
        }

        // ── 5. NOW push the confirmed swing points ───────────────────────
        if (isSwingHigh) {
            swingHighs.addLast(candidate.getHigh());
            if (swingHighs.size() > 50) swingHighs.pollFirst();
            log.debug("Swing HIGH confirmed at {}", candidate.getHigh());
        }
        if (isSwingLow) {
            swingLows.addLast(candidate.getLow());
            if (swingLows.size() > 50) swingLows.pollFirst();
            log.debug("Swing LOW confirmed at {}", candidate.getLow());
        }

        // ── 6. Update macro trend bias ──────────────────────────────────
        updateMacroTrendBias();
    }

    /**
     * Removes (mitigates) any zone whose boundary has been breached by
     * a candle close. A demand zone is mitigated if price closes below
     * its low; a supply zone is mitigated if price closes above its high.
     */
    private void mitigateZones(Candle candle) {
        double closePrice = candle.getClose();

        demandZones.removeIf(dz -> {
            if (closePrice < dz.low) {
                log.info("DEMAND ZONE MITIGATED (price {} < zone low {}) → {}", closePrice, dz.low, dz);
                return true;
            }
            return false;
        });

        supplyZones.removeIf(sz -> {
            if (closePrice > sz.high) {
                log.info("SUPPLY ZONE MITIGATED (price {} > zone high {}) → {}", closePrice, sz.high, sz);
                return true;
            }
            return false;
        });
    }

    /**
     * Scans backward from {@code endIdx} (exclusive) up to {@code swingLookback*2}
     * candles to find the candle with the lowest low. Used as the source candle
     * for a Demand Zone.
     */
    private Candle findLowestCandleBefore(Candle[] arr, int endIdx) {
        Candle lowest = null;
        int searchStart = Math.max(0, endIdx - swingLookback * 2);
        for (int i = searchStart; i < endIdx; i++) {
            if (lowest == null || arr[i].getLow() < lowest.getLow()) {
                lowest = arr[i];
            }
        }
        return lowest;
    }

    /**
     * Scans backward from {@code endIdx} (exclusive) up to {@code swingLookback*2}
     * candles to find the candle with the highest high. Used as the source candle
     * for a Supply Zone.
     */
    private Candle findHighestCandleBefore(Candle[] arr, int endIdx) {
        Candle highest = null;
        int searchStart = Math.max(0, endIdx - swingLookback * 2);
        for (int i = searchStart; i < endIdx; i++) {
            if (highest == null || arr[i].getHigh() > highest.getHigh()) {
                highest = arr[i];
            }
        }
        return highest;
    }

    /**
     * Derives macro trend bias from the two most recent swing highs and lows.
     * Higher-high + higher-low = bullish (+1).
     * Lower-high + lower-low = bearish (-1).
     * Otherwise neutral (0).
     */
    private void updateMacroTrendBias() {
        if (swingHighs.size() < 2 || swingLows.size() < 2) {
            macroTrendBias = 0;
            return;
        }

        // Extract last two swing highs
        Double[] shArr = swingHighs.toArray(new Double[0]);
        double prevSH = shArr[shArr.length - 2];
        double lastSH = shArr[shArr.length - 1];

        // Extract last two swing lows
        Double[] slArr = swingLows.toArray(new Double[0]);
        double prevSL = slArr[slArr.length - 2];
        double lastSL = slArr[slArr.length - 1];

        boolean higherHigh = lastSH > prevSH;
        boolean higherLow  = lastSL > prevSL;
        boolean lowerHigh  = lastSH < prevSH;
        boolean lowerLow   = lastSL < prevSL;

        if (higherHigh && higherLow) {
            macroTrendBias = 1;
        } else if (lowerHigh && lowerLow) {
            macroTrendBias = -1;
        } else {
            macroTrendBias = 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // §1  MACRO ZONE TRACKER — QUERIES (thread-safe)
    // ═══════════════════════════════════════════════════════════════════════════

    /** Returns true if {@code price} sits inside any active Demand Zone. */
    public boolean isInsideDemandZone(double price) {
        for (PriceZone dz : demandZones) {
            if (dz.contains(price)) return true;
        }
        return false;
    }

    /** Returns true if {@code price} sits inside any active Supply Zone. */
    public boolean isInsideSupplyZone(double price) {
        for (PriceZone sz : supplyZones) {
            if (sz.contains(price)) return true;
        }
        return false;
    }

    /**
     * @return +1 bullish, -1 bearish, 0 neutral based on swing structure.
     */
    public int getMacroTrendBias() {
        return macroTrendBias;
    }

    /** Returns a snapshot of currently active demand zones. */
    public List<PriceZone> getDemandZones() {
        return new ArrayList<>(demandZones);
    }

    /** Returns a snapshot of currently active supply zones. */
    public List<PriceZone> getSupplyZones() {
        return new ArrayList<>(supplyZones);
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // §2  ORDER FLOW IMBALANCE — MUTATION
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Processes a new order book snapshot and computes OFI delta.
     *
     * <p>Call this on every tick with the current top-N bid and ask levels.
     * Each array has length {@code ofiDepthTiers}. Prices and quantities are
     * passed as parallel arrays.
     *
     * @param bidPrices  current bid prices, index 0 = best bid (highest).
     * @param bidQtys   current bid quantities corresponding to bidPrices.
     * @param askPrices  current ask prices, index 0 = best ask (lowest).
     * @param askQtys   current ask quantities corresponding to askPrices.
     * @param tradeVolume the trade volume observed in this tick interval.
     */
    public synchronized void onOrderBookSnapshot(double[] bidPrices, double[] bidQtys,
                                                  double[] askPrices, double[] askQtys,
                                                  double tradeVolume) {
        // ── 0. Guard: skip entirely if either side of the book is empty ──
        //    On thin pairs like BCHPHP the exchange can return an empty
        //    bid or ask array during extreme illiquidity windows.
        if (bidPrices.length == 0 || askPrices.length == 0
                || bidQtys.length == 0 || askQtys.length == 0) {
            log.warn("Order book snapshot has empty side(s) — skipping OFI. "
                    + "bids={} asks={}", bidPrices.length, askPrices.length);
            return;
        }

        // ── 1. Update volume SMA ─────────────────────────────────────────
        updateVolumeSma(tradeVolume);

        // ── 2. Skip first tick (no previous data to compare against) ─────
        if (prevBidPrices == null) {
            prevBidPrices = bidPrices.clone();
            prevBidQtys   = bidQtys.clone();
            prevAskPrices = askPrices.clone();
            prevAskQtys   = askQtys.clone();
            prevAbsorptionPrice = (bidPrices[0] + askPrices[0]) / 2.0;
            return;
        }

        // ── 3. Compute OFI across all matched tiers ─────────────────────
        int tiers = Math.min(ofiDepthTiers,
                Math.min(bidPrices.length, Math.min(bidQtys.length,
                        Math.min(askPrices.length, Math.min(askQtys.length,
                                Math.min(prevBidPrices.length, Math.min(prevBidQtys.length,
                                        Math.min(prevAskPrices.length, prevAskQtys.length))))))));

        double totalBidDelta = 0.0;
        double totalAskDelta = 0.0;

        for (int i = 0; i < tiers; i++) {
            // ── Bid side delta ───────────────────────────────────────────
            double bidDelta;
            if (bidPrices[i] > prevBidPrices[i]) {
                // Price level shifted up → new liquidity appeared
                bidDelta = bidQtys[i];
            } else if (bidPrices[i] == prevBidPrices[i]) {
                // Same level → net change in resting quantity
                bidDelta = bidQtys[i] - prevBidQtys[i];
            } else {
                // Price level shifted down → old liquidity was consumed
                bidDelta = -prevBidQtys[i];
            }
            totalBidDelta += bidDelta;

            // ── Ask side delta ───────────────────────────────────────────
            double askDelta;
            if (askPrices[i] > prevAskPrices[i]) {
                // Price level shifted up → old ask liquidity was consumed
                askDelta = -prevAskQtys[i];
            } else if (askPrices[i] == prevAskPrices[i]) {
                // Same level → net change in resting quantity
                askDelta = askQtys[i] - prevAskQtys[i];
            } else {
                // Price level shifted down → new ask liquidity appeared
                askDelta = askQtys[i];
            }
            totalAskDelta += askDelta;
        }

        double netOfi = totalBidDelta - totalAskDelta;
        cumulativeOfi += netOfi;

        // ── 4. Update rolling OFI window ─────────────────────────────────
        ofiWindow.addLast(netOfi);
        if (ofiWindow.size() > OFI_WINDOW_SIZE) {
            ofiWindow.pollFirst();
        }

        // ── 5. Passive absorption detection ──────────────────────────────
        //    Pass totalBidDelta: aggressive market SELLING consumes bids
        //    (bidDelta < 0), so absorption = heavy bid consumption with
        //    stable price = structural floor absorbing sell pressure.
        double midPrice = (bidPrices[0] + askPrices[0]) / 2.0;
        updateAbsorptionState(midPrice, tradeVolume, totalBidDelta);

        // ── 6. Cache current snapshot as previous for next tick ──────────
        prevBidPrices = bidPrices.clone();
        prevBidQtys   = bidQtys.clone();
        prevAskPrices = askPrices.clone();
        prevAskQtys   = askQtys.clone();

        log.debug("OFI tick | net={:.4f} cumulative={:.4f} bidΔ={:.4f} askΔ={:.4f}",
                netOfi, cumulativeOfi, totalBidDelta, totalAskDelta);
    }

    /**
     * Updates the 20-period Simple Moving Average of trade volume.
     */
    private void updateVolumeSma(double tradeVolume) {
        volumeWindow.addLast(tradeVolume);
        if (volumeWindow.size() > VOLUME_SMA_PERIOD) {
            volumeWindow.pollFirst();
        }
        double sum = 0.0;
        for (double v : volumeWindow) {
            sum += v;
        }
        volumeSma = sum / volumeWindow.size();
    }

    /**
     * Detects passive absorption: heavy aggressive selling volume hitting a
     * price level with minimal downward price movement, signalling a
     * structural floor absorbing the sell pressure.
     *
     * <p>Mathematically:
     * <ul>
     *   <li>Price moved less than {@value ABSORPTION_PRICE_MOVE_MAX_PCT}% down.</li>
     *   <li>Trade volume exceeds {@value ABSORPTION_VOLUME_MIN_MULTIPLE}x the
     *       20-period volume SMA.</li>
     *   <li>Net bid delta is heavily negative (bids being consumed = aggressive
     *       market sellers hitting resting bids). This is the correct
     *       interpretation: when bidDelta &lt; 0, resting bid liquidity
     *       is being eaten by incoming market sell orders.</li>
     * </ul>
     */
    private void updateAbsorptionState(double currentMidPrice, double tradeVolume, double bidDelta) {
        if (Double.isNaN(prevAbsorptionPrice) || volumeSma <= 0.0) {
            prevAbsorptionPrice = currentMidPrice;
            return;
        }

        double priceMovePct = Math.abs(currentMidPrice - prevAbsorptionPrice)
                / prevAbsorptionPrice * 100.0;

        boolean priceStable     = priceMovePct < ABSORPTION_PRICE_MOVE_MAX_PCT;
        boolean highVolume      = tradeVolume > volumeSma * ABSORPTION_VOLUME_MIN_MULTIPLE;
        boolean aggressiveSells = bidDelta < 0; // bids being consumed = market sells

        if (priceStable && highVolume && aggressiveSells) {
            consecutiveAbsorptionTicks++;
            log.debug("Absorption detected tick #{} | priceMove={:.4f}% vol={:.2f} (SMA={:.2f})",
                    consecutiveAbsorptionTicks, priceMovePct, tradeVolume, volumeSma);
        } else {
            consecutiveAbsorptionTicks = 0;
        }

        prevAbsorptionPrice = currentMidPrice;
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // §2  ORDER FLOW IMBALANCE — QUERIES (thread-safe)
    // ═══════════════════════════════════════════════════════════════════════════

    /** Returns the cumulative net OFI since engine start. */
    public double getCumulativeOfi() {
        return cumulativeOfi;
    }

    /**
     * Returns the rolling 20-tick average of net OFI.
     * Positive = net buying pressure. Negative = net selling pressure.
     */
    public double getRollingOfiAverage() {
        if (ofiWindow.isEmpty()) return 0.0;
        double sum = 0.0;
        for (double v : ofiWindow) {
            sum += v;
        }
        return sum / ofiWindow.size();
    }

    /** Returns the standard deviation of the OFI window for threshold scaling. */
    public double getOfiStdDev() {
        if (ofiWindow.size() < 2) return 0.0;
        double mean = getRollingOfiAverage();
        double sumSqDiff = 0.0;
        for (double v : ofiWindow) {
            double diff = v - mean;
            sumSqDiff += diff * diff;
        }
        return Math.sqrt(sumSqDiff / ofiWindow.size());
    }

    /** Returns the 20-period volume SMA. */
    public double getVolumeSma() {
        return volumeSma;
    }

    /**
     * Returns true if the current volume SMA indicates sufficient market
     * activity to trust signals. A volume below 50% of the SMA is
     * considered a low-volume fakeout environment.
     */
    public boolean isVolumeAboveFilterThreshold(double currentVolume) {
        if (volumeSma <= 0.0) return false;
        return currentVolume >= volumeSma * 0.5;
    }

    /**
     * Returns true if passive absorption has been detected for at least
     * {@value ABSORPTION_TICK_THRESHOLD} consecutive ticks — indicating
     * that sell pressure is being structurally absorbed by resting bids.
     */
    public boolean isPassiveAbsorptionDetected() {
        return consecutiveAbsorptionTicks >= ABSORPTION_TICK_THRESHOLD;
    }

    /**
     * Returns the number of consecutive ticks where absorption conditions
     * have been met.
     */
    public int getConsecutiveAbsorptionTicks() {
        return consecutiveAbsorptionTicks;
    }

    /** Returns the number of candles currently held in the history buffer. */
    public int getCandleHistorySize() {
        return candleHistory.size();
    }

    /** Returns the number of OFI ticks processed so far. */
    public int getOfiTickCount() {
        return ofiWindow.size();
    }
}
