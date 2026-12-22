from opensharing import OpenSharingError


def test_sdk_and_server_codes_are_distinct():
    error = OpenSharingError(
        "SERVER_ERROR",
        "Access denied",
        http_status=403,
        server_error_code="PERMISSION_DENIED",
    )
    assert isinstance(error, Exception)
    assert error.code == "SERVER_ERROR"
    assert error.field is None
    assert error.http_status == 403
    assert error.server_error_code == "PERMISSION_DENIED"
    assert error.message == str(error) == "Access denied"


def test_local_errors_have_no_http_metadata():
    error = OpenSharingError("INVALID_PROFILE", "Invalid endpoint.", field="endpoint")
    assert error.code == "INVALID_PROFILE"
    assert error.field == "endpoint"
    assert error.message == str(error) == "Invalid endpoint."
    assert error.http_status is None
    assert error.server_error_code is None
