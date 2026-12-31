class OpenSharingError(Exception):
    """SDK failure with optional field and server error details."""

    def __init__(
        self,
        code: str,
        message: str,
        *,
        field: str | None = None,
        http_status: int | None = None,
        server_error_code: str | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.field = field
        self.http_status = http_status
        self.server_error_code = server_error_code

    def __reduce__(self) -> tuple:
        return type(self), (self.code, self.message), self.__dict__
