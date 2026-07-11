package com.coinsbot.execution;

import com.coins.api.client.CoinsApiClient;
import com.coins.api.exception.CoinsApiException;
import com.coins.api.model.NewOrderRequest;
import com.coins.api.model.NewOrderResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Translates strategy signals into live orders on the Coins.ph spot exchange.
 *
 * <p>All orders are submitted as {@code LIMIT_MAKER} to guarantee maker-only
 * execution. A {@code LIMIT_MAKER} order is automatically rejected by the
 * exchange if it would immediately match against an existing resting order
 * (i.e. if the limit price would cross the spread), ensuring the bot never
 * pays taker fees and is never exposed to execution slippage.
 *
 * <p>All quantity/price values are handled as {@link BigDecimal} internally to
 * preserve full decimal precision and avoid floating-point rounding errors that
 * are unacceptable in financial calculations.
 *
 * <p>Public methods accept {@link String} quantities and {@code double} prices
 * so callers can pass human-readable values without constructing
 * {@link BigDecimal} at the call site. The conversion is validated here.
 *
 * <h3>Usage example</h3>
 * <pre>{@code
 * TradeExecutor executor = new TradeExecutor(config.getApiClient());
 * // Post a maker buy at the current best bid
 * NewOrderResponse resp = executor.placeLimitMakerBuy("BCHPHP", "0.05", 23150.00);
 * System.out.println("Order ID: " + resp.getOrderId());
 * }</pre>
 */
public class TradeExecutor {

    private static final Logger log = LoggerFactory.getLogger(TradeExecutor.class);

    /**
     * Decimal scale used for limit prices submitted to the exchange.
     * Coins.ph BCHPHP supports 2 decimal places for price.
     */
    private static final int PRICE_SCALE = 2;

    /**
     * Decimal scale used for order quantities submitted to the exchange.
     * Coins.ph BCHPHP supports up to 4 decimal places for quantity.
     */
    private static final int QTY_SCALE = 4;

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
     * Places a LIMIT_MAKER BUY order on the Coins.ph spot exchange.
     *
     * <p>The order is posted at the specified {@code limitPrice}, which should
     * be at or below the current best bid to ensure it rests on the order book
     * as a maker order. If the price would cross the spread and immediately
     * match, the exchange rejects the order — this is by design.
     *
     * @param symbol     trading pair symbol, e.g. {@code "BCHPHP"}.
     * @param quantity   base-asset amount to buy, e.g. {@code "0.01"}.
     * @param limitPrice the limit price at which to post the buy order.
     * @return {@link NewOrderResponse} from the exchange containing the order ID
     *         and execution status.
     * @throws CoinsApiException        if the Coins.ph API rejects the order
     *                                  (including LIMIT_MAKER cross-spread rejection).
     * @throws IllegalArgumentException if {@code quantity} is null, blank, or
     *                                  not a positive decimal number.
     */
    public NewOrderResponse placeLimitMakerBuy(String symbol, String quantity, double limitPrice)
            throws CoinsApiException {

        BigDecimal qty = parseAndValidateQuantity(quantity);
        BigDecimal price = BigDecimal.valueOf(limitPrice)
                .setScale(PRICE_SCALE, RoundingMode.DOWN);

        log.info("Placing LIMIT_MAKER BUY  | symbol={} quantity={} price={}",
                symbol, qty.toPlainString(), price.toPlainString());

        NewOrderRequest request = NewOrderRequest.builder()
                .symbol(symbol)
                .side("BUY")
                .type("LIMIT_MAKER")
                .quantity(qty)
                .price(price)
                .build();

        NewOrderResponse response = apiClient.spotTrading().newOrder(request);

        log.info("LIMIT_MAKER BUY confirmed | orderId={} status={} executedQty={}",
                response.getOrderId(), response.getStatus(), response.getExecutedQty());

        return response;
    }

    /**
     * Places a LIMIT_MAKER SELL order on the Coins.ph spot exchange.
     *
     * <p>The order is posted at the specified {@code limitPrice}, which should
     * be at or above the current best ask to ensure it rests on the order book
     * as a maker order. If the price would cross the spread and immediately
     * match, the exchange rejects the order — this is by design.
     *
     * @param symbol     trading pair symbol, e.g. {@code "BCHPHP"}.
     * @param quantity   base-asset amount to sell, e.g. {@code "0.01"}.
     * @param limitPrice the limit price at which to post the sell order.
     * @return {@link NewOrderResponse} from the exchange containing the order ID
     *         and execution status.
     * @throws CoinsApiException        if the Coins.ph API rejects the order
     *                                  (including LIMIT_MAKER cross-spread rejection).
     * @throws IllegalArgumentException if {@code quantity} is null, blank, or
     *                                  not a positive decimal number.
     */
    public NewOrderResponse placeLimitMakerSell(String symbol, String quantity, double limitPrice)
            throws CoinsApiException {

        BigDecimal qty = parseAndValidateQuantity(quantity);
        BigDecimal price = BigDecimal.valueOf(limitPrice)
                .setScale(PRICE_SCALE, RoundingMode.UP);

        log.info("Placing LIMIT_MAKER SELL | symbol={} quantity={} price={}",
                symbol, qty.toPlainString(), price.toPlainString());

        NewOrderRequest request = NewOrderRequest.builder()
                .symbol(symbol)
                .side("SELL")
                .type("LIMIT_MAKER")
                .quantity(qty)
                .price(price)
                .build();

        NewOrderResponse response = apiClient.spotTrading().newOrder(request);

        log.info("LIMIT_MAKER SELL confirmed | orderId={} status={} executedQty={}",
                response.getOrderId(), response.getStatus(), response.getExecutedQty());

        return response;
    }

    /**
     * Places a MARKET SELL order for emergency stop-loss exits.
     *
     * <p><b>WARNING:</b> This method uses {@code MARKET} order type, which fills
     * instantly at the best available price. It incurs taker fees (0.10%) and
     * potential slippage, but <em>guarantees execution</em>. This is the correct
     * behaviour for capital protection during a stop-loss event — accepting a
     * small fee/slippage cost is strictly preferable to the catastrophic risk
     * of chasing a crashing market with unfilled LIMIT_MAKER orders.
     *
     * <p>This method is <b>exclusively</b> for stop-loss exits. All other order
     * types (signal BUY, signal SELL, take profit) continue to use
     * {@code LIMIT_MAKER} for maker fee benefits.
     *
     * @param symbol   trading pair symbol, e.g. {@code "BCHPHP"}.
     * @param quantity base-asset amount to sell, e.g. {@code "0.01"}.
     * @return {@link NewOrderResponse} from the exchange.
     * @throws CoinsApiException        if the Coins.ph API rejects the order.
     * @throws IllegalArgumentException if {@code quantity} is invalid.
     */
    public NewOrderResponse placeMarketSell(String symbol, String quantity)
            throws CoinsApiException {

        BigDecimal qty = parseAndValidateQuantity(quantity);

        log.warn("Placing EMERGENCY MARKET SELL | symbol={} quantity={}",
                symbol, qty.toPlainString());

        NewOrderRequest request = NewOrderRequest.builder()
                .symbol(symbol)
                .side("SELL")
                .type("MARKET")
                .quantity(qty)
                .build();

        NewOrderResponse response = apiClient.spotTrading().newOrder(request);

        log.warn("EMERGENCY MARKET SELL confirmed | orderId={} status={} executedQty={}",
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

    // ── Startup reconciliation methods ───────────────────────────────────────

    /**
     * Retrieves the available (free) balance of a specific crypto asset from
     * the exchange wallet. This is the core query for crash recovery: if the
     * bot restarts and finds a non-dust balance of the base asset (e.g. BCH),
     * it knows a position survived the crash and must be re-attached.
     *
     * <p>This method is functionally identical to {@link #getAvailableBalance}
     * but is named distinctly for clarity in the reconciliation flow and
     * includes additional crash-recovery logging.
     *
     * @param asset the ticker symbol of the asset to query (e.g. "BCH", "BTC").
     * @return the available balance as a double, or 0.0 if the asset is not
     *         found or the API call fails.
     */
    public double getAssetBalance(String asset) {
        log.info("[RECONCILE] Querying exchange balance for asset: {}", asset);
        try {
            com.coins.api.model.AccountInfoResponse info =
                    apiClient.wallet().getAccount(null);
            if (info != null && info.getBalances() != null) {
                for (com.coins.api.model.BalanceSimVo balance : info.getBalances()) {
                    if (balance.getAsset().equalsIgnoreCase(asset)) {
                        double free = balance.getFree().doubleValue();
                        log.info("[RECONCILE] {} balance: free={} locked={}",
                                asset, balance.getFree(), balance.getLocked());
                        return free;
                    }
                }
                log.warn("[RECONCILE] Asset {} not found in wallet response.",
                        asset);
            }
        } catch (Exception e) {
            log.error("[RECONCILE] Failed to fetch balance for {}: {}",
                    asset, e.getMessage(), e);
        }
        return 0.0;
    }

    /**
     * Cancels ALL open orders for a given trading pair on the exchange.
     *
     * <p>This is the first step of crash recovery. When the bot restarts after
     * a blackout, any orphaned LIMIT_MAKER orders from the previous session
     * may still be resting on the exchange order book. If left unmanaged, they
     * could fill unexpectedly at stale prices. This method wipes the slate
     * clean by:
     * <ol>
     *   <li>Fetching all currently open orders for the symbol via
     *       {@code getOpenOrders()}.</li>
     *   <li>Logging each orphaned order's ID, side, price, and quantity for
     *       audit trail purposes.</li>
     *   <li>Issuing a bulk {@code cancelAllOrders()} call to remove them all
     *       in a single API request.</li>
     * </ol>
     *
     * @param symbol the trading pair symbol (e.g. "BCHPHP").
     * @return the number of orders that were successfully cancelled, or 0 if
     *         there were no open orders or the API call failed.
     */
    public int cancelAllOpenOrders(String symbol) {
        log.info("[RECONCILE] Checking for orphaned open orders on {}...",
                symbol);
        try {
            // Step 1: Fetch all currently open orders
            com.coins.api.model.OpenOrdersRequest openReq =
                    com.coins.api.model.OpenOrdersRequest.builder()
                            .symbol(symbol)
                            .build();

            java.util.List<com.coins.api.model.OrderResponse> openOrders =
                    apiClient.spotTrading().getOpenOrders(openReq);

            if (openOrders == null || openOrders.isEmpty()) {
                log.info("[RECONCILE] No open orders found for {} — slate "
                        + "is clean.", symbol);
                return 0;
            }

            // Step 2: Log each orphaned order for audit trail
            log.warn("[RECONCILE] Found {} orphaned open order(s) on {}:",
                    openOrders.size(), symbol);
            for (com.coins.api.model.OrderResponse order : openOrders) {
                log.warn("[RECONCILE]   orderId={} side={} type={} "
                                + "price={} origQty={} executedQty={} "
                                + "status={}",
                        order.getOrderId(), order.getSide(),
                        order.getType(), order.getPrice(),
                        order.getOrigQty(), order.getExecutedQty(),
                        order.getStatus());
            }

            // Step 3: Bulk cancel all open orders
            com.coins.api.model.CancelAllOrdersRequest cancelAllReq =
                    com.coins.api.model.CancelAllOrdersRequest.builder()
                            .symbol(symbol)
                            .build();

            java.util.List<com.coins.api.model.CancelOrderResponse>
                    cancelResults = apiClient.spotTrading()
                            .cancelAllOrders(cancelAllReq);

            int cancelledCount = 0;
            if (cancelResults != null) {
                for (com.coins.api.model.CancelOrderResponse cr
                        : cancelResults) {
                    if ("CANCELED".equalsIgnoreCase(cr.getStatus())) {
                        cancelledCount++;
                    }
                    log.info("[RECONCILE]   Cancel result: orderId={} "
                                    + "status={} executedQty={}",
                            cr.getOrderId(), cr.getStatus(),
                            cr.getExecutedQty());
                }
            }

            log.warn("[RECONCILE] Cancelled {}/{} orphaned orders on {}.",
                    cancelledCount, openOrders.size(), symbol);
            return cancelledCount;

        } catch (com.coins.api.exception.CoinsApiException e) {
            log.error("[RECONCILE] API error cancelling open orders on {}: {}",
                    symbol, e.getMessage());
            return 0;
        } catch (Exception e) {
            log.error("[RECONCILE] Unexpected error during order cleanup "
                    + "on {}: {}", symbol, e.getMessage(), e);
            return 0;
        }
    }

    // ── Order lifecycle management ───────────────────────────────────────────

    /**
     * Cancels an open order on the Coins.ph spot exchange by its numeric order ID.
     *
     * <p>This is the core of the cancel-and-chase mechanism for {@code LIMIT_MAKER}
     * orders on thin pairs. When a posted limit order fails to fill within the
     * configured timeout window, the main loop calls this method to pull the
     * order off the book, release the locked capital, and allow the bot to
     * re-evaluate on the next tick.
     *
     * <p>Returns the full {@link com.coins.api.model.CancelOrderResponse} so the
     * caller can inspect {@code executedQty} and {@code origQty} to detect
     * partial fills and adjust position tracking accordingly.
     *
     * @param orderId the exchange-assigned numeric order ID returned by
     *                {@link NewOrderResponse#getOrderId()}.
     * @return the {@link com.coins.api.model.CancelOrderResponse} if the exchange
     *         confirmed the cancellation (status {@code "CANCELED"}), or
     *         {@code null} on any failure (network error, order already filled,
     *         unknown ID, etc.).
     */
    public com.coins.api.model.CancelOrderResponse cancelOrder(Long orderId) {
        if (orderId == null) {
            log.warn("[CANCEL] Attempted to cancel a null orderId — skipping.");
            return null;
        }

        log.info("[CANCEL] Requesting cancellation of orderId={}", orderId);

        try {
            com.coins.api.model.CancelOrderRequest cancelReq =
                    com.coins.api.model.CancelOrderRequest.builder()
                            .orderId(orderId)
                            .build();

            com.coins.api.model.CancelOrderResponse cancelResp =
                    apiClient.spotTrading().cancelOrder(cancelReq);

            String status = cancelResp.getStatus();
            BigDecimal executedQty = cancelResp.getExecutedQty();

            log.info("[CANCEL] orderId={} status={} executedQty={} origQty={} side={}",
                    orderId, status, executedQty,
                    cancelResp.getOrigQty(), cancelResp.getSide());

            if ("CANCELED".equalsIgnoreCase(status)) {
                if (executedQty != null
                        && executedQty.compareTo(BigDecimal.ZERO) > 0) {
                    log.warn("[CANCEL] Partial fill detected before cancel: "
                                    + "executedQty={} of origQty={}",
                            executedQty, cancelResp.getOrigQty());
                }
                return cancelResp;
            } else {
                log.warn("[CANCEL] Unexpected status after cancel: "
                                + "orderId={} status={}", orderId, status);
                return null;
            }

        } catch (com.coins.api.exception.CoinsApiException e) {
            // Common case: order was already filled between our check and cancel
            log.warn("[CANCEL] API rejected cancel for orderId={}: {}",
                    orderId, e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("[CANCEL] Unexpected error cancelling orderId={}: {}",
                    orderId, e.getMessage(), e);
            return null;
        }
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    private BigDecimal parseAndValidateQuantity(String quantity) {
        if (quantity == null || quantity.isBlank()) {
            throw new IllegalArgumentException("Quantity must not be null or blank.");
        }
        BigDecimal qty;
        try {
            qty = new BigDecimal(quantity.trim()).setScale(QTY_SCALE, RoundingMode.DOWN);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Quantity is not a valid decimal number: " + quantity, e);
        }
        if (qty.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Quantity must be greater than zero: " + quantity);
        }
        return qty;
    }
}
