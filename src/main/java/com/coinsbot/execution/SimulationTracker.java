package com.coinsbot.execution;

import com.coinsbot.strategy.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * In-memory paper-trading engine for forward-testing strategies without
 * risking real funds.
 *
 * <h3>What it tracks</h3>
 * <ul>
 *   <li><b>Total trades</b> — approaches the 200–1 000 sample benchmark
 *       recommended for statistical significance.</li>
 *   <li><b>Maximum Drawdown (%)</b> — most critical risk metric; measures the
 *       largest peak-to-trough decline in simulated portfolio value.</li>
 *   <li><b>Win / Loss Ratio</b> — fraction of closed trades that ended
 *       profitably after fees.</li>
 *   <li><b>Realised P&L</b> — cumulative PHP profit or loss across all
 *       completed round-trip trades.</li>
 * </ul>
 *
 * <h3>Execution friction</h3>
 * <p>Every simulated fill applies a configurable <em>taker fee</em> on both
 * the buy and the sell leg. The default of {@value #DEFAULT_TAKER_FEE_PCT}%
 * matches the standard Coins.ph Pro taker rate, ensuring the ±2 % SMA
 * signal band is assessed against realistic after-fee returns.
 *
 * <h3>Position model</h3>
 * <p>The tracker models a simple single-position account: one open trade at a
 * time. A BUY signal opens the position; a SELL signal closes it and books
 * the P&L. Duplicate BUY signals while already in a position (and vice versa)
 * are logged and skipped.
 *
 * <h3>Report milestones</h3>
 * <p>A full metrics report is printed automatically at every
 * {@value #REPORT_EVERY_N_TRADES} trades and whenever a SELL closes a position,
 * guiding forward-test sessions toward the 200–1 000 trade significance range.
 */
public class SimulationTracker {

    private static final Logger log = LoggerFactory.getLogger(SimulationTracker.class);

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    // ── Configurable parameters ───────────────────────────────────────────────

    /**
     * Standard Coins.ph Pro maker fee (0.05 %).
     * Applied on BOTH the buy leg and the sell leg of each round trip.
     * LIMIT_MAKER orders guarantee maker-only execution, qualifying
     * for the cheaper maker rate instead of the 0.10 % taker rate.
     * Override via {@link SimulationTracker#SimulationTracker(double, double)}.
     */
    public static final double DEFAULT_MAKER_FEE_PCT = 0.05;

    /** Print a full metrics report every N closed trades. */
    private static final int REPORT_EVERY_N_TRADES = 10;

    // ── Portfolio state ───────────────────────────────────────────────────────

    private double capital;           // current simulated portfolio value (PHP)
    private double peakCapital;       // all-time high capital (for drawdown calc)
    private double maxDrawdownPct;    // worst peak-to-trough decline seen so far

    // ── Position state ────────────────────────────────────────────────────────

    private boolean inPosition;       // true if we are holding a base-asset position
    private double entryPrice;        // effective buy price after fee
    private double positionQty;       // base-asset units held

    // ── Trade statistics ──────────────────────────────────────────────────────

    private int totalTrades;          // closed round-trip trades
    private int wins;                 // trades that returned a positive P&L after fees
    private int losses;               // trades that returned a zero or negative P&L
    private double realisedPnl;       // cumulative PHP P&L across all closed trades

    // ── Config ────────────────────────────────────────────────────────────────

    private final double makerFeePct; // fee fraction (e.g. 0.0005 for 0.05 %)
    private final double startingCapital;

    // ── Constructors ─────────────────────────────────────────────────────────

    /**
     * Creates a SimulationTracker with the default 0.05 % maker fee.
     *
     * @param startingCapital initial simulated portfolio value in PHP.
     */
    public SimulationTracker(double startingCapital) {
        this(startingCapital, DEFAULT_MAKER_FEE_PCT);
    }

    /**
     * Creates a SimulationTracker with a custom maker fee.
     *
     * @param startingCapital initial simulated portfolio value in PHP.
     * @param makerFeePct     fee percentage per fill, e.g. {@code 0.05} for 0.05 %.
     */
    public SimulationTracker(double startingCapital, double makerFeePct) {
        this.startingCapital = startingCapital;
        this.capital         = startingCapital;
        this.peakCapital     = startingCapital;
        this.makerFeePct     = makerFeePct / 100.0; // convert to fraction
        this.inPosition      = false;

        log.info("SimulationTracker ready | capital={} PHP makerFee={}%",
                startingCapital, makerFeePct);
    }

    /**
     * Routes a trading signal to the appropriate simulation action.
     * This is the main entry point called by {@link com.coinsbot.Main} when
     * {@code DRY_RUN=true}.
     *
     * @param signal   the strategy signal ({@code BUY}, {@code SELL}, or {@code HOLD}).
     * @param symbol   the trading pair symbol for logging purposes.
     * @param quantity the base-asset quantity string (e.g. {@code "0.01"}).
     * @param price    the current market price (used as the simulated fill price).
     */
    public void simulate(Signal signal, String symbol, String quantity, double price) {
        switch (signal) {
            case BUY:
                simulateBuy(symbol, quantity, price);
                break;
            case SELL:
                simulateSell(symbol, quantity, price);
                break;
            case HOLD:
            default:
                log.debug("[SIM] HOLD at price={}", price);
                break;
        }
    }

    /**
     * Evaluates simulated safety exits (Stop Loss / Take Profit) on the current price tick.
     * If triggered, closes the open position.
     *
     * @return {@code true} if a safety exit was triggered and executed.
     */
    public boolean checkSafetyExits(double price, String symbol, String quantity, double stopLossPct, double takeProfitPct) {
        if (!inPosition) return false;

        if (stopLossPct > 0.0 && price <= entryPrice * (1.0 - stopLossPct / 100.0)) {
            log.warn("[SIM SAFETY] STOP LOSS TRIGGERED | Entry: {} | Price: {} | Loss: -{}%", 
                    fmt(entryPrice), fmt(price), stopLossPct);
            simulateSell(symbol, quantity, price);
            return true;
        }

        if (takeProfitPct > 0.0 && price >= entryPrice * (1.0 + takeProfitPct / 100.0)) {
            log.info("[SIM SAFETY] TAKE PROFIT TRIGGERED | Entry: {} | Price: {} | Profit: +{}%", 
                    fmt(entryPrice), fmt(price), takeProfitPct);
            simulateSell(symbol, quantity, price);
            return true;
        }

        return false;
    }

    // ── Private fill methods ──────────────────────────────────────────────────

    private void simulateBuy(String symbol, String quantity, double price) {
        if (inPosition) {
            log.warn("[SIM] BUY skipped — already in position (entry={} qty={})",
                    entryPrice, positionQty);
            return;
        }

        double qty = parseQty(quantity);

        // Apply maker fee: we pay slightly more per unit on entry
        double effectiveBuyPrice = price * (1.0 + makerFeePct);
        double cost              = effectiveBuyPrice * qty;

        if (cost > capital) {
            log.warn("[SIM] BUY skipped — insufficient capital ({} PHP needed, {} PHP available)",
                    String.format("%.2f", cost), String.format("%.2f", capital));
            return;
        }

        capital      -= cost;
        entryPrice    = effectiveBuyPrice;
        positionQty   = qty;
        inPosition    = true;

        log.info("[SIM] \u2714 BUY  | {} qty={} fillPrice={} effectivePrice={} cost={} remainingCash={}",
                symbol, qty,
                fmt(price), fmt(effectiveBuyPrice),
                fmt(cost), fmt(capital));
    }

    private void simulateSell(String symbol, String quantity, double price) {
        if (!inPosition) {
            log.warn("[SIM] SELL skipped — no open position to close.");
            return;
        }

        double qty = positionQty; // always close full position

        // Apply maker fee: we receive slightly less per unit on exit
        double effectiveSellPrice = price * (1.0 - makerFeePct);
        double proceeds           = effectiveSellPrice * qty;
        double entryCost          = entryPrice * qty;
        double tradePnl           = proceeds - entryCost;

        capital      += proceeds;
        realisedPnl  += tradePnl;
        totalTrades  ++;

        if (tradePnl > 0) wins++;
        else              losses++;

        // Update max drawdown
        if (capital > peakCapital) {
            peakCapital = capital;
        }
        double drawdownPct = (peakCapital - capital) / peakCapital * 100.0;
        if (drawdownPct > maxDrawdownPct) {
            maxDrawdownPct = drawdownPct;
        }

        inPosition  = false;
        entryPrice  = 0;
        positionQty = 0;

        String outcome = tradePnl > 0 ? "WIN \u25b2" : "LOSS \u25bc";
        log.info("[SIM] \u2714 SELL | {} qty={} fillPrice={} effectivePrice={} P&L={} [{}]",
                symbol, qty,
                fmt(price), fmt(effectiveSellPrice),
                fmt(tradePnl), outcome);

        log.info("[SIM] Portfolio: {} PHP | Realised P&L: {} PHP | Drawdown: {}%",
                fmt(capital), fmt(realisedPnl), String.format("%.2f", drawdownPct));

        // Periodic full report
        if (totalTrades % REPORT_EVERY_N_TRADES == 0) {
            printReport();
        }
    }

    // ── Metrics accessors ─────────────────────────────────────────────────────

    /** @return maximum peak-to-trough portfolio decline seen so far, in percent. */
    public double getMaxDrawdownPct() { return maxDrawdownPct; }

    /**
     * @return win-to-loss ratio; {@code Double.NaN} if no losing trades yet
     *         (avoids division by zero).
     */
    public double getWinLossRatio() {
        return losses == 0 ? Double.NaN : (double) wins / losses;
    }

    /** @return total number of closed round-trip trades. */
    public int getTotalTrades() { return totalTrades; }

    /** @return cumulative PHP profit or loss across all completed trades. */
    public double getRealisedPnl() { return realisedPnl; }

    /** @return current simulated portfolio value in PHP. */
    public double getCapital() { return capital; }

    // ── Report ────────────────────────────────────────────────────────────────

    /**
     * Prints a full performance report to the log.
     * Called automatically every {@value #REPORT_EVERY_N_TRADES} trades
     * and should be called explicitly at session end.
     */
    public void printReport() {
        double returnPct = (capital - startingCapital) / startingCapital * 100.0;
        double winRate   = totalTrades == 0 ? 0.0 : (double) wins / totalTrades * 100.0;

        log.info("┌─────────────────────────────────────────────────┐");
        log.info("│         SIMULATION PERFORMANCE REPORT            │");
        log.info("├─────────────────────────────────────────────────┤");
        log.info("│  Timestamp    : {}  │", FMT.format(Instant.now()));
        log.info("│  Total Trades : {:>6}  (target: 200–1000)       │",
                String.format("%6d", totalTrades));
        log.info("│  Wins / Losses: {} / {}                              │",
                String.format("%4d", wins), String.format("%-4d", losses));
        log.info("│  Win Rate     : {}%                              │",
                String.format("%6.2f", winRate));
        log.info("│  W/L Ratio    : {}                               │",
                losses == 0 ? "  N/A " : String.format("%6.2f", getWinLossRatio()));
        log.info("│  Realised P&L : {} PHP                          │",
                String.format("%+10.2f", realisedPnl));
        log.info("│  Portfolio    : {} PHP                          │",
                String.format("%10.2f", capital));
        log.info("│  Total Return : {}%                             │",
                String.format("%+7.2f", returnPct));
        log.info("│  Max Drawdown : {}%                             │",
                String.format("%7.2f", maxDrawdownPct));
        log.info("│  Maker Fee    : {}%  (applied per leg)          │",
                String.format("%.2f", makerFeePct * 100.0));
        log.info("└─────────────────────────────────────────────────┘");
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private static double parseQty(String quantity) {
        try {
            double v = Double.parseDouble(quantity.trim());
            if (v <= 0) throw new NumberFormatException();
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid simulation quantity: '" + quantity + "'", e);
        }
    }

    private static String fmt(double v) {
        return String.format("%.4f", v);
    }
}
