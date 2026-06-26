package com.coinsbot.execution;

import com.coins.api.client.CoinsApiClient;
import com.coins.api.exception.CoinsApiException;
import com.coins.api.model.NewOrderRequest;
import com.coins.api.model.NewOrderResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;

/**
 * Translates strategy signals into live orders on the Coins.ph spot exchange.
 *
 * <p>All quantity/price values are handled as {@link BigDecimal} internally to
 * preserve full decimal precision and avoid floating-point rounding errors that
 * are unacceptable in financial calculations.
 *
 * <p>Public methods accept {@link String} quantities so callers can pass
 * human-readable values (e.g. {@code "0.01"}) without constructing
 * {@link BigDecimal} at the call site. The conversion is validated here.
 *
 * <h3>Usage example</h3>
 * <pre>{@code
 * TradeExecutor executor = new TradeExecutor(config.getApiClient());
 * NewOrderResponse resp = executor.placeMarketBuy("BCHPHP", "0.05");
 * System.out.println("Order ID: " + resp.getOrderId());
 * }</pre>
 */
public class TradeExecutor {

    private static final Logger log = LoggerFactory.getLogger(TradeExecutor.class);

    private final CoinsApiClient apiClient;

    // ── Constructor ──────────────────────────────────────────────────────────

    /**
     * Creates a new {@code TradeExecutor}.
     *
     * @param apiClient the shared {@link CoinsApiClient} used to submit orders.
     */
    public TradeExecutor(CoinsApiClient apiClient) {
        this.apiClient = apiClient;
    }

    // ── Public order methods ─────────────────────────────────────────────────

    /**
     * Places a MARKET BUY order on the Coins.ph spot exchange.
     *
     * <p>The {@code quantity} string is parsed to {@link BigDecimal} for
     * precision safety before being forwarded to the SDK.
     *
     * @param symbol   trading pair symbol, e.g. {@code "BCHPHP"}.
     * @param quantity base-asset amount to buy, e.g. {@code "0.01"}.
     * @return {@link NewOrderResponse} from the exchange containing the order ID
     *         and execution status.
     * @throws CoinsApiException        if the Coins.ph API rejects the order.
     * @throws IllegalArgumentException if {@code quantity} is null, blank, or
     *                                  not a positive decimal number.
     */
    public NewOrderResponse placeMarketBuy(String symbol, String quantity)
            throws CoinsApiException {

        BigDecimal qty = parseAndValidateQuantity(quantity);
        log.info("Placing MARKET BUY  | symbol={} quantity={}", symbol, qty.toPlainString());

        NewOrderRequest request = NewOrderRequest.builder()
                .symbol(symbol)
                .side("BUY")
                .type("MARKET")
                .quantity(qty)
                .build();

        NewOrderResponse response = apiClient.spotTrading().newOrder(request);

        log.info("BUY order confirmed | orderId={} status={} executedQty={}",
                response.getOrderId(), response.getStatus(), response.getExecutedQty());

        return response;
    }

    /**
     * Places a MARKET SELL order on the Coins.ph spot exchange.
     *
     * <p>The {@code quantity} string is parsed to {@link BigDecimal} for
     * precision safety before being forwarded to the SDK.
     *
     * @param symbol   trading pair symbol, e.g. {@code "BCHPHP"}.
     * @param quantity base-asset amount to sell, e.g. {@code "0.01"}.
     * @return {@link NewOrderResponse} from the exchange containing the order ID
     *         and execution status.
     * @throws CoinsApiException        if the Coins.ph API rejects the order.
     * @throws IllegalArgumentException if {@code quantity} is null, blank, or
     *                                  not a positive decimal number.
     */
    public NewOrderResponse placeMarketSell(String symbol, String quantity)
            throws CoinsApiException {

        BigDecimal qty = parseAndValidateQuantity(quantity);
        log.info("Placing MARKET SELL | symbol={} quantity={}", symbol, qty.toPlainString());

        NewOrderRequest request = NewOrderRequest.builder()
                .symbol(symbol)
                .side("SELL")
                .type("MARKET")
                .quantity(qty)
                .build();

        NewOrderResponse response = apiClient.spotTrading().newOrder(request);

        log.info("SELL order confirmed | orderId={} status={} executedQty={}",
                response.getOrderId(), response.getStatus(), response.getExecutedQty());

        return response;
    }

    /**
     * Fetches the available (free) balance for a specific asset (e.g., "PHP" or "BTC") 
     * from your live Coins.ph wallet.
     *
     * @param assetName The ticker of the asset (e.g., "PHP", "BTC", "ETH").
     * @return The available balance as a double, or 0.0 if not found or if an API error occurs.
     */
    public double getAvailableBalance(String assetName) {
        try {
            com.coins.api.model.AccountInfoResponse info = apiClient.wallet().getAccount(null);
            if (info != null && info.getBalances() != null) {
                for (com.coins.api.model.BalanceSimVo balance : info.getBalances()) {
                    if (balance.getAsset().equalsIgnoreCase(assetName)) {
                        return balance.getFree().doubleValue();
                    }
                }
            }
        } catch (Exception e) {
            log.error("Failed to fetch live account balance for {}: {}", assetName, e.getMessage());
        }
        return 0.0;
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    private BigDecimal parseAndValidateQuantity(String quantity) {
        if (quantity == null || quantity.isBlank()) {
            throw new IllegalArgumentException("Quantity must not be null or blank.");
        }
        BigDecimal qty;
        try {
            qty = new BigDecimal(quantity.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Quantity is not a valid decimal number: " + quantity, e);
        }
        if (qty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Quantity must be greater than zero: " + quantity);
        }
        return qty;
    }
}
