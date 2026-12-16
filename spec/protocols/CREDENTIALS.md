# Temporary Credential Models

This document defines the temporary credential models used across the OpenSharing protocol. All asset types that support credential-based access use these shared models.

Only one of `awsTempCredentials`, `azureUserDelegationSas`, `gcpOauthToken`, or `r2Credentials` should be defined in any credential response. The `expirationTime` field is always required. The API client is advised to cache the credential given this expiration time.

## TemporaryCredentials

| Name | Type | Description | Notes |
|---|---|---|---|
| awsTempCredentials | AwsCredentials | Temporary AWS credentials. | [optional] |
| azureUserDelegationSas | AzureUserDelegationSAS | Azure SAS token. | [optional] |
| gcpOauthToken | GcpOauthToken | GCP OAuth token. | [optional] |
| r2Credentials | R2Credentials | Temporary Cloudflare R2 credentials. | [optional] |
| expirationTime | Long | Server time when the credential will expire, in epoch milliseconds. | [required] |

## AwsCredentials

| Name | Type | Description | Notes |
|---|---|---|---|
| accessKeyId | String | The access key ID that identifies the temporary credentials. | [required] |
| secretAccessKey | String | The secret access key that can be used to sign AWS API requests. | [required] |
| sessionToken | String | The token that users must pass to the AWS API to use the temporary credentials. | [required] |
| s3Endpoint | String | Endpoint of the S3-compatible store the credentials are for, such as `https://s3.example.com`. Absent for AWS S3. | [optional] |
| s3Region | String | Region to sign requests for. Required when `s3Endpoint` is present; may also be set for AWS S3. | [optional] |
| s3PathStyleAccess | Boolean | Whether requests name the bucket in the path (`true`) rather than in the host name (`false`). Required when `s3Endpoint` is present, absent otherwise. | [optional] |

A client that does not read `s3Endpoint` sends the credentials to AWS instead of the S3-compatible store.

### Scoping AWS credentials to an S3 Access Point

A server that mints AWS credentials with a session policy names the storage location by ARN. When the location is an [S3 Access Point alias](https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-alias.html), a policy cannot name the alias, so a bucket ARN such as `arn:aws:s3:::<alias>/<prefix>/*` grants nothing. Name the access point's ARN instead:

- `s3:GetObject` on `arn:aws:s3:<region>:<account>:accesspoint/<name>/object/<prefix>/*`
- `s3:ListBucket` on `arn:aws:s3:<region>:<account>:accesspoint/<name>`, with the condition `StringLike` `s3:prefix` `<prefix>/*`

## AzureUserDelegationSAS

| Name | Type | Description | Notes |
|---|---|---|---|
| sasToken | String | Azure SAS token granting read access to the asset's storage location. | [required] |

## GcpOauthToken

| Name | Type | Description | Notes |
|---|---|---|---|
| oauthToken | String | GCP OAuth token granting read access to the asset's storage location. | [required] |

## R2Credentials

| Name | Type | Description | Notes |
|---|---|---|---|
| accessKeyId | String | The access key ID that identifies the temporary credentials. | [required] |
| secretAccessKey | String | The secret access key. | [required] |
| sessionToken | String | The session token. | [required] |

The endpoint is the host of the storage location the credentials cover, such as a table's `location` or a volume's `storageLocation`, which has the form `r2://<bucket>@<account_id>.r2.cloudflarestorage.com/<path>`; requests are signed for region `auto`.
