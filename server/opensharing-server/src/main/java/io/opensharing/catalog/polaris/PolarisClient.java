package io.opensharing.catalog.polaris;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.catalog.polaris.PolarisStorageCredentials.Vended;
import io.opensharing.exception.CatalogException;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeSet;

/**
 * The calls the connector makes to Polaris's REST APIs, each with the token its caller passes. A
 * call Polaris answers with an error throws {@link PolarisException} with Polaris's status, which
 * the connector maps by whose token the call carried.
 */
final class PolarisClient {

  static final String CATALOG_API = "/api/catalog/v1";
  static final String MANAGEMENT_API = "/api/management/v1";
  static final String TOKEN_PATH = CATALOG_API + "/oauth/tokens";

  private static final String REALM_HEADER = "Polaris-Realm";
  private static final String ACCESS_DELEGATION = "X-Iceberg-Access-Delegation";
  private static final String VENDED_CREDENTIALS = "vended-credentials";
  private static final String TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
  private static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final ObjectMapper JSON = new ObjectMapper();

  private final HttpClient http;
  private final String uri;
  private final String realm;

  /**
   * @param uri Polaris's address, such as {@code https://polaris.example.com}, without a query or
   *     fragment
   * @param realm the realm, sent in the {@code Polaris-Realm} header; null for Polaris's default
   * @throws IllegalArgumentException when either can't be sent, so the server fails to start
   *     rather than failing each request
   */
  PolarisClient(URI uri, String realm) {
    // Neither message echoes the URI: a query or user info can hold a secret.
    if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
      throw new IllegalArgumentException("Polaris's URI must not have a query or fragment");
    }
    String scheme = uri.getScheme();
    if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
        || uri.getHost() == null
        || uri.getRawUserInfo() != null) {
      throw new IllegalArgumentException(
          "Polaris's URI must be an absolute http or https URL with a host and no user info");
    }
    if (realm != null && !realm.isBlank() && !realm.matches("[\\x21-\\x7E]+")) {
      throw new IllegalArgumentException("Polaris's realm must be printable ASCII without spaces");
    }
    // A redirect would carry the caller's token to wherever it points.
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    this.uri = uri.toString().replaceAll("/+$", "");
    this.realm = realm == null || realm.isBlank() ? null : realm;
  }

  /** A token for the principal {@code clientId}, with the client credentials grant. */
  AccessToken clientCredentials(String clientId, String clientSecret, String scope) {
    HttpResponse<String> response =
        send(
            tokenRequest(
                    form(
                        "grant_type", "client_credentials",
                        "client_id", clientId,
                        "client_secret", clientSecret,
                        "scope", scope))
                .build(),
            "POST " + TOKEN_PATH);
    return accessToken(requireOk(response, "POST " + TOKEN_PATH));
  }

  /**
   * {@code token} exchanged for one scoped to {@code scope}. Polaris refuses a scope the token
   * doesn't cover with a 400 {@code invalid_scope}, and a token it no longer accepts for exchange
   * with a 400 or 401.
   */
  String exchange(String token, String scope) {
    HttpResponse<String> response =
        send(
            // Polaris answers an exchange only with an Authorization header, which an Iceberg
            // client sends with the token it holds.
            tokenRequest(
                    form(
                        "grant_type", TOKEN_EXCHANGE,
                        "subject_token", token,
                        "subject_token_type", ACCESS_TOKEN_TYPE,
                        "scope", scope))
                .header("Authorization", "Bearer " + token)
                .build(),
            "POST " + TOKEN_PATH);
    return accessToken(requireOk(response, "POST " + TOKEN_PATH)).value();
  }

  /**
   * The table, as Polaris's loadTable returns it to {@code token}. With {@code vendedCredentials},
   * Polaris also vends credentials to read the table's files; with {@code referencedSnapshotsOnly},
   * its metadata lists only the snapshots a branch or tag refers to.
   */
  LoadedTable loadTable(
      PolarisTableName table,
      String token,
      boolean vendedCredentials,
      boolean referencedSnapshotsOnly) {
    String path = CATALOG_API + table.path() + (referencedSnapshotsOnly ? "?snapshots=refs" : "");
    HttpRequest.Builder request = request(path, token).GET();
    if (vendedCredentials) {
      request.header(ACCESS_DELEGATION, VENDED_CREDENTIALS);
    }
    JsonNode body = json(requireOk(send(request.build(), "GET " + path), "GET " + path));
    if (!(body.get("metadata") instanceof ObjectNode metadata)) {
      throw new CatalogException("Polaris answered GET " + path + " without the table's metadata");
    }
    return new LoadedTable(
        text(body, "metadata-location"),
        metadata,
        strings(body.get("config")),
        vended(body.get("storage-credentials"), "GET " + path));
  }

  /** Polaris's answer to {@code GET path} with {@code token}, whatever its status. */
  Answer get(String path, String token) {
    HttpResponse<String> response = send(request(path, token).GET().build(), "GET " + path);
    int status = response.statusCode();
    String name = status / 100 == 2 ? errorBody(response).path("name").asText(null) : null;
    return new Answer(status, errorType(response), name);
  }

  /**
   * A token Polaris issued.
   *
   * @param expiresIn how long it lasts, or null when Polaris didn't say, or said something other
   *     than a positive whole number of seconds
   */
  record AccessToken(String value, Duration expiresIn) {

    /** The token is a live credential and must never be logged. */
    @Override
    public String toString() {
      return "AccessToken[redacted, expiresIn=" + expiresIn + "]";
    }
  }

  /**
   * Polaris's answer to a request.
   *
   * @param errorType Polaris's name for the error, such as {@code ForbiddenException}; null without
   *     one
   * @param name the {@code name} of the entity a successful answer is; null without one
   */
  record Answer(int status, String errorType, String name) {}

  /**
   * What Polaris's loadTable returns.
   *
   * @param metadataLocation where the table's current metadata JSON is
   * @param metadata that metadata
   * @param config the response's config: client settings, and copies of the vended credentials
   * @param storageCredentials the credentials vended to read the table's files; empty unless asked
   *     for
   */
  record LoadedTable(
      String metadataLocation,
      ObjectNode metadata,
      Map<String, String> config,
      List<Vended> storageCredentials) {

    /** The table's uuid, which Iceberg keeps across renames and gives a new table a new one of. */
    String uuid() {
      return text(metadata, "table-uuid");
    }

    /** The table's location, under which Iceberg writes its files. */
    String location() {
      return text(metadata, "location");
    }

    /** The table's properties. */
    Map<String, String> properties() {
      return strings(metadata.get("properties"));
    }

    /** The metadata as JSON text. */
    String metadataJson() {
      try {
        return JSON.writeValueAsString(metadata);
      } catch (JsonProcessingException e) {
        throw new IllegalStateException("failed to write a table's Iceberg metadata", e);
      }
    }

    /** Omits the metadata, which can be large, and the config, which holds live secrets. */
    @Override
    public String toString() {
      return "LoadedTable[metadataLocation="
          + metadataLocation
          + ", config="
          + new TreeSet<>(config.keySet())
          + ", storageCredentials="
          + storageCredentials
          + "]";
    }
  }

  private HttpRequest.Builder tokenRequest(String form) {
    return request(TOKEN_PATH, null)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form));
  }

  private HttpRequest.Builder request(String path, String token) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(uri + path))
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json");
    if (realm != null) {
      request.header(REALM_HEADER, realm);
    }
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return request;
  }

  private HttpResponse<String> send(HttpRequest request, String what) {
    try {
      return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new CatalogException("failed to call Polaris with " + what, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CatalogException("interrupted while calling Polaris with " + what, e);
    }
  }

  private static HttpResponse<String> requireOk(HttpResponse<String> response, String what) {
    if (response.statusCode() != 200) {
      throw new PolarisException(
          what, response.statusCode(), errorType(response), errorMessage(response));
    }
    return response;
  }

  private static AccessToken accessToken(HttpResponse<String> response) {
    JsonNode body = json(response);
    String value = text(body, "access_token");
    if (value == null || value.isBlank()) {
      throw new CatalogException("Polaris's token endpoint answered without an access token");
    }
    // A lifetime that isn't positive or whole is no lifetime: a cache would refresh the token on
    // every call, or never.
    JsonNode expiresIn = body.get("expires_in");
    return new AccessToken(
        value,
        expiresIn != null
                && expiresIn.isIntegralNumber()
                && expiresIn.canConvertToLong()
                && expiresIn.asLong() > 0
            ? Duration.ofSeconds(expiresIn.asLong())
            : null);
  }

  /**
   * The error's name in Polaris's body: the exception's {@code type} from its REST APIs, or the
   * OAuth {@code error} code from its token endpoint.
   */
  private static String errorType(HttpResponse<String> response) {
    JsonNode error = errorBody(response).get("error");
    if (error == null) {
      return null;
    }
    return error.isTextual() ? error.asText() : text(error, "type");
  }

  private static String errorMessage(HttpResponse<String> response) {
    JsonNode body = errorBody(response);
    JsonNode error = body.get("error");
    if (error != null && error.isObject()) {
      return text(error, "message");
    }
    return text(body, "error_description");
  }

  private static JsonNode errorBody(HttpResponse<String> response) {
    try {
      JsonNode body = JSON.readTree(response.body());
      return body == null ? JSON.createObjectNode() : body;
    } catch (JsonProcessingException notJson) {
      return JSON.createObjectNode();
    }
  }

  private static JsonNode json(HttpResponse<String> response) {
    try {
      JsonNode body = JSON.readTree(response.body());
      if (body == null || !body.isObject()) {
        throw new CatalogException("Polaris answered with a body that is not a JSON object");
      }
      return body;
    } catch (JsonProcessingException notJson) {
      throw new CatalogException("Polaris answered with a body that is not JSON", notJson);
    }
  }

  /**
   * The {@code storage-credentials} of a loadTable answer. Any other shape than a list of objects
   * fails, rather than reading as no credentials, which would leave those in {@code config}.
   */
  private static List<Vended> vended(JsonNode credentials, String call) {
    List<Vended> vended = new ArrayList<>();
    if (credentials == null || credentials.isNull()) {
      return List.of();
    }
    if (!credentials.isArray()) {
      throw new CatalogException(
          "Polaris answered " + call + " with storage-credentials that are not a list");
    }
    for (JsonNode credential : credentials) {
      if (!credential.isObject()) {
        throw new CatalogException(
            "Polaris answered " + call + " with a storage credential that is not an object");
      }
      vended.add(new Vended(text(credential, "prefix"), strings(credential.get("config"))));
    }
    return List.copyOf(vended);
  }

  /** A JSON object's fields as strings; a null field is left out, as if it weren't sent. */
  private static Map<String, String> strings(JsonNode object) {
    Map<String, String> strings = new LinkedHashMap<>();
    if (object != null && object.isObject()) {
      object.properties().stream()
          .filter(field -> !field.getValue().isNull())
          .forEach(field -> strings.put(field.getKey(), field.getValue().asText()));
    }
    return strings;
  }

  private static String text(JsonNode object, String field) {
    JsonNode value = object.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static String form(String... pairs) {
    StringJoiner form = new StringJoiner("&");
    for (int i = 0; i < pairs.length; i += 2) {
      form.add(
          URLEncoder.encode(pairs[i], StandardCharsets.UTF_8)
              + "="
              + URLEncoder.encode(pairs[i + 1], StandardCharsets.UTF_8));
    }
    return form.toString();
  }
}
