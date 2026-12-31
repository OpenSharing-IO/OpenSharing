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
import io.opensharing.client.Schema;
import io.opensharing.client.Share;
import java.io.IOException;
import java.util.List;
import java.util.Map;

public final class DiscoveryResponses {
  private static final ObjectReader SHARE;
  private static final ObjectReader SHARES;
  private static final ObjectReader SCHEMAS;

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
            .addMixIn(Schema.class, SchemaMixin.class)
            .build();
    SHARE = mapper.readerFor(Share.class);
    SHARES =
        mapper.readerFor(mapper.getTypeFactory().constructParametricType(Page.class, Share.class));
    SCHEMAS =
        mapper.readerFor(mapper.getTypeFactory().constructParametricType(Page.class, Schema.class));
  }

  private DiscoveryResponses() {}

  public static Share share(JsonNode data) {
    return read(SHARE, data == null ? null : data.get("share"));
  }

  public static Page<Share> shares(JsonNode data) {
    return page(SHARES, data);
  }

  public static Page<Schema> schemas(JsonNode data) {
    return page(SCHEMAS, data);
  }

  private static <T> Page<T> page(ObjectReader reader, JsonNode data) {
    Page<T> page = read(reader, data);
    return "".equals(page.nextPageToken()) ? new Page<>(page.items(), null) : page;
  }

  private static <T> T read(ObjectReader reader, JsonNode data) {
    if (data == null || !data.isObject()) throw invalid();
    try {
      return reader.readValue(data);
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

  private abstract static class SchemaMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String name();

    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String share();
  }

  private static OpenSharingException invalid() {
    return new OpenSharingException(
        "INVALID_RESPONSE", "Invalid OpenSharing discovery response.", null, 200, null);
  }
}
