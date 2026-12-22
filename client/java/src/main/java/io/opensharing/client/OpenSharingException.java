package io.opensharing.client;

/** SDK failure with optional field and server error details. */
public class OpenSharingException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String code;
  private final String field;
  private final Integer httpStatus;
  private final String serverErrorCode;

  public OpenSharingException(String code, String message) {
    this(code, message, null, null, null);
  }

  public OpenSharingException(
      String code, String message, String field, Integer httpStatus, String serverErrorCode) {
    super(message);
    this.code = code;
    this.field = field;
    this.httpStatus = httpStatus;
    this.serverErrorCode = serverErrorCode;
  }

  public String getCode() {
    return code;
  }

  public String getField() {
    return field;
  }

  public Integer getHttpStatus() {
    return httpStatus;
  }

  public String getServerErrorCode() {
    return serverErrorCode;
  }
}
