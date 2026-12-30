package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.client.OpenSharingException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ProfileLoaderTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  @TempDir Path directory;

  private ObjectNode base() {
    return JSON.createObjectNode()
        .put("shareCredentialsVersion", 1)
        .put("endpoint", "https://provider.example/open-sharing")
        .put("bearerToken", "TEST_ONLY_TOKEN");
  }

  private Path write(ObjectNode data) throws Exception {
    return Files.writeString(directory.resolve("recipient.share"), data.toString());
  }

  @ParameterizedTest
  @CsvSource({"0001-01-01T00:00:00+23:59, -62135683140", "9999-12-31T23:59:59-23:59, 253402387139"})
  void normalizesOffsetsWithoutCalendarOverflow(String value, long epochSecond) throws Exception {
    assertEquals(
        Instant.ofEpochSecond(epochSecond),
        ProfileLoader.load(write(base().put("expirationTime", value))).expirationTime());
  }

  @Test
  void normalizesWithoutLosingMetadata() throws Exception {
    Profile profile =
        ProfileLoader.load(
            write(
                base()
                    .put("endpoint", "https://provider.example/Open//Sharing%2F///")
                    .put("expirationTime", "2026-12-31T14:00:00.123456+02:00")
                    .put("futureField", true)));
    assertEquals("https://provider.example/Open//Sharing%2F", profile.endpoint());
    assertEquals(Instant.parse("2026-12-31T12:00:00.123456Z"), profile.expirationTime());
    assertEquals("TEST_ONLY_TOKEN", profile.bearerToken());
    assertFalse(profile.toString().contains("TEST_ONLY_TOKEN"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "relative/path",
        "https:///missing",
        "ftp://example.com",
        "https://example.com?",
        "https://example.com#",
        "https://user:TEST_ONLY_TOKEN@example.com",
        "https://example.com?q=TEST_ONLY_TOKEN",
        "https://example.com:99999",
        "https://example.com/%zz"
      })
  void invalidUrls(String value) throws Exception {
    failure(
        write(base().put("endpoint", value)),
        "INVALID_PROFILE",
        "endpoint",
        "Invalid URL for profile field: endpoint.");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost:8080/open-sharing",
        "https://provider.example/",
        "https://provider.example/open-sharing///"
      })
  void validUrls(String value) throws Exception {
    assertEquals(
        value.replaceFirst("/+$", ""),
        ProfileLoader.load(write(base().put("endpoint", value))).endpoint());
  }

  @Test
  void sharedEndpointFixtures() throws Exception {
    var fixture = Path.of("..", "test-fixtures", "profiles", "endpoints.json");
    var cases = JSON.readTree(fixture.toFile());
    for (var value : cases.path("valid")) {
      assertEquals(
          value.textValue().replaceFirst("/+$", ""),
          ProfileLoader.load(write(base().put("endpoint", value.textValue()))).endpoint());
    }
    for (var value : cases.path("invalid")) {
      failure(
          write(base().put("endpoint", value.textValue())),
          "INVALID_PROFILE",
          "endpoint",
          "Invalid URL for profile field: endpoint.");
    }
  }

  @Test
  void unrecognizedExpirationSkipsLocalCheckAndPreservesText() throws Exception {
    var fixture = Path.of("..", "test-fixtures", "profiles", "expiration-fallback.json");
    for (var value : JSON.readTree(fixture.toFile())) {
      ObjectNode data = base();
      data.set("expirationTime", value);
      Profile profile = ProfileLoader.load(write(data));
      assertNull(profile.expirationTime(), value.toString());
      assertEquals(value.isNull() ? null : value.textValue(), profile.expirationTimeText());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-12-31T12:00:00Z",
        "2026-12-31T12:00:00.1Z",
        "2026-12-31T12:00:00.123456Z",
        "2000-01-01T00:00:00Z"
      })
  void parsesExpirationWithoutCheckingClock(String value) throws Exception {
    assertEquals(
        Instant.parse(value),
        ProfileLoader.load(write(base().put("expirationTime", value))).expirationTime());
  }

  @ParameterizedTest
  @ValueSource(ints = {7, 9, 12, 512})
  void truncatesExcessFractionAndPreservesOffsetEquivalence(int precision) throws Exception {
    String digits = "123456789".repeat((precision + 8) / 9).substring(0, precision);
    Instant expected =
        Instant.parse(
            precision == 7 ? "2026-12-31T12:00:00.1234567Z" : "2026-12-31T12:00:00.123456789Z");
    String original = "2026-12-31T12:00:00." + digits + "Z";
    Profile profile = ProfileLoader.load(write(base().put("expirationTime", original)));
    assertEquals(expected, profile.expirationTime());
    assertEquals(original, profile.expirationTimeText());
    assertEquals(
        expected,
        ProfileLoader.load(
                write(base().put("expirationTime", "2026-12-31T14:00:00." + digits + "+02:00")))
            .expirationTime());
  }

  @Test
  void requiredFieldsAndTypes() throws Exception {
    for (String field : new String[] {"shareCredentialsVersion", "endpoint", "bearerToken"}) {
      ObjectNode missing = base();
      missing.remove(field);
      failure(
          write(missing),
          "INVALID_PROFILE",
          field,
          "Missing required profile field: " + field + ".");
      failure(
          write(base().putNull(field)),
          "INVALID_PROFILE",
          field,
          "Required profile field must not be null: " + field + ".");
    }
    for (String field :
        new String[] {"shareCredentialsVersion", "endpoint", "bearerToken", "expirationTime"}) {
      failure(
          write(base().put(field, false)),
          "INVALID_PROFILE",
          field,
          "Invalid type for profile field: " + field + ".");
    }
    for (String field : new String[] {"endpoint", "bearerToken"}) {
      failure(
          write(base().put(field, "")),
          "INVALID_PROFILE",
          field,
          "Profile field must not be empty: " + field + ".");
    }
    failure(
        write(base().put("shareCredentialsVersion", 1.0)),
        "INVALID_PROFILE",
        "shareCredentialsVersion",
        "Invalid type for profile field: shareCredentialsVersion.");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 2, 99})
  void unsupportedVersions(int version) throws Exception {
    failure(
        write(base().put("shareCredentialsVersion", version)),
        "UNSUPPORTED_PROFILE_VERSION",
        "shareCredentialsVersion",
        "Unsupported profile version: "
            + version
            + ". Supported versions: [1]."
            + (version > 1 ? " Upgrade the client." : ""));
  }

  @Test
  void nullOptionalFieldsAndExactToken() throws Exception {
    Profile profile =
        ProfileLoader.load(
            write(base().putNull("expirationTime").put("bearerToken", " TEST_ONLY_TOKEN ")));
    assertNull(profile.expirationTime());
    assertEquals(" TEST_ONLY_TOKEN ", profile.bearerToken());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"https://other.example/catalog///\"",
        "\"not-a-url\"",
        "null",
        "false",
        "123",
        "{}",
        "[]"
      })
  void ignoresIcebergEndpoint(String json) throws Exception {
    Profile expected = ProfileLoader.load(write(base()));
    ObjectNode data = base();
    data.set("icebergEndpoint", JSON.readTree(json));
    assertEquals(expected, ProfileLoader.load(write(data)));
  }

  @Test
  void preservesValidationOrder() throws Exception {
    failure(
        write(base().put("shareCredentialsVersion", 2).put("endpoint", "invalid")),
        "UNSUPPORTED_PROFILE_VERSION",
        "shareCredentialsVersion",
        "Unsupported profile version: 2. Supported versions: [1]. Upgrade the client.");
  }

  @Test
  void rejectsInvalidJsonSafely() throws Exception {
    for (String raw :
        new String[] {"{\"bearerToken\":\"TEST_ONLY_TOKEN\",", "{} {}", "{\"x\":NaN}"}) {
      Path path = Files.writeString(directory.resolve("profile.share"), raw);
      failure(path, "INVALID_PROFILE", null, "Profile file is not valid UTF-8 JSON.");
    }
    Path path = Files.write(directory.resolve("invalid.share"), new byte[] {(byte) 0xff});
    failure(path, "INVALID_PROFILE", null, "Profile file is not valid UTF-8 JSON.");
    for (String raw :
        new String[] {"{\"x\":1,\"x\":1}", "{\"future\":{\"name\":1,\"na\\u006de\":2}}"}) {
      failure(
          Files.writeString(path, raw),
          "INVALID_PROFILE",
          null,
          "Profile file contains duplicate JSON keys.");
    }
    for (String raw : new String[] {"[]", "null"}) {
      failure(
          Files.writeString(path, raw), "INVALID_PROFILE", null, "Profile must be a JSON object.");
    }
  }

  @Test
  void missingFileRetainsCause() {
    Path path = directory.resolve("missing.share");
    OpenSharingException error =
        failure(path, "FILE_READ", null, "Cannot read profile file: " + path + ".");
    NoSuchFileException cause = assertInstanceOf(NoSuchFileException.class, error.getCause());
    assertEquals(path.toString(), cause.getFile());
  }

  @Test
  void permissionDeniedRetainsCause() throws Exception {
    Path path = write(base());
    assumeTrue(Files.getFileStore(path).supportsFileAttributeView("posix"));
    var permissions = Files.getPosixFilePermissions(path);
    try {
      Files.setPosixFilePermissions(path, Set.of());
      assumeFalse(Files.isReadable(path), "Requires enforced file permissions");
      OpenSharingException error =
          failure(path, "FILE_READ", null, "Cannot read profile file: " + path + ".");
      AccessDeniedException cause = assertInstanceOf(AccessDeniedException.class, error.getCause());
      assertEquals(path.toString(), cause.getFile());
    } finally {
      Files.setPosixFilePermissions(path, permissions);
    }
  }

  @Test
  void sharedFixtures() {
    Path fixtures = Path.of("..", "test-fixtures", "profiles");
    assertEquals(
        new Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN", null, null),
        ProfileLoader.load(fixtures.resolve("basic.json")));
    assertEquals(
        new Profile(1, "https://provider.example/Open//Sharing%2F", "TEST_ONLY_TOKEN", null, null),
        ProfileLoader.load(fixtures.resolve("path-prefix.json")));
    assertEquals(
        new Profile(
            1,
            "https://provider.example/open-sharing",
            "TEST_ONLY_TOKEN",
            Instant.parse("2026-12-31T12:00:00.123456Z"),
            "2026-12-31T14:00:00.123456+02:00"),
        ProfileLoader.load(fixtures.resolve("expiration.json")));
    failure(
        fixtures.resolve("duplicate-key.json"),
        "INVALID_PROFILE",
        null,
        "Profile file contains duplicate JSON keys.");
  }

  private OpenSharingException failure(Path path, String code, String field, String message) {
    OpenSharingException error =
        assertThrows(OpenSharingException.class, () -> ProfileLoader.load(path));
    assertEquals(code, error.getCode());
    assertEquals(field, error.getField());
    assertEquals(message, error.getMessage());
    assertNull(error.getHttpStatus());
    assertNull(error.getServerErrorCode());
    if (code.equals("FILE_READ")) {
      assertInstanceOf(IOException.class, error.getCause());
    } else {
      assertNull(error.getCause());
    }
    var diagnostic = new StringWriter();
    error.printStackTrace(new PrintWriter(diagnostic));
    assertFalse(diagnostic.toString().contains("TEST_ONLY_TOKEN"));
    return error;
  }
}
