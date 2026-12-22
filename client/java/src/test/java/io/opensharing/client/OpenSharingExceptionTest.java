package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class OpenSharingExceptionTest {
  @Test
  void sdkAndServerCodesAreDistinct() {
    OpenSharingException error =
        new OpenSharingException("SERVER_ERROR", "Access denied", null, 403, "PERMISSION_DENIED");
    assertEquals("SERVER_ERROR", error.getCode());
    assertEquals("PERMISSION_DENIED", error.getServerErrorCode());
    assertEquals(403, error.getHttpStatus());
    assertEquals("Access denied", error.getMessage());
    assertNull(error.getField());
    assertNull(error.getCause());
  }

  @Test
  void localErrorsHaveNoHttpMetadata() {
    OpenSharingException error = new OpenSharingException("INVALID_PROFILE", "Invalid profile.");
    assertEquals("INVALID_PROFILE", error.getCode());
    assertEquals("Invalid profile.", error.getMessage());
    assertNull(error.getField());
    assertNull(error.getHttpStatus());
    assertNull(error.getServerErrorCode());
    assertNull(error.getCause());
  }
}
