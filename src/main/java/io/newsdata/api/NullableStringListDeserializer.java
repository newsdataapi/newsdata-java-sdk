package io.newsdata.api;

import java.io.IOException;
import java.util.List;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;

/**
 * Reads a {@code List<String>} that the API may also send as a single string,
 * like {@link StringListDeserializer}, but leaves an absent or {@code null}
 * field {@code null}.
 *
 * <p>Used by the v1 {@link Article}, whose list fields have always been
 * {@code null} when the API does not send them. The API replaces a field the
 * plan does not include (such as {@code ai_region} outside the Corporate plan)
 * with a "not in your plan" notice string; that becomes a one-element list,
 * which {@link ArticleV2#isPlanNotice(String)} recognises.
 *
 * <p>Package-private: it is an implementation detail of {@link Article}.
 */
final class NullableStringListDeserializer extends JsonDeserializer<List<String>> {

    private static final StringListDeserializer LISTS = new StringListDeserializer();

    @Override
    public List<String> deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        return LISTS.deserialize(parser, context);
    }

    // getNullValue is not overridden: an absent or null field stays null.
}
