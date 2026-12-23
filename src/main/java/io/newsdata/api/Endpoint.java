package io.newsdata.api;

/**
 * Endpoint identifiers for the {@link NewsDataApiClient} pagination helpers.
 * {@code scrollAll} and {@code paginate} accept the news and count
 * endpoints only; {@link #SOURCES}, {@link #SOURCES_V2} and the
 * {@code WEBSOCKET_*} identifiers are rejected before any request.
 *
 * <p>The string returned by {@link #key()} is the key used internally for
 * filter lookup and request validation; the URL path comes from
 * {@link Constants#ENDPOINT_PATHS}.
 */
public enum Endpoint {
    /** {@code /1/latest} — latest news. */
    LATEST("latest"),
    /** {@code /1/archive} — historical news. */
    ARCHIVE("archive"),
    /** {@code /1/crypto} — cryptocurrency news. */
    CRYPTO("crypto"),
    /** {@code /1/sources} — available news sources (single page). */
    SOURCES("sources"),
    /** {@code /1/market} — market / financial news. */
    MARKET("market"),
    /**
     * {@code /1/count} — news counts: one total, or per time interval with
     * {@code interval} (requires {@code from_date}/{@code to_date}).
     */
    COUNT("count"),
    /**
     * {@code /1/crypto/count} — crypto news counts: one total, or per time
     * interval with {@code interval} (requires {@code from_date}/{@code to_date}).
     */
    CRYPTO_COUNT("crypto_count"),
    /**
     * {@code /1/market/count} — market news counts: one total, or per time
     * interval with {@code interval} (requires {@code from_date}/{@code to_date}).
     */
    MARKET_COUNT("market_count"),

    /** {@code /2/news} — latest news, or historical with dates. */
    NEWS_V2("news_v2"),
    /** {@code /2/market} — market / financial news. */
    MARKET_V2("market_v2"),
    /** {@code /2/crypto} — cryptocurrency news. */
    CRYPTO_V2("crypto_v2"),
    /** {@code /2/sources} — available news sources (single page). */
    SOURCES_V2("sources_v2"),
    /** {@code /2/count/news} — news counts per time interval. */
    COUNT_NEWS_V2("count_news_v2"),
    /** {@code /2/count/market} — market news counts per time interval. */
    COUNT_MARKET_V2("count_market_v2"),
    /** {@code /2/count/crypto} — crypto news counts per time interval. */
    COUNT_CRYPTO_V2("count_crypto_v2"),

    /** {@code /2/websocket/register/news} — register a real-time news query. */
    WEBSOCKET_REGISTER_NEWS("websocket_register_news"),
    /**
     * {@code /2/websocket/register/market} — register a real-time
     * financial-market query.
     */
    WEBSOCKET_REGISTER_MARKET("websocket_register_market"),
    /**
     * Register a real-time news query; the same endpoint as
     * {@link #WEBSOCKET_REGISTER_NEWS}, whose key it returns.
     *
     * @deprecated Use {@link #WEBSOCKET_REGISTER_NEWS} instead, or
     *             {@link #WEBSOCKET_REGISTER_MARKET} for market news.
     *             {@code WEBSOCKET_REGISTER} will be removed in a future
     *             release.
     */
    @Deprecated(forRemoval = true)
    WEBSOCKET_REGISTER("websocket_register_news"),
    /** {@code /2/websocket/fetch} — list registered real-time queries. */
    WEBSOCKET_FETCH("websocket_fetch"),
    /** {@code /2/websocket/delete} — delete a registered real-time query. */
    WEBSOCKET_DELETE("websocket_delete");

    private final String key;

    Endpoint(String key) {
        this.key = key;
    }

    /** Internal lowercase identifier, also used as the filter map key. */
    public String key() {
        return key;
    }
}
