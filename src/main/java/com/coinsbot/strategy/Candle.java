package com.coinsbot.strategy;

/**
 * Immutable representation of a single OHLCV candlestick.
 *
 * <p>Used by {@link MarketStateContext} for macro structural analysis.
 * Each candle captures a fixed time interval's open, high, low, close prices
 * and the base-asset volume traded during that interval.
 */
public final class Candle {

    private final long   timestampMs;
    private final double open;
    private final double high;
    private final double low;
    private final double close;
    private final double volume;

    public Candle(long timestampMs, double open, double high, double low,
                  double close, double volume) {
        this.timestampMs = timestampMs;
        this.open        = open;
        this.high        = high;
        this.low         = low;
        this.close       = close;
        this.volume      = volume;
    }

    public long   getTimestampMs() { return timestampMs; }
    public double getOpen()        { return open;        }
    public double getHigh()        { return high;        }
    public double getLow()         { return low;         }
    public double getClose()       { return close;       }
    public double getVolume()      { return volume;      }

    @Override
    public String toString() {
        return String.format("Candle[ts=%d O=%.4f H=%.4f L=%.4f C=%.4f V=%.4f]",
                timestampMs, open, high, low, close, volume);
    }
}
