package io.opensharing.asset.volume;

import io.opensharing.asset.table.TemporaryCredentials;
import io.opensharing.asset.table.TemporaryCredentials.AwsTempCredentials;
import io.opensharing.asset.table.TemporaryCredentials.AzureUserDelegationSas;
import io.opensharing.asset.table.TemporaryCredentials.GcpOauthToken;
import io.opensharing.asset.table.TemporaryCredentials.R2Credentials;

/**
 * Generate Temporary Volume Credentials response. Unlike the table one it is unwrapped; as in the
 * table one, {@code location} is the storage location the credentials are for. Only the field for
 * the storage's cloud is set:
 *
 * <pre>{@code
 * {"location": "<storage location>",
 *  "awsTempCredentials": {...}, "azureUserDelegationSas": {...}, "gcpOauthToken": {...},
 *  "r2Credentials": {...}, "expirationTime": <epoch milliseconds>}
 * }</pre>
 */
public record TemporaryVolumeCredentialsResponse(
    String location,
    AwsTempCredentials awsTempCredentials,
    AzureUserDelegationSas azureUserDelegationSas,
    GcpOauthToken gcpOauthToken,
    R2Credentials r2Credentials,
    long expirationTime) {

  static TemporaryVolumeCredentialsResponse from(TemporaryCredentials credentials) {
    return new TemporaryVolumeCredentialsResponse(
        credentials.location(),
        credentials.awsTempCredentials(),
        credentials.azureUserDelegationSas(),
        credentials.gcpOauthToken(),
        credentials.r2Credentials(),
        credentials.expirationTime());
  }
}
