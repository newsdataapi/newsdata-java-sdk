package io.newsdata.api;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * Reads a JSON object as a {@code Map}, and anything else as {@code null}.
 *
 * <p>If the API sends a plain "not in your plan" notice string in place of an
 * object field such as {@code sentiment_stats}, plain map deserialization
 * fails on that and loses the whole page; this reads the notice as "no data"
 * instead.
 *
 * <p>Package-private: it is an implementation detail of {@link Article}.
 */
final class LenientMapDeserializer extends JsonDeserializer<Map<String, Object>> {

    @Override
    public Map<String, Object> deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        JsonNode node = parser.readValueAsTree();
        if (node == null || !node.isObject()) return null;
        return context.readTreeAsValue(node,
                context.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
    }
}
