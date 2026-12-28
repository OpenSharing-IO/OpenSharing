package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
  void acceptsTimeoutBounds(int value) {
    ClientOptions options =
        ClientOptions.builder().connectTimeoutSeconds(value).readTimeoutSeconds(value).build();
    assertEquals(value, options.connectTimeoutSeconds());
    assertEquals(value, options.readTimeoutSeconds());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 2147484, Integer.MAX_VALUE})
  void rejectsInvalidTimeoutsWithNativeErrors(int value) {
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

  private static void assertInvalid(String field, Runnable action) {
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, action::run);
    assertTrue(error.getMessage().contains(field));
  }
}
