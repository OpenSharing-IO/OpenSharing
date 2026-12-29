from dataclasses import dataclass


@dataclass(frozen=True, slots=True, repr=False)
class AwsTempCredentials:
    access_key_id: str
    secret_access_key: str
    session_token: str
    s3_endpoint: str | None = None
    s3_region: str | None = None
    s3_path_style_access: bool | None = None

    def __repr__(self) -> str:
        return "AwsTempCredentials(redacted)"


@dataclass(frozen=True, slots=True, repr=False)
class AzureUserDelegationSas:
    sas_token: str

    def __repr__(self) -> str:
        return "AzureUserDelegationSas(redacted)"


@dataclass(frozen=True, slots=True, repr=False)
class GcpOauthToken:
    oauth_token: str

    def __repr__(self) -> str:
        return "GcpOauthToken(redacted)"


@dataclass(frozen=True, slots=True, repr=False)
class R2Credentials:
    access_key_id: str
    secret_access_key: str
    session_token: str

    def __repr__(self) -> str:
        return "R2Credentials(redacted)"


@dataclass(frozen=True, slots=True, repr=False)
class TemporaryCredentials:
    location: str
    expiration_time: int
    aws_temp_credentials: AwsTempCredentials | None = None
    azure_user_delegation_sas: AzureUserDelegationSas | None = None
    gcp_oauth_token: GcpOauthToken | None = None
    r2_credentials: R2Credentials | None = None

    def __repr__(self) -> str:
        return "TemporaryCredentials(redacted)"
