package io.newsdata.api;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.newsdata.api.exception.NewsdataApiException;
import io.newsdata.api.exception.NewsdataAuthException;
import io.newsdata.api.exception.NewsdataException;
import io.newsdata.api.exception.NewsdataNetworkException;
import io.newsdata.api.exception.NewsdataRateLimitException;
import io.newsdata.api.exception.NewsdataServerException;
import io.newsdata.api.exception.NewsdataValidationException;

/**
 * Synchronous HTTP client for the Newsdata.io REST API.
 *
 * <p>Construct via {@link #builder()}. Methods are safe for concurrent use
 * by multiple threads. The endpoint methods take a
 * {@code Map<String, Object>} of filters (use {@link Params} for fluent
 * construction), except {@link #websocketFetch()}, which takes none, and
 * {@link #websocketDelete(String)}, which takes a registration id. They
 * return a {@link NewsdataResponse}; failures throw subclasses of
 * {@link NewsdataException}.
 *
 * <pre>{@code
 * NewsDataApiClient client = NewsDataApiClient.builder()
 *     .apiKey(System.getenv("NEWSDATA_API_KEY"))
 *     .build();
 *
 * NewsdataResponse resp = client.newsV2(Params.of()
 *     .with("q", "bitcoin")
 *     .with("country", List.of("us", "gb"))
 *     .with("language", List.of("en")));
 *
 * for (ArticleV2 a : resp.articlesV2(client.objectMapper())) {
 *     System.out.println(a.title());
 * }
 * }</pre>
 */
public final class NewsDataApiClient {
    private final String apiKey;
    private final String baseUrl;
    private final Duration timeout;
    private final int maxRetries;
    private final Duration retryBackoff;
    private final Duration retryBackoffMax;
    private final Duration paginationDelay;
    private final boolean includeHeaders;
    private final HttpClient httpClient;
    private final BiConsumer<String, String> logger;
    private final ObjectMapper objectMapper;

    private NewsDataApiClient(Builder b) {
        if (b.apiKey == null || b.apiKey.isEmpty()) {
            throw new NewsdataValidationException("apiKey must be a non-empty string", "apiKey");
        }
        this.apiKey = b.apiKey;
        this.baseUrl = checkedBaseUrl(b.baseUrl);
        this.timeout = b.timeout;
        this.maxRetries = Math.max(1, b.maxRetries);
        this.retryBackoff = b.retryBackoff;
        this.retryBackoffMax = b.retryBackoffMax;
        this.paginationDelay = b.paginationDelay;
        this.includeHeaders = b.includeHeaders;
        this.httpClient = b.httpClient != null
                ? b.httpClient
                : HttpClient.newBuilder().connectTimeout(b.timeout).build();
        this.logger = b.logger;
        this.objectMapper = new ObjectMapper();
    }

    /** Construct a builder. {@code apiKey} is required; everything else has sensible defaults. */
    public static Builder builder() { return new Builder(); }

    /** The Jackson ObjectMapper used to decode responses. */
    public ObjectMapper objectMapper() { return objectMapper; }

    // ---- endpoint methods ------------------------------------------------

    /** Latest news. GET /1/latest. */
    public NewsdataResponse latest(Map<String, Object> params) {
        return request(Endpoint.LATEST.key(), params);
    }

    /** Historical news. GET /1/archive. */
    public NewsdataResponse archive(Map<String, Object> params) {
        return request(Endpoint.ARCHIVE.key(), params);
    }

    /** Cryptocurrency news. GET /1/crypto. */
    public NewsdataResponse crypto(Map<String, Object> params) {
        return request(Endpoint.CRYPTO.key(), params);
    }

    /** Available news sources. Single-page endpoint. GET /1/sources. */
    public NewsdataResponse sources(Map<String, Object> params) {
        return request(Endpoint.SOURCES.key(), params);
    }

    /** Market / financial news. GET /1/market. */
    public NewsdataResponse market(Map<String, Object> params) {
        return request(Endpoint.MARKET.key(), params);
    }

    /**
     * News counts: one total, or one per time interval when {@code interval}
     * is set. Requires {@code from_date} and {@code to_date}. GET /1/count.
     */
    public NewsdataResponse count(Map<String, Object> params) {
        return request(Endpoint.COUNT.key(), params);
    }

    /**
     * Crypto news counts: one total, or one per time interval when
     * {@code interval} is set. Requires {@code from_date} and {@code to_date}.
     */
    public NewsdataResponse cryptoCount(Map<String, Object> params) {
        return request(Endpoint.CRYPTO_COUNT.key(), params);
    }

    /**
     * Market news counts: one total, or one per time interval when
     * {@code interval} is set. Requires {@code from_date} and {@code to_date}.
     */
    public NewsdataResponse marketCount(Map<String, Object> params) {
        return request(Endpoint.MARKET_COUNT.key(), params);
    }

    // ---- real-time query management --------------------------------------

    // ---- v2 endpoints -------------------------------------------------
    //
    // v2 renames the filter vocabulary to snake_case (q_in_title,
    // exclude_country, source_priority, content, remove_duplicate, ...) and
    // folds domain/domainurl/excludedomain/excludedomainurl into source_url /
    // exclude_source_url. Responses carry total_results / next_page, which
    // NewsdataResponse exposes as totalResults() / nextPage() either way.

    /**
     * Latest news, or historical news when {@code params} carries
     * {@code from_date} / {@code to_date}. {@code GET /2/news}
     *
     * <p>There is no {@code /2/archive}; this endpoint covers both.
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse newsV2(Map<String, Object> params) {
        return request("news_v2", params);
    }

    /**
     * Market / financial news. {@code GET /2/market}
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse marketV2(Map<String, Object> params) {
        return request("market_v2", params);
    }

    /**
     * Cryptocurrency news. {@code GET /2/crypto}
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse cryptoV2(Map<String, Object> params) {
        return request("crypto_v2", params);
    }

    /**
     * Available news sources. {@code GET /2/sources} Single-page endpoint;
     * {@code scrollAll} and {@code paginate} are not supported.
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse sourcesV2(Map<String, Object> params) {
        return request("sources_v2", params);
    }

    /**
     * News counts per time interval. {@code GET /2/count/news}
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse countNewsV2(Map<String, Object> params) {
        return request("count_news_v2", params);
    }

    /**
     * Market news counts per time interval. {@code GET /2/count/market}
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse countMarketV2(Map<String, Object> params) {
        return request("count_market_v2", params);
    }

    /**
     * Crypto news counts per time interval. {@code GET /2/count/crypto}
     *
     * @param params endpoint filters
     * @return the decoded response
     */
    public NewsdataResponse countCryptoV2(Map<String, Object> params) {
        return request("count_crypto_v2", params);
    }

    /**
     * Register a real-time WebSocket query for news.
     * POST /2/websocket/register/news.
     *
     * <p>The real-time service is v2 only, so this takes the same filter names
     * as {@link #newsV2} ({@code q}, {@code q_in_title}, {@code country},
     * {@code exclude_country}, {@code source_url}, {@code content},
     * {@code exclude_field}, {@code timezone}, …); the date, paging and
     * sorting filters, {@code id} and {@code url} do not apply to a standing
     * query. The streamed articles have the {@link #newsV2} layout. The new
     * query's id is at {@code results.registration_id} — pass it to
     * {@link NewsDataApiWebSocket#stream}.
     *
     * <p>Registering an identical query twice throws
     * {@link io.newsdata.api.exception.NewsdataApiException} with status 409;
     * the existing id is in its response body.
     *
     * <p>Replaces the deprecated {@link #websocketRegister(Map)}.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     */
    public NewsdataResponse websocketRegisterNews(Map<String, Object> params) {
        return request(Endpoint.WEBSOCKET_REGISTER_NEWS.key(), params == null ? Map.of() : params);
    }

    /**
     * Register a real-time WebSocket query for financial-market news.
     * POST /2/websocket/register/market.
     *
     * <p>Needs market access on the plan; without it the server answers 403,
     * which throws {@link io.newsdata.api.exception.NewsdataAuthException}.
     * Takes the filter names of {@link #marketV2} that apply to a standing
     * query, {@code market_id} included (listing ids such as
     * {@code aapl-us-vy}); {@code category}, {@code exclude_category} and
     * {@code region} are not accepted and throw
     * {@link NewsdataValidationException} before any request. The streamed
     * articles have the {@link #marketV2} layout: they carry
     * {@link ArticleV2#marketId()} and {@link ArticleV2#ticker()}, and no
     * {@code category} or {@code ai.region}. The new query's id is at
     * {@code results.registration_id}; a duplicate throws with status 409 as
     * for {@link #websocketRegisterNews(Map)}.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     */
    public NewsdataResponse websocketRegisterMarket(Map<String, Object> params) {
        return request(Endpoint.WEBSOCKET_REGISTER_MARKET.key(), params == null ? Map.of() : params);
    }

    /**
     * Register a real-time WebSocket query for news.
     * POST /2/websocket/register/news.
     *
     * <p>Takes exactly the parameters of {@link #websocketRegisterNews(Map)}
     * and registers the same news query.
     *
     * @param params query filters (may be a single {@code rawQuery})
     * @return the decoded response
     * @deprecated Use {@link #websocketRegisterNews(Map)} instead, or
     *             {@link #websocketRegisterMarket(Map)} for market news.
     *             {@code websocketRegister} will be removed in a future
     *             release.
     */
    @Deprecated(forRemoval = true)
    public NewsdataResponse websocketRegister(Map<String, Object> params) {
        return websocketRegisterNews(params);
    }

    /**
     * List the account's registered real-time queries. GET /2/websocket/fetch.
     *
     * <p>{@code results} is a list with one entry per query, each carrying its
     * {@code registration_id}, its {@code stream_type} ({@code news} or
     * {@code market}), the filters it was registered with ({@code query}),
     * how many devices are streaming it now ({@code active_clients}) and when
     * one last connected ({@code last_used}, UTC).
     */
    public NewsdataResponse websocketFetch() {
        return request(Endpoint.WEBSOCKET_FETCH.key(), Map.of());
    }

    /** Delete a registered real-time query. DELETE /2/websocket/delete. */
    public NewsdataResponse websocketDelete(String registrationId) {
        if (registrationId == null || registrationId.isEmpty()) {
            throw new NewsdataValidationException(
                    "registrationId must be a non-empty string", "registration_id");
        }
        return request(Endpoint.WEBSOCKET_DELETE.key(),
                Map.of("registration_id", registrationId));
    }

    /** The API key, for the WebSocket handshake URL. */
    String apiKey() { return apiKey; }

    /** The HTTP client, reused for the WebSocket handshake. */
    HttpClient httpClient() { return httpClient; }

    /** Forward a log line from the WebSocket layer. */
    void logFromWebSocket(String level, String message) { log(level, message); }

    // ---- pagination ------------------------------------------------------

    /**
     * Follow the {@code next_page} cursors (v1: {@code nextPage}) and return
     * one merged response, capped at {@code maxResults} results (0 = no cap,
     * follow to exhaustion; a negative value throws
     * {@link NewsdataValidationException} before a request is sent).
     *
     * <p>Only the news and count endpoints page
     * ({@link Constants#PAGEABLE_ENDPOINTS}); any other endpoint throws
     * {@link NewsdataValidationException} before a request is sent.
     */
    public NewsdataResponse scrollAll(Endpoint endpoint, Map<String, Object> params, int maxResults) {
        requirePageable("scrollAll", endpoint);
        if (maxResults < 0) {
            throw new NewsdataValidationException(
                    "maxResults must be 0 (no cap) or positive (got " + maxResults + ")",
                    "maxResults");
        }
        // Validated once: later pages only add the cursor (a rawQuery must stay
        // the only caller parameter, so it cannot be validated again with it).
        Map<String, String> req = new LinkedHashMap<>(Validator.validateAndEncode(endpoint.key(), params));
        ArrayNode merged = objectMapper.createArrayNode();
        NewsdataResponse last = null;
        int total = 0;
        for (;;) {
            NewsdataResponse resp = send(endpoint.key(), req);
            last = resp;
            total = resp.totalResults() != 0 ? resp.totalResults() : total;
            JsonNode results = resp.results();
            if (results != null && results.isArray()) {
                for (JsonNode item : results) merged.add(item);
            }
            String nextPage = resp.nextPage();
            if (maxResults > 0 && merged.size() >= maxResults) {
                while (merged.size() > maxResults) merged.remove(merged.size() - 1);
                nextPage = null;
            }
            if (nextPage == null || nextPage.isEmpty()) break;
            req.put("page", nextPage);
            sleep(paginationDelay);
        }
        JsonNode resultsOut = merged.size() > 0 ? merged : (last != null ? last.results() : null);
        return new NewsdataResponse(
                "success",
                total,
                resultsOut,
                null,
                includeHeaders && last != null ? last.headers() : null);
    }

    /**
     * Lazy {@link Stream} that yields one {@link NewsdataResponse} per page.
     * Composes with {@code .limit(n)}, {@code .takeWhile(...)}, etc.
     *
     * <p>Only the news and count endpoints page
     * ({@link Constants#PAGEABLE_ENDPOINTS}); any other endpoint throws
     * {@link NewsdataValidationException} before a request is sent.
     */
    public Stream<NewsdataResponse> paginate(Endpoint endpoint, Map<String, Object> params) {
        requirePageable("paginate", endpoint);
        // Validated once, before the first page; later pages only add the cursor.
        Map<String, String> validated = Validator.validateAndEncode(endpoint.key(), params);
        Iterator<NewsdataResponse> it = new Iterator<>() {
            private final Map<String, String> req = new LinkedHashMap<>(validated);
            private NewsdataResponse next;
            private boolean done = false;
            private boolean primed = false;

            @Override
            public boolean hasNext() {
                // Don't short-circuit on `done` first — advance() may have
                // staged the final element before flipping done=true.
                if (!primed && !done) {
                    advance();
                    primed = true;
                }
                return next != null;
            }

            @Override
            public NewsdataResponse next() {
                if (!hasNext()) throw new NoSuchElementException();
                NewsdataResponse out = next;
                next = null;
                primed = false;
                return out;
            }

            private boolean fetched = false;

            private void advance() {
                // Wait between pages, only once the caller asks for the next
                // one: a page is handed over as soon as it arrives.
                if (fetched) sleep(paginationDelay);
                fetched = true;
                NewsdataResponse resp = send(endpoint.key(), req);
                next = resp;
                // A v1 count called without an interval answers with one
                // object; stop after it.
                JsonNode results = resp.results();
                if (results != null && results.isObject()) {
                    done = true;
                    return;
                }
                String nextPage = resp.nextPage();
                if (nextPage == null || nextPage.isEmpty()) {
                    done = true;
                    return;
                }
                req.put("page", nextPage);
            }
        };
        return StreamSupport.stream(
                Spliterators.spliteratorUnknownSize(it, Spliterator.ORDERED),
                false);
    }

    // ---- internals -------------------------------------------------------

    /** Reject an endpoint the paging helpers do not support, before any request. */
    private static void requirePageable(String helper, Endpoint endpoint) {
        if (!Constants.PAGEABLE_ENDPOINTS.contains(endpoint.key())) {
            throw new NewsdataValidationException(
                    helper + " is not supported for the " + endpoint.key() + " endpoint");
        }
    }

    /** Validate {@code params} and send the request. Visible for tests. */
    NewsdataResponse request(String endpoint, Map<String, Object> params) {
        return send(endpoint, Validator.validateAndEncode(endpoint, params));
    }

    /** Send already-validated, encoded parameters, with retries. */
    private NewsdataResponse send(String endpoint, Map<String, String> validated) {
        Map<String, String> encoded = new LinkedHashMap<>(validated);
        encoded.put("apikey", apiKey);
        String path = Constants.ENDPOINT_PATHS.get(endpoint);
        String url = baseUrl + path + "?" + buildQuery(encoded);
        String logUrl = redactApiKey(url);
        String method = Constants.ENDPOINT_METHODS.getOrDefault(endpoint, "GET");

        Exception last = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            log("info", method + " " + logUrl + " (attempt " + attempt + "/" + maxRetries + ")");
            URI uri;
            try {
                uri = URI.create(url);
            } catch (IllegalArgumentException e) {
                // The message quotes the URL, API key included.
                throw new NewsdataValidationException(
                        "invalid request URL: " + redactApiKey(String.valueOf(e.getMessage())), "baseUrl");
            }
            HttpResponse<String> resp;
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(timeout)
                        .header("Accept", "application/json")
                        .method(method, HttpRequest.BodyPublishers.noBody())
                        .build();
                resp = httpClient.send(req, BodyHandlers.ofString());
            } catch (IOException e) {
                last = e;
                // e.g. "java.net.ConnectException": some causes carry no message.
                String cause = redactApiKey(e.toString());
                if (attempt >= maxRetries) {
                    throw new NewsdataNetworkException("network error after " + maxRetries + " attempts: " + cause, e);
                }
                log("warn", "network error: " + cause);
                sleep(backoff(attempt));
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NewsdataNetworkException("interrupted", e);
            }

            int status = resp.statusCode();
            String body = resp.body();
            JsonNode parsed;
            try {
                parsed = body == null || body.isEmpty() ? null : objectMapper.readTree(body);
            } catch (IOException e) {
                if (status >= 500 && attempt < maxRetries) {
                    log("warn", "non-JSON response (status " + status + ")");
                    sleep(backoff(attempt));
                    continue;
                }
                throw new NewsdataApiException(
                        "non-JSON response from API (status " + status + ")", status, body);
            }

            boolean hasResults = parsed != null
                    && !parsed.path("results").isNull() && !parsed.path("results").isMissingNode();
            if (status == 200 && parsed != null && parsed.path("status").asText("").equals("success")
                    && (hasResults || Constants.RESULTS_OPTIONAL.contains(endpoint))) {
                return new NewsdataResponse(
                        "success",
                        totalResultsOf(parsed),
                        parsed.get("results"),
                        nextPageOf(parsed),
                        includeHeaders ? resp.headers() : null);
            }

            String message = errorMessage(parsed, status);

            if (status == 429) {
                int retryAfter = parseRetryAfter(resp.headers().firstValue("retry-after").orElse(null));
                resp.headers().firstValue("x-apikey-limit-remaining").ifPresent(
                        remaining -> log("warn", "X-APIKEY-Limit-Remaining: " + remaining));
                // A 429 covers a burst limit, a rate limit, and exhausted API
                // credits. Only the first two are worth retrying.
                Constants.QuotaExceptionFactory quotaError = quotaExhaustedError(parsed);
                if (quotaError != null) {
                    throw quotaError.create(message, 429, body, retryAfter);
                }
                // A Retry-After longer than retryBackoffMax is left to the caller.
                boolean waitTooLong = retryAfter * 1000L > retryBackoffMax.toMillis();
                if (attempt >= maxRetries || waitTooLong) {
                    throw new NewsdataRateLimitException(message, 429, body, retryAfter);
                }
                // Retry-After is in whole seconds: one second more keeps the retry
                // from arriving just before the limit resets. Without a usable
                // header, the exponential backoff applies.
                boolean hasRetryAfter = retryAfter > 0 || resp.headers().firstValue("retry-after")
                        .map(v -> v.trim().equals("0")).orElse(false);
                Duration wait = hasRetryAfter ? Duration.ofSeconds(retryAfter + 1L) : backoff(attempt);
                log("warn", "429 rate limit (attempt " + attempt + "/" + maxRetries + "); sleeping "
                        + wait.toMillis() + "ms");
                sleep(wait);
                continue;
            }

            if (status >= 500) {
                if (attempt >= maxRetries) {
                    throw new NewsdataServerException(message, status, body);
                }
                log("warn", status + " server error");
                sleep(backoff(attempt));
                continue;
            }

            if (status == 401 || status == 403) {
                throw new NewsdataAuthException(message, status, body);
            }

            // Other 4xx — not retried.
            throw new NewsdataApiException(message, status, body);
        }
        // Defensive — loop returns or throws above.
        throw new NewsdataException("request to " + endpoint + " did not complete (maxRetries=" + maxRetries + ", lastError=" + last + ")");
    }

    /** The base URL, ending with a slash; rejects one that is not an absolute URL. */
    private static String checkedBaseUrl(String baseUrl) {
        String normalized = baseUrl == null ? "" : (baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        try {
            if (!URI.create(normalized).isAbsolute()) {
                throw new IllegalArgumentException("not an absolute URL: " + normalized);
            }
        } catch (IllegalArgumentException e) {
            throw new NewsdataValidationException("invalid baseUrl: " + e.getMessage(), "baseUrl");
        }
        return normalized;
    }

    private Duration backoff(int attempt) {
        long ms = retryBackoff.toMillis() * (long) Math.pow(2, attempt - 1);
        long capped = ms > retryBackoffMax.toMillis() || ms <= 0 ? retryBackoffMax.toMillis() : ms;
        return Duration.ofMillis(capped);
    }

    private void sleep(Duration d) {
        long ms = d.toMillis();
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NewsdataNetworkException("interrupted", e);
        }
    }

    private void log(String level, String message) {
        if (logger != null) logger.accept(level, "[newsdataapi] " + message);
    }

    /**
     * The exception to throw for a 429 whose body says the API credits are
     * exhausted, or {@code null} when the 429 is a transient rate limit worth
     * retrying.
     */
    private static Constants.QuotaExceptionFactory quotaExhaustedError(JsonNode body) {
        if (body == null) return null;
        JsonNode results = body.get("results");
        if (results == null || !results.isObject()) return null;
        JsonNode code = results.get("code");
        if (code == null || !code.isTextual()
                || !Constants.QUOTA_EXHAUSTED_CODES.contains(code.asText())) {
            return null;
        }
        return Constants.QUOTA_EXHAUSTED_ERRORS.get(code.asText());
    }

    /**
     * The result total from either envelope spelling: {@code total_results}
     * (v2) or {@code totalResults} (v1). Package-private so the WebSocket
     * layer decodes its frames the same way.
     */
    static int totalResultsOf(JsonNode parsed) {
        return parsed.hasNonNull("total_results")
                ? parsed.get("total_results").asInt(0)
                : parsed.path("totalResults").asInt(0);
    }

    /**
     * The paging cursor from either envelope spelling: {@code next_page} (v2)
     * or {@code nextPage} (v1).
     */
    static String nextPageOf(JsonNode parsed) {
        if (parsed.hasNonNull("next_page")) {
            return parsed.get("next_page").asText();
        }
        return parsed.hasNonNull("nextPage") ? parsed.get("nextPage").asText() : null;
    }

    private String errorMessage(JsonNode body, int status) {
        if (body != null) {
            JsonNode results = body.get("results");
            if (results != null && results.isObject() && results.hasNonNull("message")) {
                return results.get("message").asText();
            }
            if (body.hasNonNull("message")) return body.get("message").asText();
        }
        return "API request failed with HTTP " + status;
    }

    private static String buildQuery(Map<String, String> params) {
        var parts = new ArrayList<String>(params.size());
        for (var entry : params.entrySet()) {
            parts.add(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return String.join("&", parts);
    }

    private static final Pattern APIKEY_RE =
            Pattern.compile("(apikey=)[^&]*", Pattern.CASE_INSENSITIVE);

    /** Replace the {@code apikey} parameter's value with {@code REDACTED}. */
    public static String redactApiKey(String url) {
        Matcher m = APIKEY_RE.matcher(url);
        return m.replaceAll("$1REDACTED");
    }

    /** Parse a {@code Retry-After} header (integer seconds or HTTP-date) into seconds. */
    static int parseRetryAfter(String value) {
        if (value == null) return 0;
        value = value.trim();
        if (value.isEmpty()) return 0;
        try {
            int seconds = Integer.parseInt(value);
            return Math.max(0, seconds);
        } catch (NumberFormatException ignored) {
            // fall through to date parse
        }
        try {
            var when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            long diff = Duration.between(ZonedDateTime.now(when.getZone()), when).getSeconds();
            return diff < 0 ? 0 : (int) diff;
        } catch (Exception e) {
            return 0;
        }
    }

    // ---- builder ---------------------------------------------------------

    /** Fluent builder for {@link NewsDataApiClient}. */
    public static final class Builder {
        private String apiKey;
        private String baseUrl = Constants.BASE_URL;
        private Duration timeout = Constants.DEFAULT_REQUEST_TIMEOUT;
        private int maxRetries = Constants.DEFAULT_MAX_RETRIES;
        private Duration retryBackoff = Constants.DEFAULT_RETRY_BACKOFF;
        private Duration retryBackoffMax = Constants.DEFAULT_RETRY_BACKOFF_MAX;
        private Duration paginationDelay = Constants.DEFAULT_PAGINATION_DELAY;
        private boolean includeHeaders = false;
        private HttpClient httpClient;
        private BiConsumer<String, String> logger;

        /** Your Newsdata.io API key (required). */
        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }

        /** Override the base URL (e.g. for a staging environment). */
        public Builder baseUrl(String baseUrl) { this.baseUrl = baseUrl; return this; }

        /** Per-request timeout. Default: 30 seconds. */
        public Builder timeout(Duration timeout) { this.timeout = timeout; return this; }

        /** Total attempts (1 = no retry). Default: 5. */
        public Builder maxRetries(int maxRetries) { this.maxRetries = maxRetries; return this; }

        /** Base for exponential backoff. Default: 2s. */
        public Builder retryBackoff(Duration d) { this.retryBackoff = d; return this; }

        /** Cap on any single backoff sleep. Default: 60s. */
        public Builder retryBackoffMax(Duration d) { this.retryBackoffMax = d; return this; }

        /** Delay between pages in {@code scrollAll} / {@code paginate}. Default: 1s. */
        public Builder paginationDelay(Duration d) { this.paginationDelay = d; return this; }

        /** Attach the response headers to each {@link NewsdataResponse}. */
        public Builder includeHeaders(boolean b) { this.includeHeaders = b; return this; }

        /** Inject a custom {@link HttpClient} (proxies, mTLS, etc.). */
        public Builder httpClient(HttpClient client) { this.httpClient = client; return this; }

        /**
         * Receive log lines as {@code (level, message)} pairs. Levels are
         * {@code "info"} / {@code "warn"}. The API key is redacted before
         * logging.
         */
        public Builder logger(BiConsumer<String, String> logger) { this.logger = logger; return this; }

        public NewsDataApiClient build() { return new NewsDataApiClient(this); }
    }
}
