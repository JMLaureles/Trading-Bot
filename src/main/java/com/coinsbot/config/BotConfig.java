package com.coinsbot.config;

import com.coins.api.client.CoinsApiClient;
import com.coins.api.client.CoinsApiConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central configuration holder and bootstrap class for the trading bot.
 *
 * <p>Implements a thread-safe lazy singleton pattern so that only one
 * {@link CoinsApiClient} is ever created and shared across the application.
 *
 * <p><b>Required environment variables:</b>
 * <ul>
 *   <li>{@code COINS_API_KEY}    – Your Coins.ph API key.</li>
 *   <li>{@code COINS_API_SECRET} – Your Coins.ph secret key.</li>
 * </ul>
 *
 * <p><b>Optional environment variables:</b>
 * <ul>
 *   <li>{@code TRADING_PAIR}     – Override the default trading pair (default: {@value #DEFAULT_TRADING_PAIR}).</li>
 *   <li>{@code DRY_RUN}          – Set to {@code true} to enable paper-trading mode (no live orders placed).</li>
 *   <li>{@code STARTING_CAPITAL} – Simulated capital in PHP for the paper-trading portfolio (default: 10 000).</li>
 * </ul>
 *
 * <p><b>Security note:</b> Never hard-code API credentials here.
 * Use environment variables or a secure secrets manager and never commit
 * credentials to version control.
 */
public class BotConfig {

    private static final Logger log = LoggerFactory.getLogger(BotConfig.class);

    // ── Constants ────────────────────────────────────────────────────────────

    /** Default trading pair used when {@code TRADING_PAIR} env var is not set. */
    public static final String DEFAULT_TRADING_PAIR = "BCHPHP";

    /** Coins.ph Pro API base URL. */
    private static final String BASE_URL = "https://api.pro.coins.ph";

    /**
     * Request validity window in milliseconds, per the official Timing Security spec:
     * <pre>
     *   if (timestamp &lt; (serverTime + 1000)
     *       &amp;&amp; (serverTime - timestamp) &lt;= recvWindow) { // accept }
     * </pre>
     *
     * <p><b>Security note:</b> The docs recommend keeping this value as small as
     * practically possible to minimise replay-attack exposure. 5 000 ms is the
     * official default. For production bots with low-latency connectivity,
     * consider reducing to 2 000–3 000 ms.
     *
     * @see <a href="https://docs.coins.ph/rest-api/#timing-security">
     *      Coins.ph REST API – Timing Security</a>
     */
    private static final long RECV_WINDOW_MS = 5_000L;

    /**
     * Hard rate limits as documented:
     * <ul>
     *   <li>IP  limit : 120 requests / minute across {@code /openapi/*}</li>
     *   <li>UID limit : 180 requests / minute across {@code /openapi/*}</li>
     * </ul>
     * These are informational constants — actual enforcement is server-side.
     * The trading loop in {@link com.coinsbot.Main} should respect these limits
     * when configuring {@code POLL_INTERVAL_MS} to avoid HTTP 429 / 418 bans.
     */
    public static final int MAX_REQUESTS_PER_MINUTE_IP  = 120;
    public static final int MAX_REQUESTS_PER_MINUTE_UID = 180;

    // ── Singleton ────────────────────────────────────────────────────────────

    /**
     * Volatile reference ensures the double-checked locking idiom is safe
     * across all JVMs that implement the Java Memory Model correctly (Java 5+).
     */
    private static volatile BotConfig instance;

    // ── Instance state ───────────────────────────────────────────────────────

    private final CoinsApiClient apiClient;
    private final String tradingPair;
    private final boolean dryRun;
    private final double startingCapital;

    // ── Private constructor ──────────────────────────────────────────────────

    private BotConfig(CoinsApiClient apiClient, String tradingPair,
                       boolean dryRun, double startingCapital) {
        this.apiClient       = apiClient;
        this.tradingPair     = tradingPair;
        this.dryRun          = dryRun;
        this.startingCapital = startingCapital;
    }

    // ── Factory / singleton accessor ─────────────────────────────────────────

    /**
     * Returns the singleton {@link BotConfig}, creating it on the first call.
     *
     * <p>Thread-safe via double-checked locking.
     *
     * @return the shared {@link BotConfig} instance.
     * @throws IllegalStateException if {@code COINS_API_KEY} or
     *                               {@code COINS_API_SECRET} are not set.
     */
    public static BotConfig getInstance() {
        if (instance == null) {
            synchronized (BotConfig.class) {
                if (instance == null) {
                    instance = createInstance();
                }
            }
        }
        return instance;
    }

    /**
     * Reads credentials from the environment, builds the SDK client, and
     * returns a fully-initialised {@link BotConfig}.
     */
    private static BotConfig createInstance() {
        // ── Read and validate credentials ──────────────────────────────────
        String apiKey    = System.getenv("COINS_API_KEY");
        String secretKey = System.getenv("COINS_API_SECRET");

        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(
                "Environment variable COINS_API_KEY is not set. " +
                "Set it before starting the bot (e.g. export COINS_API_KEY=your_key).");
        }
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException(
                "Environment variable COINS_API_SECRET is not set. " +
                "Set it before starting the bot (e.g. export COINS_API_SECRET=your_secret).");
        }

        // ── Build the official Coins.ph SDK client ─────────────────────────
        log.info("Initialising Coins.ph API client → baseUrl={}", BASE_URL);

        CoinsApiConfig sdkConfig = CoinsApiConfig.builder()
                .apiKey(apiKey)
                .secretKey(secretKey)
                .baseUrl(BASE_URL)
                .recvWindow(RECV_WINDOW_MS)
                .build();

        CoinsApiClient client = new CoinsApiClient(sdkConfig);

        // ── Resolve trading pair ───────────────────────────────────────────
        String pair = System.getenv().getOrDefault("TRADING_PAIR", DEFAULT_TRADING_PAIR);
        log.info("Active trading pair: {}", pair);

        // ── Resolve paper-trading flags ────────────────────────────────────
        boolean dryRun = "true".equalsIgnoreCase(System.getenv("DRY_RUN"));
        if (dryRun) {
            log.warn("╔══════════════════════════════════════════╗");
            log.warn("║  DRY_RUN=true  ·  PAPER TRADING MODE    ║");
            log.warn("║  No real orders will be placed.          ║");
            log.warn("╚══════════════════════════════════════════╝");
        }

        double startingCapital = parseStartingCapital();
        log.info("Starting capital (simulation): {} PHP", startingCapital);

        return new BotConfig(client, pair, dryRun, startingCapital);
    }

    // ── Public getters ───────────────────────────────────────────────────────

    /**
     * Returns the single shared {@link CoinsApiClient} that provides access to
     * all Coins.ph API sub-clients (spot trading, wallet, fiat, etc.).
     *
     * @return the shared SDK client instance.
     */
    public CoinsApiClient getApiClient() {
        return apiClient;
    }

    /**
     * Returns the configured trading pair symbol (e.g. {@code "BCHPHP"}).
     * Sourced from the {@code TRADING_PAIR} env var, defaulting to
     * {@value #DEFAULT_TRADING_PAIR}.
     *
     * @return the trading pair string.
     */
    public String getTradingPair() {
        return tradingPair;
    }

    /**
     * Returns {@code true} when paper-trading (simulation) mode is active.
     * Controlled by the {@code DRY_RUN} environment variable.
     *
     * <p>When {@code true}, {@link com.coinsbot.Main} routes all signals to
     * {@link com.coinsbot.execution.SimulationTracker} instead of the live
     * {@link com.coinsbot.execution.TradeExecutor}.
     *
     * @return {@code true} if DRY_RUN mode is enabled.
     */
    public boolean isDryRun() {
        return dryRun;
    }

    /**
     * Returns the simulated starting capital in PHP.
     * Sourced from the {@code STARTING_CAPITAL} env var (default: 10 000).
     *
     * @return starting portfolio value.
     */
    public double getStartingCapital() {
        return startingCapital;
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    private static double parseStartingCapital() {
        String raw = System.getenv("STARTING_CAPITAL");
        if (raw == null || raw.isBlank()) return 10_000.0;
        try {
            double v = Double.parseDouble(raw.trim());
            if (v <= 0) throw new NumberFormatException("non-positive");
            return v;
        } catch (NumberFormatException e) {
            LoggerFactory.getLogger(BotConfig.class)
                .warn("Invalid STARTING_CAPITAL='{}'. Using default 10 000 PHP.", raw);
            return 10_000.0;
        }
    }
}
