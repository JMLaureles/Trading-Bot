package com.coinsbot.strategy;

/**
 * Represents the trading action signal produced by a {@link TradingStrategy}.
 *
 * <ul>
 *   <li>{@link #BUY}  – Open or add to a long position.</li>
 *   <li>{@link #SELL} – Close or reduce the current position.</li>
 *   <li>{@link #HOLD} – No action; maintain the current state.</li>
 * </ul>
 */
public enum Signal {

    /** Open or increase a long position. */
    BUY,

    /** Close or reduce the current position. */
    SELL,

    /** No action required; wait for a clearer signal. */
    HOLD
}
