package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import io.opensharing.client.TemporaryCredentials.*;
import java.net.ConnectException;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.client.methods.HttpRequestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class VolumeClientTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Volume VOLUME = new Volume("a+b", "S;é", "R%2F", "old-location", null, null);

  @ParameterizedTest
  @MethodSource("credentials")
  void returnsCompleteCredentialsAndRedactsRepresentations(
      String name, TemporaryCredentials expected) throws Exception {
    HttpClient http = new HttpClient();
    var response = new Response(200, fixture("credentials.json").get(name).toString());
    http.exchange = request -> response;
    try (var client = client(http, new ArrayList<>())) {
      var actual = client.volume(VOLUME).generateTemporaryVolumeCredentials();
      assertEquals(expected, actual);
      for (Object value :
          new Object[] {
            actual,
            actual.awsTempCredentials(),
            actual.azureUserDelegationSas(),
            actual.gcpOauthToken(),
            actual.r2Credentials()
          }) {
        if (value != null) {
          assertFalse(value.toString().contains("TEST_SECRET"));
          assertFalse(value.toString().contains(actual.location()));
          assertFalse(value.toString().contains("storage.example"));
        }
      }
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<Arguments> credentials() {
    return Stream.of(
        Arguments.of(
            "AWS",
            new TemporaryCredentials(
                "s3://bucket/root/",
                new AwsTempCredentials(
                    "TEST_SECRET_ACCESS",
                    "TEST_SECRET_KEY",
                    "TEST_SECRET_SESSION",
                    null,
                    null,
                    null),
                null,
                null,
                null,
                1900000000123L)),
        Arguments.of(
            "AWS_REGION",
            new TemporaryCredentials(
                "s3://bucket/root/",
                new AwsTempCredentials(
                    "TEST_SECRET_ACCESS",
                    "TEST_SECRET_KEY",
                    "TEST_SECRET_SESSION",
                    null,
                    "us-west-2",
                    null),
                null,
                null,
                null,
                1900000000123L)),
        Arguments.of(
            "S3_COMPAT",
            new TemporaryCredentials(
                "s3://bucket/root/",
                new AwsTempCredentials(
                    "TEST_SECRET_ACCESS",
                    "TEST_SECRET_KEY",
                    "TEST_SECRET_SESSION",
                    "https://storage.example",
                    "region-1",
                    false),
                null,
                null,
                null,
                Long.MAX_VALUE)),
        Arguments.of(
            "AZURE",
            new TemporaryCredentials(
                "abfss://container@account.dfs.core.windows.net/root/",
                null,
                new AzureUserDelegationSas("TEST_SECRET_SAS&sig=opaque"),
                null,
                null,
                0)),
        Arguments.of(
            "GCP",
            new TemporaryCredentials(
                "gs://bucket/root/",
                null,
                null,
                new GcpOauthToken("TEST_SECRET_OAUTH"),
                null,
                Long.MIN_VALUE)),
        Arguments.of(
            "R2",
            new TemporaryCredentials(
                "r2://bucket@account.r2.cloudflarestorage.com/root/",
                null,
                null,
                null,
                new R2Credentials(
                    "TEST_SECRET_R2_ACCESS", "TEST_SECRET_R2_KEY", "TEST_SECRET_R2_SESSION"),
                1900000000123L)));
  }

  @ParameterizedTest
  @MethodSource("invalidCredentials")
  void malformedCredentialsAreSafeAndNotRetried(JsonNode body) {
    HttpClient http = new HttpClient();
    var response = new Response(200, body.toString());
    http.exchange = request -> response;
    var waits = new ArrayList<Integer>();
    try (var client = client(http, waits)) {
      var error =
          assertThrows(
              OpenSharingException.class,
              () -> client.volume(VOLUME).generateTemporaryVolumeCredentials());
      assertEquals("INVALID_RESPONSE", error.getCode());
      assertEquals(200, error.getHttpStatus());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_SECRET"));
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
      assertEquals(List.of(), waits);
    }
  }

  private static Stream<JsonNode> invalidCredentials() throws Exception {
    var cases = new ArrayList<JsonNode>();
    fixture("invalid-credential-responses.json").forEach(cases::add);
    return cases.stream();
  }

  @Test
  void facadeBorrowsParentAndMakesFreshBodylessPosts() throws Exception {
    HttpClient http = new HttpClient();
    AtomicInteger creations = new AtomicInteger();
    try (var client =
        new RestOpenSharingClient(
            ClientTestSupport.transport(
                () -> {
                  creations.incrementAndGet();
                  return http;
                },
                Clock.systemUTC(),
                new ArrayList<>()))) {
      var volume = client.volume(VOLUME);
      assertEquals(0, http.sends.get());
      assertEquals(1, creations.get());
      var first = fixture("credentials.json").get("AWS");
      var second = first.deepCopy();
      ((com.fasterxml.jackson.databind.node.ObjectNode) second).put("location", "new-location");
      ((com.fasterxml.jackson.databind.node.ObjectNode) second)
          .put("expirationTime", 1900000000999L);
      var responses =
          List.of(new Response(200, first.toString()), new Response(200, second.toString()));
      http.exchange =
          request -> {
            var uri = ((HttpRequestBase) request).getURI();
            assertEquals(
                "/open-sharing/shares/S%3B%C3%A9/schemas/R%252F/volumes/a%2Bb/temporary-volume-credentials",
                uri.getRawPath());
            assertNull(uri.getRawQuery());
            assertEquals("POST", request.getRequestLine().getMethod());
            assertNull(((HttpEntityEnclosingRequest) request).getEntity());
            assertEquals(
                "Bearer TEST_ONLY_TOKEN", request.getFirstHeader("Authorization").getValue());
            return responses.get(http.sends.get() - 1);
          };
      assertEquals("s3://bucket/root/", volume.generateTemporaryVolumeCredentials().location());
      var refreshed = volume.generateTemporaryVolumeCredentials();
      assertEquals("new-location", refreshed.location());
      assertEquals(1900000000999L, refreshed.expirationTime());
      assertEquals(2, http.sends.get());
      responses.forEach(response -> assertEquals(1, response.closes.get()));
      assertEquals(0, http.closes.get());
      client.close();
      assertThrows(IllegalStateException.class, volume::generateTemporaryVolumeCredentials);
      assertEquals(2, http.sends.get());
    }
    assertEquals(1, http.closes.get());
  }

  @Test
  void validatesVolumeThenIdentifiersBeforeClosedStateWithoutDispatch() {
    HttpClient http = new HttpClient();
    try (var client = client(http, new ArrayList<>())) {
      client.close();
      assertThrows(NullPointerException.class, () -> client.volume(null));
      for (String bad : new String[] {null, "", ".", ".."}) {
        Class<? extends RuntimeException> error =
            bad == null ? NullPointerException.class : IllegalArgumentException.class;
        assertThrows(error, () -> client.volume(new Volume("a", bad, "r", "s3://old", null, null)));
        assertThrows(error, () -> client.volume(new Volume("a", "s", bad, "s3://old", null, null)));
        assertThrows(error, () -> client.volume(new Volume(bad, "s", "r", "s3://old", null, null)));
      }
      assertThrows(IllegalStateException.class, () -> client.volume(VOLUME));
      assertEquals(0, http.sends.get());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "429,true",
    "503,true",
    "reset,true",
    "401,false",
    "403,false",
    "404,false",
    "refused,false",
    "tls,false"
  })
  void credentialPostsReuseBoundedRetriesAndExclusions(String failure, boolean retry)
      throws Exception {
    HttpClient http = new HttpClient();
    var body = fixture("credentials.json").get("AWS").toString();
    for (boolean recover : List.of(true, false)) {
      http.sends.set(0);
      var waits = new ArrayList<Integer>();
      var responses = new ArrayList<Response>();
      http.exchange =
          request -> {
            assertEquals("POST", request.getRequestLine().getMethod());
            if (recover && http.sends.get() == 2) {
              var response = new Response(200, body);
              responses.add(response);
              return response;
            }
            switch (failure) {
              case "reset" -> throw new SocketException("Connection reset");
              case "refused" -> throw new ConnectException("Connection refused");
              case "tls" -> throw new SSLException("TEST_SECRET_NATIVE_ERROR");
              default -> {
                var response =
                    new Response(
                        Integer.parseInt(failure),
                        "{\"errorCode\":\"TEST_ERROR\",\"message\":\"Access denied\"}");
                responses.add(response);
                return response;
              }
            }
          };
      try (var client = client(http, waits)) {
        var volume = client.volume(VOLUME);
        if (recover && retry) {
          assertEquals("s3://bucket/root/", volume.generateTemporaryVolumeCredentials().location());
        } else {
          var error =
              assertThrows(OpenSharingException.class, volume::generateTemporaryVolumeCredentials);
          boolean network = List.of("reset", "refused", "tls").contains(failure);
          assertEquals(network ? "NETWORK_ERROR" : "SERVER_ERROR", error.getCode());
          assertEquals(network ? null : Integer.valueOf(failure), error.getHttpStatus());
          assertEquals(network ? null : "TEST_ERROR", error.getServerErrorCode());
          assertNull(error.getCause());
          assertFalse(error.toString().contains("TEST_SECRET"));
        }
        assertEquals(retry ? recover ? 2 : 4 : 1, http.sends.get());
        assertEquals(retry ? recover ? List.of(1) : List.of(1, 2, 4) : List.of(), waits);
        responses.forEach(response -> assertEquals(1, response.closes.get()));
      }
    }
  }

  private static JsonNode fixture(String name) throws Exception {
    return JSON.readTree(Files.readString(Path.of("..", "test-fixtures", "http", name)));
  }

  private static OpenSharingClient client(HttpClient http, List<Integer> waits) {
    return new RestOpenSharingClient(
        ClientTestSupport.transport(() -> http, Clock.systemUTC(), waits));
  }
}
