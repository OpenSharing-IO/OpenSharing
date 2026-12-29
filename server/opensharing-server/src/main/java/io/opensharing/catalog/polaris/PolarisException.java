package io.opensharing.catalog.polaris;

import io.opensharing.exception.CatalogException;

/**
 * A Polaris request that failed with an HTTP status. The connector maps the ones it expects by
 * whose token the request carried; any other is a catalog failure like every {@link
 * CatalogException}.
 */
final class PolarisException extends CatalogException {

  private final int status;
  private final String errorType;

  /**
   * @param request the request's method and path, which hold no secret
   * @param errorType Polaris's name for the error, or null
   * @param detail Polaris's message about it, or null
   */
  PolarisException(String request, int status, String errorType, String detail) {
    super(
        "Polaris answered "
            + request
            + " with "
            + status
            + (errorType == null ? "" : " " + errorType)
            + (detail == null ? "" : ": " + detail));
    this.status = status;
    this.errorType = errorType;
  }

  int status() {
    return status;
  }

  /**
   * Polaris's name for the error: an exception's, such as {@code NoSuchTableException}, from its
   * REST APIs, or an OAuth error code, such as {@code invalid_scope}, from its token endpoint.
   */
  String errorType() {
    return errorType;
  }
}
