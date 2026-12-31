package io.opensharing.client.internal;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.Page;
import io.opensharing.client.Share;
import java.io.IOException;
import java.util.List;
import java.util.Map;

public final class ShareResponses {
  private static final ObjectReader READER;

  static {
    var mapper =
        JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .withCoercionConfig(
                LogicalType.Textual,
                config ->
                    config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .addMixIn(Page.class, PageMixin.class)
            .addMixIn(Share.class, ShareMixin.class)
            .build();
    READER =
        mapper.readerFor(mapper.getTypeFactory().constructParametricType(Page.class, Share.class));
  }

  private ShareResponses() {}

  public static Page<Share> decode(JsonNode data) {
    if (data == null || data.isNull()) throw invalid();
    try {
      Page<Share> page = READER.readValue(data);
      return "".equals(page.nextPageToken()) ? new Page<>(page.items(), null) : page;
    } catch (IOException e) {
      throw invalid();
    }
  }

  private abstract static class PageMixin {
    @JsonSetter(nulls = Nulls.AS_EMPTY, contentNulls = Nulls.FAIL)
    abstract List<?> items();
  }

  private abstract static class ShareMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String name();

    @JsonSetter(contentNulls = Nulls.FAIL)
    abstract Map<String, String> properties();
  }

  private static OpenSharingException invalid() {
    return new OpenSharingException(
        "INVALID_RESPONSE", "Invalid OpenSharing share-list response.", null, 200, null);
  }
}
