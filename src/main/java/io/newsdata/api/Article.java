package io.newsdata.api;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/**
 * One news article from API v1 of the Newsdata.io API.
 *
 * <p>v2 renamed and regrouped these fields; see {@link ArticleV2}.
 *
 * <p>This is a Java 17 record. Field accessors are component names without
 * the {@code get} prefix — e.g. {@code article.title()}, not
 * {@code article.getTitle()}.
 *
 * <p>JSON keys use the API's snake_case; component names are camelCase.
 *
 * <p>The crypto endpoint fills {@code coin}; the market endpoint fills
 * {@code symbol} and {@code marketId}.
 *
 * <p>The API sends a plain notice string in place of a field the plan does
 * not include: {@code ai_region} and {@code ai_org} outside the Corporate
 * plan, {@code ai_summary} and {@code content} on plans without them. A list
 * field then holds that one notice (see
 * {@link ArticleV2#isPlanNotice(String)}). A field the API does not send (or
 * sends as {@code null}) is {@code null}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Article(
        @JsonProperty("article_id") String articleId,
        @JsonProperty("title") String title,
        @JsonProperty("link") String link,
        @JsonProperty("description") String description,
        @JsonProperty("content") String content,
        @JsonProperty("keywords") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> keywords,
        @JsonProperty("creator") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> creator,
        @JsonProperty("video_url") String videoUrl,
        @JsonProperty("image_url") String imageUrl,
        @JsonProperty("pubDate") String pubDate,
        @JsonProperty("pubDateTZ") String pubDateTZ,
        @JsonProperty("source_id") String sourceId,
        @JsonProperty("source_priority") Integer sourcePriority,
        @JsonProperty("source_url") String sourceUrl,
        @JsonProperty("source_icon") String sourceIcon,
        @JsonProperty("source_name") String sourceName,
        @JsonProperty("language") String language,
        @JsonProperty("country") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> country,
        @JsonProperty("category") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> category,
        @JsonProperty("ai_tag") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> aiTag,
        @JsonProperty("ai_region") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> aiRegion,
        @JsonProperty("ai_org") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> aiOrg,
        @JsonProperty("sentiment") String sentiment,
        @JsonProperty("sentiment_stats") @JsonDeserialize(using = LenientMapDeserializer.class)
        Map<String, Object> sentimentStats,
        @JsonProperty("datatype") String dataType,
        @JsonProperty("symbol") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> symbol,
        @JsonProperty("market_id") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> marketId,
        @JsonProperty("fetched_at") String fetchedAt,
        @JsonProperty("ai_summary") String aiSummary,
        @JsonProperty("duplicate") Boolean duplicate,
        @JsonProperty("coin") @JsonDeserialize(using = NullableStringListDeserializer.class) List<String> coin
) {
    /**
     * The constructor from before {@code fetchedAt}, {@code aiSummary},
     * {@code duplicate} and {@code coin} were added; those four are
     * {@code null}. Kept so code that builds articles by hand still compiles.
     */
    public Article(String articleId, String title, String link, String description, String content,
            List<String> keywords, List<String> creator, String videoUrl, String imageUrl,
            String pubDate, String pubDateTZ, String sourceId, Integer sourcePriority, String sourceUrl,
            String sourceIcon, String sourceName, String language, List<String> country,
            List<String> category, List<String> aiTag, List<String> aiRegion, List<String> aiOrg,
            String sentiment, Map<String, Object> sentimentStats, String dataType, List<String> symbol,
            List<String> marketId) {
        this(articleId, title, link, description, content, keywords, creator, videoUrl, imageUrl,
                pubDate, pubDateTZ, sourceId, sourcePriority, sourceUrl, sourceIcon, sourceName,
                language, country, category, aiTag, aiRegion, aiOrg, sentiment, sentimentStats,
                dataType, symbol, marketId, null, null, null, null);
    }
}
