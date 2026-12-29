package io.opensharing.client;

/** Temporary storage access information; representations omit credential values. */
public record TemporaryCredentials(
    String location,
    AwsTempCredentials awsTempCredentials,
    AzureUserDelegationSas azureUserDelegationSas,
    GcpOauthToken gcpOauthToken,
    R2Credentials r2Credentials,
    long expirationTime) {

  @Override
  public String toString() {
    return "TemporaryCredentials[redacted]";
  }

  public record AwsTempCredentials(
      String accessKeyId,
      String secretAccessKey,
      String sessionToken,
      String s3Endpoint,
      String s3Region,
      Boolean s3PathStyleAccess) {
    @Override
    public String toString() {
      return "AwsTempCredentials[redacted]";
    }
  }

  public record AzureUserDelegationSas(String sasToken) {
    @Override
    public String toString() {
      return "AzureUserDelegationSas[redacted]";
    }
  }

  public record GcpOauthToken(String oauthToken) {
    @Override
    public String toString() {
      return "GcpOauthToken[redacted]";
    }
  }

  public record R2Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
    @Override
    public String toString() {
      return "R2Credentials[redacted]";
    }
  }
}
