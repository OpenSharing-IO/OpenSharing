package io.opensharing.client.internal;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.OpenSharingException;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

public final class ProfileLoader {
  private static final ObjectMapper JSON =
      new ObjectMapper(
              JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final Pattern TIMESTAMP =
      Pattern.compile(
          "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
              + "(?:\\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})");

  private ProfileLoader() {}

  public static Profile load(Path path) {
    byte[] raw;
    try {
      raw = Files.readAllBytes(path);
    } catch (IOException e) {
      throw new OpenSharingException("FILE_READ", "Cannot read profile file: " + path + ".");
    }
    JsonNode data;
    try {
      String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
      data = JSON.readTree(text);
    } catch (CharacterCodingException e) {
      throw new OpenSharingException("INVALID_JSON", "Profile file is not valid UTF-8 JSON.");
    } catch (IOException e) {
      String message =
          e.getMessage() != null && e.getMessage().startsWith("Duplicate field")
              ? "Profile file contains duplicate JSON keys."
              : "Profile file is not valid UTF-8 JSON.";
      throw new OpenSharingException("INVALID_JSON", message);
    }
    if (data == null || !data.isObject()) {
      throw new OpenSharingException("INVALID_PROFILE", "Profile must be a JSON object.");
    }
    JsonNode version = field(data, "shareCredentialsVersion", true, false);
    if (!version.isIntegralNumber()) {
      throw invalid(
          "shareCredentialsVersion", "Invalid type for profile field: shareCredentialsVersion.");
    }
    if (!version.bigIntegerValue().equals(java.math.BigInteger.ONE)) {
      String message = "Unsupported profile version: " + version + ". Supported versions: [1].";
      if (version.bigIntegerValue().signum() > 0) message += " Upgrade the client.";
      throw new OpenSharingException(
          "UNSUPPORTED_PROFILE_VERSION", message, "shareCredentialsVersion", null, null);
    }
    String endpoint = url(field(data, "endpoint", true, true).textValue(), "endpoint");
    String token = field(data, "bearerToken", true, true).textValue();
    JsonNode expiration = field(data, "expirationTime", false, true);
    Instant instant = expiration == null ? null : expiration(expiration.textValue());
    JsonNode iceberg = field(data, "icebergEndpoint", false, true);
    String icebergEndpoint = iceberg == null ? null : url(iceberg.textValue(), "icebergEndpoint");
    if (icebergEndpoint != null && !icebergEndpoint.equals(endpoint + "/iceberg")) {
      throw invalid("icebergEndpoint", "icebergEndpoint must equal endpoint + '/iceberg'.");
    }
    return new Profile(1, endpoint, token, instant, icebergEndpoint);
  }

  private static JsonNode field(JsonNode data, String name, boolean required, boolean string) {
    JsonNode value = data.get(name);
    if (value == null) {
      if (required) throw invalid(name, "Missing required profile field: " + name + ".");
      return null;
    }
    if (value.isNull()) {
      if (required) throw invalid(name, "Required profile field must not be null: " + name + ".");
      return null;
    }
    if (string && !value.isTextual()) {
      throw invalid(name, "Invalid type for profile field: " + name + ".");
    }
    if (required && string && value.textValue().isEmpty()) {
      throw invalid(name, "Profile field must not be empty: " + name + ".");
    }
    return value;
  }

  private static String url(String value, String field) {
    try {
      URI uri = new URI(value);
      if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          || uri.getHost() == null
          || uri.getRawUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null
          || uri.getPort() > 65535) {
        throw invalid(field, "Invalid URL for profile field: " + field + ".");
      }
      return value.replaceFirst("/+$", "");
    } catch (URISyntaxException e) {
      throw invalid(field, "Invalid URL for profile field: " + field + ".");
    }
  }

  private static Instant expiration(String value) {
    try {
      if (!TIMESTAMP.matcher(value).matches()) throw new DateTimeException("shape");
      boolean utc = value.endsWith("Z");
      LocalDateTime local = LocalDateTime.parse(value.substring(0, value.length() - (utc ? 1 : 6)));
      if (local.getYear() < 1) throw new DateTimeException("year");
      int offset = 0;
      if (!utc) {
        String suffix = value.substring(value.length() - 6);
        int hours = Integer.parseInt(suffix.substring(1, 3));
        int minutes = Integer.parseInt(suffix.substring(4, 6));
        if (hours > 23 || minutes > 59) throw new DateTimeException("offset");
        offset = (hours * 60 + minutes) * 60 * (suffix.charAt(0) == '-' ? -1 : 1);
      }
      Instant result = local.toInstant(ZoneOffset.UTC).minusSeconds(offset);
      int year = result.atOffset(ZoneOffset.UTC).getYear();
      if (year < 1 || year > 9999) throw new DateTimeException("year");
      return result;
    } catch (DateTimeException e) {
      throw invalid("expirationTime", "Invalid expirationTime timestamp.");
    }
  }

  private static OpenSharingException invalid(String field, String message) {
    return new OpenSharingException("INVALID_PROFILE", message, field, null, null);
  }
}
