package com.coinsbot.network;

import com.coins.api.client.CoinsApiClient;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Retrieves market data from the Coins.ph exchange.
 *
 * <p>Real-time price fetching targets the <em>public</em> ticker REST endpoint
 * (no auth required). The JSON response is parsed with Google GSON.
 *
 * <p>Expected ticker response: {@code {"symbol":"BCHPHP","price":"12345.67"}}
 */
public class MarketDataService {

    private static final Logger log = LoggerFactory.getLogger(MarketDataService.class);

    private static final String TICKER_PRICE_URL =
            "https://api.pro.coins.ph/openapi/v1/ticker/price?symbol=%s";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    private final CoinsApiClient apiClient;
    private final Gson gson;
    private final HttpClient httpClient;

    /**
     * @param apiClient the shared authenticated {@link CoinsApiClient}.
     */
    public MarketDataService(CoinsApiClient apiClient) {
        this.apiClient  = apiClient;
        this.gson       = new Gson();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT)
                .build();
    }

    /**
     * Fetches the current last-traded price for {@code symbol}.
     * The HTTP response body is parsed with GSON; the {@code "price"} field
     * is returned as a {@code double} primitive.
     *
     * @param symbol trading pair, e.g. {@code "BCHPHP"}.
     * @return last-traded price.
     * @throws RuntimeException on network errors or unexpected response shapes.
     */
    public double getCurrentPrice(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("Symbol must not be null or blank.");
        }

        String url = String.format(TICKER_PRICE_URL, symbol.toUpperCase());
        log.debug("Fetching ticker price for {} → {}", symbol, url);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RuntimeException("Network error fetching price for " + symbol, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while fetching price for " + symbol, e);
        }

        if (response.statusCode() != 200) {
            throw new RuntimeException(
                    "Ticker API HTTP " + response.statusCode()
                    + " for '" + symbol + "'. Body: " + response.body());
        }

        return parsePrice(symbol, response.body());
    }

    private double parsePrice(String symbol, String jsonBody) {
        JsonObject json;
        try {
            json = gson.fromJson(jsonBody, JsonObject.class);
        } catch (Exception e) {
            throw new RuntimeException(
                    "Failed to parse ticker JSON for '" + symbol + "': " + jsonBody, e);
        }

        if (json == null || !json.has("price")) {
            throw new RuntimeException(
                    "Ticker response for '" + symbol + "' missing 'price' field. Body: " + jsonBody);
        }

        double price = json.get("price").getAsDouble();
        log.info("Current price | symbol={} price={}", symbol, price);
        return price;
    }

    /** Returns the shared {@link CoinsApiClient} for authenticated market calls. */
    public CoinsApiClient getApiClient() {
        return apiClient;
    }

    /**
     * Fetches historical close prices for a symbol from the public quote klines endpoint.
     *
     * @param symbol   the trading pair, e.g. "BTCPHP".
     * @param interval kline interval, e.g. "1m", "5m", "15m", "1d".
     * @param limit    number of historical candlesticks to fetch (max 1000).
     * @return a List of close prices in chronological order.
     */
    public java.util.List<Double> getHistoricalClosePrices(String symbol, String interval, int limit) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("Symbol must not be null or blank.");
        }
        if (interval == null || interval.isBlank()) {
            throw new IllegalArgumentException("Interval must not be null or blank.");
        }

        String url = String.format(
                "https://api.pro.coins.ph/openapi/quote/v1/klines?symbol=%s&interval=%s&limit=%d",
                symbol.toUpperCase(), interval, limit
        );
        log.info("Fetching historical candlestick data from: {}", url);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RuntimeException("Network error fetching klines for " + symbol, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while fetching klines for " + symbol, e);
        }

        if (response.statusCode() != 200) {
            throw new RuntimeException(
                    "Klines API HTTP " + response.statusCode()
                    + " for '" + symbol + "'. Body: " + response.body());
        }

        java.util.List<Double> closePrices = new java.util.ArrayList<>();
        try {
            com.google.gson.JsonArray mainArray = gson.fromJson(response.body(), com.google.gson.JsonArray.class);
            for (int i = 0; i < mainArray.size(); i++) {
                com.google.gson.JsonArray kline = mainArray.get(i).getAsJsonArray();
                // Close price is at index 4 of the kline array
                double closeVal = kline.get(4).getAsDouble();
                closePrices.add(closeVal);
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse klines JSON for '" + symbol + "': " + response.body(), e);
        }

        log.info("Successfully fetched {} historical close prices for {}", closePrices.size(), symbol);
        return closePrices;
    }

    /**
     * Retrieves the current orderbook depth, calculates the expected weighted average fill price 
     * for the requested quantity, and verifies if the resulting slippage is within bounds.
     *
     * @param symbol         trading pair symbol, e.g. "BTCPHP".
     * @param side           "BUY" or "SELL".
     * @param requestedQty   the amount of base asset to transact.
     * @param maxSlippagePct maximum acceptable slippage (e.g. 1.0 for 1%).
     * @return The weighted average fill price. Returns -1.0 if there is insufficient liquidity 
     *         in the top 20 levels or if the calculated slippage exceeds maxSlippagePct.
     */
    public double checkOrderbookLiquidity(String symbol, String side, double requestedQty, double maxSlippagePct) {
        String url = String.format("https://api.pro.coins.ph/openapi/quote/v1/depth?symbol=%s&limit=20", symbol.toUpperCase());
        
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            log.warn("Network error fetching orderbook for {}: {}", symbol, e.getMessage());
            return -1.0; // Fail-safe: don't trade if we can't check liquidity
        }

        if (response.statusCode() != 200) {
            log.warn("Orderbook API HTTP {} for {}", response.statusCode(), symbol);
            return -1.0;
        }

        try {
            JsonObject json = gson.fromJson(response.body(), JsonObject.class);
            String arrayKey = side.equalsIgnoreCase("BUY") ? "asks" : "bids";
            com.google.gson.JsonArray bookLevels = json.getAsJsonArray(arrayKey);

            if (bookLevels == null || bookLevels.size() == 0) {
                log.warn("Orderbook is completely empty for {} ({})", symbol, side);
                return -1.0;
            }

            // Top of book (best price)
            double bestPrice = bookLevels.get(0).getAsJsonArray().get(0).getAsDouble();

            double remainingQty = requestedQty;
            double totalCost = 0.0;

            for (int i = 0; i < bookLevels.size(); i++) {
                com.google.gson.JsonArray level = bookLevels.get(i).getAsJsonArray();
                double levelPrice = level.get(0).getAsDouble();
                double levelQty = level.get(1).getAsDouble();

                double fillQty = Math.min(remainingQty, levelQty);
                totalCost += (fillQty * levelPrice);
                remainingQty -= fillQty;

                if (remainingQty <= 0) break;
            }

            if (remainingQty > 0) {
                log.warn("[LIQUIDITY ALERT] Insufficient liquidity in top 20 levels of {} to {} {} units.", 
                        symbol, side, requestedQty);
                return -1.0;
            }

            double weightedAvgPrice = totalCost / requestedQty;
            
            double slippagePct;
            if (side.equalsIgnoreCase("BUY")) {
                slippagePct = ((weightedAvgPrice - bestPrice) / bestPrice) * 100.0;
            } else {
                slippagePct = ((bestPrice - weightedAvgPrice) / bestPrice) * 100.0;
            }

            if (slippagePct > maxSlippagePct) {
                log.warn("[SLIPPAGE ALERT] Expected {} slippage for {} ({:.3f}%) exceeds max allowed ({:.3f}%).", 
                        side, symbol, slippagePct, maxSlippagePct);
                return -1.0;
            }

            log.info("[ {} ] Orderbook OK: {} {} units | BestPrice={} | AvgFillPrice={} | Slippage={:.3f}%", 
                    symbol, side, requestedQty, bestPrice, weightedAvgPrice, slippagePct);
            
            return weightedAvgPrice;

        } catch (Exception e) {
            log.error("Failed to parse orderbook JSON for {}: {}", symbol, e.getMessage());
            return -1.0;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // ORDER BOOK SNAPSHOT (structured arrays for OFI analysis)
    // ═══════════════════════════════════════════════════════════════════════════

    /** Structured container for raw order book bid/ask arrays. */
    public static final class OrderBookSnapshot {
        public final double[] bidPrices;
        public final double[] bidQtys;
        public final double[] askPrices;
        public final double[] askQtys;

        public OrderBookSnapshot(double[] bidPrices, double[] bidQtys,
                                 double[] askPrices, double[] askQtys) {
            this.bidPrices = bidPrices;
            this.bidQtys   = bidQtys;
            this.askPrices = askPrices;
            this.askQtys   = askQtys;
        }
    }

    /**
     * Fetches the current order book depth and returns structured parallel arrays
     * of bid/ask prices and quantities for OFI analysis.
     *
     * @param symbol trading pair symbol, e.g. "BTCPHP".
     * @param limit  number of levels per side (max 20).
     * @return an {@link OrderBookSnapshot}, or {@code null} on failure.
     */
    public OrderBookSnapshot getOrderBookArrays(String symbol, int limit) {
        String url = String.format(
                "https://api.pro.coins.ph/openapi/quote/v1/depth?symbol=%s&limit=%d",
                symbol.toUpperCase(), limit);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            log.warn("Network error fetching orderbook arrays for {}: {}", symbol, e.getMessage());
            return null;
        }

        if (response.statusCode() != 200) {
            log.warn("Orderbook API HTTP {} for {}", response.statusCode(), symbol);
            return null;
        }

        try {
            JsonObject json = gson.fromJson(response.body(), JsonObject.class);
            com.google.gson.JsonArray bidsArr = json.getAsJsonArray("bids");
            com.google.gson.JsonArray asksArr = json.getAsJsonArray("asks");

            int bidCount = bidsArr != null ? bidsArr.size() : 0;
            int askCount = asksArr != null ? asksArr.size() : 0;

            double[] bidPrices = new double[bidCount];
            double[] bidQtys   = new double[bidCount];
            double[] askPrices = new double[askCount];
            double[] askQtys   = new double[askCount];

            for (int i = 0; i < bidCount; i++) {
                com.google.gson.JsonArray level = bidsArr.get(i).getAsJsonArray();
                bidPrices[i] = level.get(0).getAsDouble();
                bidQtys[i]   = level.get(1).getAsDouble();
            }
            for (int i = 0; i < askCount; i++) {
                com.google.gson.JsonArray level = asksArr.get(i).getAsJsonArray();
                askPrices[i] = level.get(0).getAsDouble();
                askQtys[i]   = level.get(1).getAsDouble();
            }

            return new OrderBookSnapshot(bidPrices, bidQtys, askPrices, askQtys);
        } catch (Exception e) {
            log.error("Failed to parse orderbook arrays for {}: {}", symbol, e.getMessage());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // HISTORICAL CANDLES (full OHLCV Candle objects)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Fetches historical candlesticks as fully structured {@link com.coinsbot.strategy.Candle}
     * objects from the public klines endpoint.
     *
     * @param symbol   the trading pair, e.g. "BTCPHP".
     * @param interval kline interval, e.g. "5m", "15m", "1h".
     * @param limit    number of candles to fetch (max 1000).
     * @return list of Candle objects in chronological order.
     */
    public java.util.List<com.coinsbot.strategy.Candle> getHistoricalCandles(
            String symbol, String interval, int limit) {

        String url = String.format(
                "https://api.pro.coins.ph/openapi/quote/v1/klines?symbol=%s&interval=%s&limit=%d",
                symbol.toUpperCase(), interval, limit);
        log.info("Fetching historical candles (OHLCV) from: {}", url);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RuntimeException("Network error fetching candles for " + symbol, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while fetching candles for " + symbol, e);
        }

        if (response.statusCode() != 200) {
            throw new RuntimeException("Klines API HTTP " + response.statusCode()
                    + " for '" + symbol + "'. Body: " + response.body());
        }

        java.util.List<com.coinsbot.strategy.Candle> candles = new java.util.ArrayList<>();
        try {
            com.google.gson.JsonArray mainArray = gson.fromJson(
                    response.body(), com.google.gson.JsonArray.class);
            for (int i = 0; i < mainArray.size(); i++) {
                com.google.gson.JsonArray k = mainArray.get(i).getAsJsonArray();
                // Kline format: [openTime, open, high, low, close, volume, ...]
                long   ts     = k.get(0).getAsLong();
                double open   = k.get(1).getAsDouble();
                double high   = k.get(2).getAsDouble();
                double low    = k.get(3).getAsDouble();
                double close  = k.get(4).getAsDouble();
                double volume = k.get(5).getAsDouble();
                candles.add(new com.coinsbot.strategy.Candle(ts, open, high, low, close, volume));
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse candle JSON for '" + symbol + "'", e);
        }

        log.info("Fetched {} historical candles for {}", candles.size(), symbol);
        return candles;
    }
}
