package com.coinsbot.strategy;

/**
 * Contract for all trading strategy implementations.
 *
 * <p>A strategy receives the latest market price on each evaluation cycle and
 * returns a {@link Signal} indicating whether the bot should BUY, SELL, or
 * HOLD. Strategies may maintain internal state across calls (e.g. rolling price
 * windows, last-buy timestamps) to produce contextual decisions.
 *
 * <h3>Thread safety</h3>
 * Strategy instances are owned by a single thread (the main polling loop) and
 * are not required to be thread-safe.
 */
public interface TradingStrategy {

    /**
     * Evaluates current market conditions and returns a trading signal.
     *
     * <p>Implementations may update internal state (e.g. price history buffers)
     * on each call before producing the signal.
     *
     * @param currentPrice the latest traded price for the configured symbol,
     *                     as returned by {@link com.coinsbot.network.MarketDataService}.
     * @return {@link Signal#BUY}, {@link Signal#SELL}, or {@link Signal#HOLD}.
     */
    Signal evaluate(double currentPrice);

    /**
     * Returns a human-readable name for this strategy, used in log output.
     *
     * @return strategy display name.
     */
    String getName();
}
