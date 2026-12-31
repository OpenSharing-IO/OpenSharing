from ..credentials import (
    AwsTempCredentials,
    AzureUserDelegationSas,
    GcpOauthToken,
    R2Credentials,
    TemporaryCredentials,
)
from .response import invalid_response, optional_string, required_string

PROVIDERS = (
    "awsTempCredentials",
    "azureUserDelegationSas",
    "gcpOauthToken",
    "r2Credentials",
)


def decode_credentials(data: object) -> TemporaryCredentials:
    if not isinstance(data, dict):
        raise invalid_response()
    location = required_string(data, "location")
    expiration = data.get("expirationTime")
    if type(expiration) is not int or not -(2**63) <= expiration < 2**63:
        raise invalid_response()
    providers = [key for key in PROVIDERS if data.get(key) is not None]
    if len(providers) != 1:
        raise invalid_response()
    provider = providers[0]
    block = data[provider]
    if not isinstance(block, dict):
        raise invalid_response()
    if provider == "awsTempCredentials":
        endpoint = optional_string(block, "s3Endpoint")
        region = optional_string(block, "s3Region")
        path_style = block.get("s3PathStyleAccess")
        if path_style is not None and type(path_style) is not bool:
            raise invalid_response()
        if endpoint is not None and (region is None or path_style is None):
            raise invalid_response()
        if endpoint is None and path_style is not None:
            raise invalid_response()
        aws = AwsTempCredentials(
            required_string(block, "accessKeyId"),
            required_string(block, "secretAccessKey"),
            required_string(block, "sessionToken"),
            endpoint,
            region,
            path_style,
        )
        return TemporaryCredentials(location, expiration, aws_temp_credentials=aws)
    elif provider == "azureUserDelegationSas":
        return TemporaryCredentials(
            location,
            expiration,
            azure_user_delegation_sas=AzureUserDelegationSas(
                required_string(block, "sasToken")
            ),
        )
    elif provider == "gcpOauthToken":
        return TemporaryCredentials(
            location,
            expiration,
            gcp_oauth_token=GcpOauthToken(required_string(block, "oauthToken")),
        )
    else:
        return TemporaryCredentials(
            location,
            expiration,
            r2_credentials=R2Credentials(
                required_string(block, "accessKeyId"),
                required_string(block, "secretAccessKey"),
                required_string(block, "sessionToken"),
            ),
        )
