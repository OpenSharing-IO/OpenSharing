package io.opensharing.client.internal;

import com.fasterxml.jackson.databind.JsonNode;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.Page;
import io.opensharing.client.Share;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ShareResponses {
  private ShareResponses() {}

  public static Page<Share> decode(JsonNode data) {
    if (data == null || !data.isObject()) throw invalid();
    String token = string(data, "nextPageToken", false);
    var shares = new ArrayList<Share>();
    JsonNode items = data.get("items");
    if (items != null) {
      if (!items.isArray()) throw invalid();
      for (JsonNode item : items) {
        if (!item.isObject()) throw invalid();
        Map<String, String> properties = null;
        if (item.has("properties")) {
          JsonNode values = item.get("properties");
          if (!values.isObject()) throw invalid();
          properties = new LinkedHashMap<>();
          var entries = values.fields();
          while (entries.hasNext()) {
            var entry = entries.next();
            if (!entry.getValue().isTextual()) throw invalid();
            properties.put(entry.getKey(), entry.getValue().textValue());
          }
        }
        shares.add(
            new Share(
                string(item, "name", true),
                string(item, "id", false),
                string(item, "displayName", false),
                string(item, "comment", false),
                properties));
      }
    }
    return new Page<>(shares, token == null || token.isEmpty() ? null : token);
  }

  private static String string(JsonNode data, String field, boolean required) {
    JsonNode value = data.get(field);
    if (value == null && !required) return null;
    if (value == null || !value.isTextual()) throw invalid();
    return value.textValue();
  }

  private static OpenSharingException invalid() {
    return new OpenSharingException(
        "INVALID_RESPONSE", "Invalid OpenSharing share-list response.", null, 200, null);
  }
}
