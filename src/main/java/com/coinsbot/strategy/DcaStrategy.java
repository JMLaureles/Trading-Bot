package com.coinsbot.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;

/**
 * Dollar-Cost Averaging (DCA) strategy.
 *
 * <h3>Algorithm</h3>
 * <p>DCA is a time-driven, price-agnostic strategy. The bot purchases a fixed
 * quantity of the base asset at regular intervals, regardless of the current
 * market price. Over many cycles this averages the cost basis and removes the
 * need to "time the market".
 *
 * <h3>Signal logic</h3>
 * <ul>
 *   <li>{@link Signal#BUY}  – returned when the elapsed time since the last
 *       executed purchase is greater than or equal to {@code buyIntervalMs}.</li>
 *   <li>{@link Signal#HOLD} – returned in all other cases (interval not yet
 *       reached, or the strategy has never bought and the first interval is
 *       still pending).</li>
 *   <li>{@link Signal#SELL} – never returned by this strategy.</li>
 * </ul>
 *
 * <h3>Configuration</h3>
 * <p>The default interval is 24 hours, but it can be overridden via the
 * constructor for testing or via the {@code DCA_INTERVAL_HOURS} environment
 * variable (read at construction time).
 */
public class DcaStrategy implements TradingStrategy {

    private static final Logger log = LoggerFactory.getLogger(DcaStrategy.class);

    /** Default DCA interval: 24 hours in milliseconds. */
    private static final long DEFAULT_INTERVAL_MS = Duration.ofHours(24).toMillis();

    /** Strategy display name. */
    private static final String NAME = "DCA (Dollar-Cost Averaging)";

    // ── State ────────────────────────────────────────────────────────────────

    /** Milliseconds between automatic buy executions. */
    private final long buyIntervalMs;

    /**
     * Timestamp of the last successful BUY signal emission, or {@code null}
     * if no buy has been issued yet in this session.
     *
     * <p>Initialised to {@code null} so the first evaluation always triggers a BUY
     * when the strategy starts (i.e., bot immediately begins investing on launch).
     */
    private Instant lastBuyTime;

    // ── Constructors ─────────────────────────────────────────────────────────

    /**
     * Creates a DCA strategy using the interval from the {@code DCA_INTERVAL_HOURS}
     * environment variable, or 24 hours if the variable is not set / invalid.
     */
    public DcaStrategy() {
        this(readIntervalFromEnv());
    }

    /**
     * Creates a DCA strategy with an explicit buy interval (for testing).
     *
     * @param buyIntervalMs milliseconds between each automatic buy.
     */
    public DcaStrategy(long buyIntervalMs) {
        if (buyIntervalMs <= 0) {
            throw new IllegalArgumentException("buyIntervalMs must be positive, got: " + buyIntervalMs);
        }
        this.buyIntervalMs = buyIntervalMs;
        this.lastBuyTime   = null; // null = no buy yet; first tick triggers immediately
        log.info("DCA strategy initialised | interval={} ms ({} h)",
                buyIntervalMs, Duration.ofMillis(buyIntervalMs).toHours());
    }

    // ── TradingStrategy implementation ───────────────────────────────────────

    /**
     * Returns {@link Signal#BUY} if the configured interval has elapsed since the
     * last buy, or if this is the first evaluation (cold start). Otherwise returns
     * {@link Signal#HOLD}.
     *
     * <p>The {@code currentPrice} parameter is accepted for interface compliance
     * but is intentionally not used — DCA is price-agnostic by design.
     *
     * @param currentPrice latest market price (unused by DCA).
     * @return {@link Signal#BUY} or {@link Signal#HOLD}.
     */
    @Override
    public Signal evaluate(double currentPrice) {
        Instant now = Instant.now();

        // First run — buy immediately to start the DCA series
        if (lastBuyTime == null) {
            log.info("DCA cold start — issuing initial BUY signal.");
            lastBuyTime = now;
            return Signal.BUY;
        }

        long elapsedMs = Duration.between(lastBuyTime, now).toMillis();
        log.debug("DCA check | elapsed={} ms / interval={} ms", elapsedMs, buyIntervalMs);

        if (elapsedMs >= buyIntervalMs) {
            log.info("DCA interval elapsed ({} ms) — issuing BUY signal.", elapsedMs);
            lastBuyTime = now;
            return Signal.BUY;
        }

        long remainingMs = buyIntervalMs - elapsedMs;
        log.debug("DCA HOLD | next buy in ~{} ms (~{} min)",
                remainingMs, Duration.ofMillis(remainingMs).toMinutes());
        return Signal.HOLD;
    }

    @Override
    public String getName() {
        return NAME;
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    /**
     * Reads the {@code DCA_INTERVAL_HOURS} environment variable and converts
     * it to milliseconds. Falls back to {@link #DEFAULT_INTERVAL_MS} on
     * absence or parse failure.
     */
    private static long readIntervalFromEnv() {
        String raw = System.getenv("DCA_INTERVAL_HOURS");
        if (raw == null || raw.isBlank()) return DEFAULT_INTERVAL_MS;
        try {
            long hours = Long.parseLong(raw.trim());
            if (hours <= 0) throw new NumberFormatException("non-positive");
            return Duration.ofHours(hours).toMillis();
        } catch (NumberFormatException e) {
            LoggerFactory.getLogger(DcaStrategy.class)
                .warn("Invalid DCA_INTERVAL_HOURS='{}'. Using default 24 h.", raw);
            return DEFAULT_INTERVAL_MS;
        }
    }
}
