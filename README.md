<div align="center">

![Newsdata.io logo](https://raw.githubusercontent.com/newsdataapi/newsdata-java-sdk/main/newsdata-logo.png)

# Newsdata.io Java SDK

[![Maven Central](https://img.shields.io/maven-central/v/io.newsdata/newsdataapi.svg?label=maven&color=blue)](https://central.sonatype.com/artifact/io.newsdata/newsdataapi)
[![CI](https://img.shields.io/github/actions/workflow/status/newsdataapi/newsdata-java-sdk/ci.yml?branch=main&logo=github&label=CI)](https://github.com/newsdataapi/newsdata-java-sdk/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/java-%3E%3D17-007396?logo=openjdk)](https://openjdk.org)
[![License](https://img.shields.io/badge/license-MIT-blue)](./LICENSE)
[![OpenAPI](https://img.shields.io/badge/OpenAPI-3.1-85EA2D)](https://newsdata.io/openapi.json)

</div>

Official Java client (SDK) for the [Newsdata.io](https://newsdata.io) News
API. Wraps every API v2 endpoint (`news`, `market`, `crypto`, `sources`,
`count/news`, `count/market`, `count/crypto`) and the real-time WebSocket
service, plus the v1 endpoints, with client-side parameter validation,
automatic retries with exponential backoff, lazy `Stream`-based pagination,
and a typed exception hierarchy.

Built on Java 17's built-in `java.net.http.HttpClient` — the only runtime
dependency is Jackson for JSON. Thread-safe.

## Installation

### Maven
```xml
<dependency>
    <groupId>io.newsdata</groupId>
    <artifactId>newsdataapi</artifactId>
    <version>0.6.0</version>
</dependency>
```

### Gradle (Kotlin DSL)
```kotlin
implementation("io.newsdata:newsdataapi:0.6.0")
```

### Gradle (Groovy DSL)
```groovy
implementation 'io.newsdata:newsdataapi:0.6.0'
```

## Quickstart

```java
import io.newsdata.api.*;
import java.util.List;

NewsDataApiClient client = NewsDataApiClient.builder()
        .apiKey(System.getenv("NEWSDATA_API_KEY"))
        .build();

NewsdataResponse resp = client.newsV2(Params.of()
        .with("q", "bitcoin")
        .with("country", List.of("us", "gb"))
        .with("language", List.of("en")));

for (ArticleV2 article : resp.articlesV2(client.objectMapper())) {
    System.out.println(article.title() + " - " + article.url());
}
```

## Endpoints

The API has two versions. v2 is the current one; the v1 methods keep working
unchanged.

### v2

| Method | Endpoint | Notes |
|--------|----------|-------|
| `client.newsV2(params)` | `/2/news` | Latest news, or historical with `from_date` / `to_date` |
| `client.marketV2(params)` | `/2/market` | Market / financial news |
| `client.cryptoV2(params)` | `/2/crypto` | Cryptocurrency news |
| `client.sourcesV2(params)` | `/2/sources` | Available sources (single page) |
| `client.countNewsV2(params)` | `/2/count/news` | News counts per time interval |
| `client.countMarketV2(params)` | `/2/count/market` | Market news counts per time interval |
| `client.countCryptoV2(params)` | `/2/count/crypto` | Crypto news counts per time interval |
| `client.websocketRegisterNews(params)` | `/2/websocket/register/news` | Register a real-time news query |
| `client.websocketRegisterMarket(params)` | `/2/websocket/register/market` | Register a real-time market news query (needs market access) |
| `client.websocketRegister(params)` | `/2/websocket/register/news` | Deprecated: use `websocketRegisterNews` (or `websocketRegisterMarket` for market news) |
| `client.websocketFetch()` | `/2/websocket/fetch` | List registered queries |
| `client.websocketDelete(id)` | `/2/websocket/delete` | Delete a registered query |

v2 renames the filter vocabulary to snake_case and folds the four domain
filters into two:

| v1 | v2 |
|----|----|
| `qInTitle`, `qInMeta` | `q_in_title`, `q_in_meta` |
| `excludecountry`, `excludecategory`, `excludelanguage` | `exclude_country`, `exclude_category`, `exclude_language` |
| `domain`, `domainurl`, `excludedomain`, `excludedomainurl` | `source_url`, `exclude_source_url` |
| `prioritydomain` | `source_priority` |
| `full_content` | `content` |
| `removeduplicate`, `excludefield` | `remove_duplicate`, `exclude_field` |

`coin` and `market_id` keep their names.

```java
NewsdataResponse resp = client.newsV2(Params.of()
        .with("q_in_title", "tesla")
        .with("source_url", "bbc.com")
        .with("content", true));
```

`params` is a `Map<String, Object>`. Use the bundled [`Params`](src/main/java/io/newsdata/api/Params.java) helper for fluent construction — `null` values are dropped automatically so you can chain optional fields without `if`-guards. Values may be `String`, `Number`, or `Collection<String>` (sent comma-joined), except that `size` takes an `Integer` or `Long` (or an integer `String` such as `"10"`), `sentiment_score` a finite `Number` (or a decimal `String` such as `"0.5"`), and the boolean flags (see [Client-side validation](#client-side-validation)) a `Boolean`. Parameter names are case-insensitive — `Q_IN_TITLE` and `q_in_title` are equivalent.

The v2 envelope spells its total and cursor `total_results` / `next_page`
where v1 spells them `totalResults` / `nextPage`. The client reads either
when it builds the `NewsdataResponse`, so `totalResults()`, `nextPage()`,
`scrollAll` and `paginate` behave the same whichever version answered. Pass
`Endpoint.NEWS_V2` and friends to the pagination helpers.

There is no `/2/archive` — `newsV2` covers historical news through
`from_date` / `to_date`.

#### v2 articles

v2 renamed and regrouped the article fields, so the v2 endpoints and the
real-time stream decode with `articlesV2(…)` and `ArticleV2`, while the v1
endpoints keep `articles(…)` and `Article`:

```java
NewsdataResponse resp = client.newsV2(Params.of().with("q", "bitcoin"));

for (ArticleV2 a : resp.articlesV2(client.objectMapper())) {
    System.out.println(a.title() + " " + a.url() + " " + a.publishedAt());
    // A group the API did not send is null, so check it before reading it.
    if (a.source() != null) {
        System.out.println(a.source().name() + " " + a.source().priority());
    }
    if (a.media() != null) {
        System.out.println(a.media().imageUrl());
    }
    if (a.ai() != null) {
        System.out.println(a.ai().summary() + " " + a.ai().tag());
        if (a.ai().sentiment() != null) {
            System.out.println(a.ai().sentiment().label());
        }
    }
}
```

| v1 (`Article`) | v2 (`ArticleV2`) |
|----------------|------------------|
| `articleId()` | `id()` |
| `link()` | `url()` |
| `pubDate()` | `publishedAt()` |
| `description()` | `metaDescription()` |
| `keywords()` | `keyword()` |
| `symbol()` | `ticker()` |
| `sourceName()`, `sourceUrl()`, `sourcePriority()`, `sourceIcon()` | `source().name()`, `source().url()`, `source().priority()`, `source().iconUrl()` |
| `imageUrl()`, `videoUrl()` | `media().imageUrl()`, `media().videoUrl()` |
| `sentiment()`, `sentimentStats()` | `ai().sentiment().label()`, `ai().sentiment().score()` |
| `aiTag()`, `aiRegion()`, `aiOrg()` | `ai().tag()`, `ai().region()`, `ai().organization()` |
| `aiSummary()` | `ai().summary()` |
| `fetchedAt()`, `duplicate()`, `coin()`, `marketId()` | `fetchedAt()`, `duplicate()`, `coin()`, `marketId()` |

A group the API did not send (`source`, `media`, `ai`) is `null`; a list field
it did not send is an empty list. `ai().region()` entries are comma-separated
paths from the narrowest place to the widest (`"mumbai,maharashtra,india"`), so
do not split them on commas.

A field your plan does not include arrives as the API's notice string in place
of the data: `ai().region()` and `ai().organization()` outside the Corporate
plan (`"ONLY AVAILABLE IN CORPORATE PLANS"`), and `ai().summary()` and
`content()` on plans without them (`"ONLY AVAILABLE IN PAID PLANS"`). Decoding
tolerates it — a list field holds the single notice — and
`ArticleV2.isPlanNotice(value)` tells it apart from real data.

If the results cannot be decoded at all, `articlesV2()` throws a
`NewsdataException` carrying the decoding error rather than returning an empty
list (`articles()` does the same for v1).

### v1

| Method | Endpoint | Notes |
|--------|----------|-------|
| `client.latest(params)` | `/1/latest` | Latest news |
| `client.archive(params)` | `/1/archive` | Historical news |
| `client.sources(params)` | `/1/sources` | Available sources (single page) |
| `client.crypto(params)` | `/1/crypto` | Cryptocurrency news |
| `client.market(params)` | `/1/market` | Market / financial news |
| `client.count(params)` | `/1/count` | News counts: one total, or one per time interval with `interval` (requires `from_date`, `to_date`) |
| `client.cryptoCount(params)` | `/1/crypto/count` | Crypto news counts: one total, or one per time interval with `interval` (requires `from_date`, `to_date`) |
| `client.marketCount(params)` | `/1/market/count` | Market news counts: one total, or one per time interval with `interval` (requires `from_date`, `to_date`) |

The real-time service is v2 only — there are no v1 WebSocket methods.

v1 articles decode with `resp.articles(client.objectMapper())` into `Article`;
its Javadoc covers the v1 field layout and how plan notices arrive.

## Pagination

Two helpers, for the news and count endpoints only
(`Constants.PAGEABLE_ENDPOINTS`). Any other `Endpoint` — `SOURCES`,
`SOURCES_V2` or a `WEBSOCKET_*` identifier — throws
`NewsdataValidationException` before any request, with a message such as
`scrollAll is not supported for the sources_v2 endpoint`:

```java
// 1) scrollAll: follow next_page and return one merged response.
NewsdataResponse all = client.scrollAll(
        Endpoint.NEWS_V2,
        Params.of().with("q", "news"),
        200); // maxResults; 0 = no cap, negative is rejected

// 2) paginate: lazy Stream<NewsdataResponse>, one page at a time.
//    Composes with .limit, .takeWhile, .filter, etc.
client.paginate(Endpoint.NEWS_V2, Params.of().with("q", "news"))
        .limit(5)
        .forEach(page -> process(page.articlesV2(client.objectMapper())));
```

## Raw query

```java
client.newsV2(Params.of().with("rawQuery", "q=bitcoin&country=us&language=en"));
```

`rawQuery` is mutually exclusive with every other parameter and is parsed and validated against the endpoint's allowed keys before the request leaves; for the v1 count endpoints it must also carry `from_date` and `to_date`. It works with `scrollAll`, `paginate`, `websocketRegisterNews` and `websocketRegisterMarket` too: parameters are validated once (each register method against its own keys), and the page cursor is added afterwards.

## Client-side validation

A `NewsdataValidationException` is thrown — before any HTTP request — when:

- a parameter is not accepted by that endpoint;
- mutually-exclusive parameters are set together — `q`/`q_in_title`/`q_in_meta`, `country`/`exclude_country`, `category`/`exclude_category`, `language`/`exclude_language`, `source_url`/`exclude_source_url` (the v1 names are grouped the same way, with `domain`/`domainurl`/`excludedomain`/`excludedomainurl` as one group);
- `size` is outside 1–50;
- `sentiment_score` is set without `sentiment`, or is not a finite number (`NaN` and infinity are rejected);
- a v1 count method (`count`, `cryptoCount`, `marketCount`) is missing `from_date` or `to_date`; on the v2 count methods both are optional.

Booleans for `content`, `image`, `video` and `remove_duplicate` (v1: `full_content`, `removeduplicate`) are coerced to `"1"`/`"0"`.

## Real-time news (WebSocket)

The real-time service is part of API v2. Register a query first — the returned
`registration_id` identifies it from then on:

```java
NewsdataResponse registered = client.websocketRegisterNews(
        Params.of().with("q", "bitcoin").with("language", "en"));
String registrationId = registered.results().path("registration_id").asText();
```

`websocketRegisterNews` takes the same filter names as `newsV2` (`q`,
`q_in_title`, `country`, `exclude_country`, `source_url`, `content`,
`exclude_field`, `timezone`, …) — the date, paging and sorting filters, `id`
and `url` don't apply to a standing query.

For financial-market news, `websocketRegisterMarket` takes the filter names of
`marketV2` the same way — `market_id` included (listing ids such as
`aapl-us-vy`); `category`, `exclude_category` and `region` are not accepted and
throw `NewsdataValidationException` before any request. It needs market access
on your plan; without it the server answers 403, which throws
`NewsdataAuthException`:

```java
NewsdataResponse market = client.websocketRegisterMarket(
        Params.of().with("market_id", List.of("aapl-us-vy", "msft-us-vy")));
```

The original `websocketRegister` still registers a news query exactly as
`websocketRegisterNews` does, but it is deprecated
(`@Deprecated(forRemoval = true)`, so the compiler warns at every call) and
will be removed in a future release.

Registering an identical query twice throws `NewsdataApiException` with status
409; the existing id is in its response body.

`websocketFetch()` lists every registered query: `results()` is an array with
one entry per query, carrying its `registration_id`, its `stream_type` (`news`
or `market`), the filters it was registered with (`query`), how many devices are
streaming it now (`active_clients`) and when one last connected (`last_used`,
UTC).
`websocketDelete(id)` removes one. Once every registration the plan allows is
in use, registering another throws a 429 `NewsdataRateLimitException` carrying
the code `RegistrationLimitExceeded`; it is not retried, since only deleting a
registration frees a slot.

Then stream. Each response carries `status`, `total_results` and `results` —
read through `status()`, `totalResults()` and `results()` — and its articles
use the v2 layout, so decode them with `articlesV2(…)`. A market registration
streams articles in the `marketV2` layout: read `marketId()` and `ticker()`;
`category()` and `ai().region()` are empty. The handler returns
`true` to keep streaming and `false` to stop:

```java
try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client)) {
    ws.stream(registrationId, response -> {
        for (ArticleV2 a : response.articlesV2(client.objectMapper())) {
            String source = a.source() != null && a.source().name() != null
                    ? a.source().name() : "unknown source";
            System.out.println(a.title() + " - " + a.url() + " (" + source + ")");
        }
        return true;
    });
}
```

`stream` blocks until the handler returns `false`, the instance is closed, or
the calling thread is interrupted. Closing from another thread — including via
try-with-resources — ends an in-flight stream.

A complete example that registers a demo query and streams until Ctrl-C is `webSocketStream()` in [`ExampleUsage.java`](src/test/java/io/newsdata/api/ExampleUsage.java); set `NEWSDATA_WS_TYPE=market` for a market query instead.

Transient drops (network errors, server restarts, abnormal closes) are
reconnected automatically with a capped exponential backoff. Build with
`.reconnect(false)` to stop on the first disconnect instead. A permanent
rejection — bad API key or unknown
`registration_id`, missing market access (for a market registration),
exhausted API credits, or too many simultaneous devices — throws
`NewsdataWebSocketAuthException` and is **not** retried.

When it refuses a connection, the server accepts the handshake, sends one error
response — `{"status":"error","results":{"message":"…","code":"…"}}` — and
closes. That response never reaches your handler: it becomes the exception,
whose message is the server's explanation, `errorCode()` its code and
`responseBody()` the raw response. Close code **1008** is permanent; its reason
is the bare code: `Unauthorized` or `InvalidRequest` (bad key, unknown
`registration_id`, or no market access for a market registration),
`ApiLimitExceeded` or `ApiKeyLimitExceeded` (credits used
up), `DeviceLimitExceeded` (more than 5 devices on one `registration_id`).
Every other close code — `1011` (server error) and `1013` (the client read too
slowly) included — is transient and reconnects; with `.reconnect(false)` it
throws `NewsdataWebSocketException` carrying the server's message.

A quiet stream is not a failure: news can be minutes apart. When nothing
arrives for `pingInterval` (default 20 s) the client sends a ping, and only
when nothing comes back within `pingTimeout` (default 20 s) is the connection
treated as dead and reconnected.

**Each delivered article consumes 1 API credit per connected device.**

Catch it like any other client error:

```java
try (NewsDataApiWebSocket ws = new NewsDataApiWebSocket(client)) {
    ws.stream(registrationId, response -> true);
} catch (NewsdataWebSocketAuthException e) {
    System.err.println("rejected (" + e.errorCode() + "): " + e.getMessage());
} catch (NewsdataWebSocketException e) {
    System.err.println("stream error: " + e.getMessage());
}
```

All connection options go through the builder:

```java
NewsDataApiWebSocket ws = NewsDataApiWebSocket.builder(client)
        // Production default; change it only for a staging or self-hosted server.
        .baseUrl("wss://ws.newsdata.io/ws/event")
        .reconnect(true)                            // default true
        .reconnectDelay(Duration.ofSeconds(1))      // first delay; doubles each retry
        .reconnectDelayMax(Duration.ofSeconds(30))  // cap on the delay
        .handshakeTimeout(Duration.ofSeconds(10))   // opening handshake bound
        .pingInterval(Duration.ofSeconds(20))       // silence before a keepalive ping; ZERO = off
        .pingTimeout(Duration.ofSeconds(20))        // wait for a reply before reconnecting
        .headers(Map.of("X-Trace", "abc"))          // extra handshake headers
        .build();
```

## Error handling

All SDK exceptions extend `RuntimeException`, so they don't pollute method signatures with `throws` clauses. Catch by type to react to specific failures:

```java
import io.newsdata.api.exception.*;

try {
    client.newsV2(Params.of().with("q", "news"));
} catch (NewsdataValidationException e) {
    // bad parameter — e.param()
} catch (NewsdataAuthException e) {
    // 401 / 403
} catch (NewsdataRateLimitException e) {
    // 429 — e.retryAfter() (seconds)
} catch (NewsdataServerException e) {
    // 5xx
} catch (NewsdataApiException e) {
    // other API errors — e.statusCode(), e.responseBody()
} catch (NewsdataNetworkException e) {
    // I/O, timeout, interrupted — e.getCause()
}
```

Hierarchy:

```
NewsdataException (extends RuntimeException)
├── NewsdataValidationException             (.param())
├── NewsdataApiException                    (.statusCode(), .responseBody())
│   ├── NewsdataAuthException               (401 / 403)
│   ├── NewsdataRateLimitException          (429; .retryAfter())
│   │   ├── NewsdataApiLimitExceededException     (account credits gone)
│   │   └── NewsdataApiKeyLimitExceededException  (this key's cap gone)
│   │   (RegistrationLimitExceeded stays on NewsdataRateLimitException —
│   │    real-time registration slots, not credits)
│   └── NewsdataServerException             (5xx)
├── NewsdataNetworkException                (.getCause())
└── NewsdataWebSocketException              (real-time stream)
    └── NewsdataWebSocketAuthException      (policy-violation close 1008)
```

## Configuration

```java
NewsDataApiClient client = NewsDataApiClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofSeconds(30))               // per-request
        .maxRetries(5)                                 // 1 = no retry
        .retryBackoff(Duration.ofSeconds(2))           // base, exponential
        .retryBackoffMax(Duration.ofSeconds(60))       // cap on a single sleep
        .paginationDelay(Duration.ofSeconds(1))
        .baseUrl("https://staging.example/api")        // root, no version
        .includeHeaders(true)                          // attach response headers
        .httpClient(myCustomHttpClient)                // proxies, mTLS, etc.
        .logger((level, msg) -> System.out.println(level + ": " + msg))
        .build();
```

`baseUrl` is the API root **without** a version segment; the default is `https://newsdata.io/api/` and the client adds `2/…` or `1/…` itself. Before 0.3.0 it included the version (`https://newsdata.io/api/1/`), so drop the trailing `1/` if you override it.

Retries cover network errors, HTTP 429, and 5xx. A 429 waits for its `Retry-After` (integer seconds or HTTP-date) plus one second; without the header, backoff is exponential. When `Retry-After` is longer than `retryBackoffMax`, the call throws `NewsdataRateLimitException` at once with `retryAfter()` set, leaving the wait to you. Auth (401/403) and other 4xx errors are never retried. The API key is redacted from URLs passed to the logger and from error messages; a `baseUrl` that is not a valid absolute URL is rejected by `build()`.

A 429 that waiting cannot fix is never retried: `NewsdataApiLimitExceededException` means the account's whole credit pool is exhausted, `NewsdataApiKeyLimitExceededException` means this one key hit its own cap while the account may still have credits, and both extend `NewsdataRateLimitException`, so an existing `catch` on that type keeps working. `RegistrationLimitExceeded` is also never retried, but keeps the plain `NewsdataRateLimitException` — it is about real-time registration slots, not credits, and is fixed by deleting a registration.

## Concurrency

`NewsDataApiClient` is thread-safe — share one instance across your application. The underlying `HttpClient` reuses connections.

## Development

```bash
mvn -B verify       # compile + run the unit suite (no API key needed)
mvn -B test         # tests only
```

The suite covers parameter validation, retries and quota errors, pagination, the v1 and v2 endpoints, article decoding and the WebSocket client. It uses Java's built-in `com.sun.net.httpserver.HttpServer` as a local mock — no WireMock, no network, no external test dep.

## Releasing to Maven Central

Releases are automated via `.github/workflows/publish.yml` — push a `v`-prefixed tag whose number matches `pom.xml`'s `<version>` and the workflow signs, uploads, and publishes.

```bash
# bump <version> in pom.xml to X.Y.Z first
git commit -am "Bump to X.Y.Z"
git tag -a vX.Y.Z -m "vX.Y.Z"
git push origin main vX.Y.Z          # tag push fires publish.yml
```

### One-time setup before the first release

Wiring up Maven Central takes some one-time work: it predates OIDC trusted publishing and requires GPG-signed artifacts. The good news: you do this once.

#### 1. Register the `io.newsdata` namespace

- Sign up at <https://central.sonatype.com/>.
- Account → **Add Namespace** → enter `io.newsdata`.
- Verify by adding the displayed TXT record to `newsdata.io`'s DNS. Propagation typically takes minutes; longer for stubborn DNS providers.

#### 2. Create a user token (for the publish workflow)

On <https://central.sonatype.com/account> → **Generate User Token** → copy the **token name** and **token password** (you can't see them again).

#### 3. Generate a GPG key

```bash
gpg --gen-key                                            # interactive; default RSA 3072 is fine
gpg --list-secret-keys --keyid-format LONG               # note the key ID (after sec   rsa3072/)
gpg --keyserver keys.openpgp.org --send-keys <KEY_ID>    # upload public key
gpg --export-secret-keys --armor <KEY_ID> > private.key  # this file goes into GitHub
```

#### 4. Store secrets on GitHub

Repo Settings → **Secrets and variables** → **Actions** → **New repository secret**:

| Secret name | Value |
|---|---|
| `MAVEN_USERNAME` | the user-token *name* from step 2 |
| `MAVEN_PASSWORD` | the user-token *password* from step 2 |
| `GPG_PRIVATE_KEY` | the full contents of `private.key` from step 3 (including `-----BEGIN PGP PRIVATE KEY BLOCK-----` lines) |
| `GPG_PASSPHRASE` | the passphrase you set in step 3 |

Then delete `private.key` from your machine.

#### 5. First publish

Push a tag (`git push origin vX.Y.Z`, where `X.Y.Z` is `pom.xml`'s `<version>`). The workflow:

1. Verifies the tag matches `<version>` in `pom.xml`.
2. Runs `mvn verify` (all tests).
3. Runs `mvn -Prelease deploy` — signs every artifact (jar, sources, javadoc, pom) with your GPG key and uploads via the `central-publishing-maven-plugin`.
4. With `autoPublish=true` set in the release profile, the deployment is released directly. (For a manual approval gate, set `autoPublish=false` and approve on <https://central.sonatype.com/publishing>.)

Artifacts appear on Maven Central indexes within ~10–30 minutes after a successful workflow run, then in the public search within 1–4 hours.

### Why no OIDC trusted publishing (yet)?

The Sonatype Central Portal documents only user-token authentication for publishing; it offers no tokenless GitHub Actions publishing via OIDC. Until it does, the user-token + GPG-signing flow above is the supported path.

## Related libraries

Official Newsdata.io clients across languages and runtimes:

- **Python** — [newsdataapi/python-client](https://github.com/newsdataapi/python-client) ([PyPI](https://pypi.org/project/newsdataapi/))
- **Node.js** — [newsdataapi/newsdata-nodejs-client](https://github.com/newsdataapi/newsdata-nodejs-client) ([npm](https://www.npmjs.com/package/newsdata-nodejs-client))
- **React (hooks)** — [newsdataapi/newsdata-reactjs-client](https://github.com/newsdataapi/newsdata-reactjs-client) ([npm](https://www.npmjs.com/package/newsdataapi))
- **PHP** — [newsdataapi/php-client](https://github.com/newsdataapi/php-client) ([Packagist](https://packagist.org/packages/newsdataio/newsdataapi))
- **.NET** — [newsdataapi/newsdata-dotnet-sdk](https://github.com/newsdataapi/newsdata-dotnet-sdk) ([NuGet](https://www.nuget.org/packages/Newsdata.Api/))
- **Go** — [newsdataapi/newsdata-go-client](https://github.com/newsdataapi/newsdata-go-client) ([pkg.go.dev](https://pkg.go.dev/github.com/newsdataapi/newsdata-go-client))
- **Dart / Flutter** — [newsdataapi/newsdata-flutter-client](https://github.com/newsdataapi/newsdata-flutter-client) ([pub.dev](https://pub.dev/packages/newsdataapi))
- **MCP Server (AI assistants)** — [newsdataapi/newsdata.io-mcp](https://github.com/newsdataapi/newsdata.io-mcp) ([PyPI](https://pypi.org/project/newsdata-mcp/))

Also see [free news datasets](https://github.com/newsdataapi/newsdata.io-free-datasets) for ML / NLP work.

## License

[MIT](./LICENSE)
