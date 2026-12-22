package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClientOptionsTest {
  @Test
  void defaultsAndOverridesAreIndependent() {
    assertEquals(new ClientOptions(10, 120), ClientOptions.builder().build());
    assertEquals(
        new ClientOptions(5, 120), ClientOptions.builder().connectTimeoutSeconds(5).build());
    assertEquals(new ClientOptions(10, 30), ClientOptions.builder().readTimeoutSeconds(30).build());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2147483})
  void acceptsBoundsWithoutMillisecondOverflow(int value) {
    ClientOptions options =
        ClientOptions.builder().connectTimeoutSeconds(value).readTimeoutSeconds(value).build();
    assertEquals(value, options.connectTimeoutSeconds());
    assertEquals(value, options.readTimeoutSeconds());
    assertEquals((long) value * 1000, Math.multiplyExact(value, 1000));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 2147484, Integer.MAX_VALUE})
  void rejectsInvalidTimeoutsWithCanonicalErrors(int value) {
    assertInvalid(
        "connectTimeoutSeconds",
        () -> ClientOptions.builder().connectTimeoutSeconds(value).build());
    assertInvalid(
        "readTimeoutSeconds", () -> ClientOptions.builder().readTimeoutSeconds(value).build());
  }

  @Test
  void validatesConnectTimeoutFirst() {
    assertInvalid(
        "connectTimeoutSeconds",
        () -> ClientOptions.builder().connectTimeoutSeconds(0).readTimeoutSeconds(0).build());
  }

  @Test
  void builtOptionsAreIndependentOfBuilderChanges() {
    ClientOptions.Builder builder = ClientOptions.builder().connectTimeoutSeconds(5);
    ClientOptions first = builder.build();
    ClientOptions second = builder.connectTimeoutSeconds(15).readTimeoutSeconds(30).build();
    assertEquals(new ClientOptions(5, 120), first);
    assertEquals(new ClientOptions(15, 30), second);
  }

  private static void assertInvalid(String field, Runnable action) {
    OpenSharingException error = assertThrows(OpenSharingException.class, action::run);
    assertEquals("INVALID_ARGUMENT", error.getCode());
    assertEquals(field, error.getField());
    assertEquals(field + " must be an integer between 1 and 2147483.", error.getMessage());
    assertNull(error.getHttpStatus());
    assertNull(error.getServerErrorCode());
    assertNull(error.getCause());
  }
}
