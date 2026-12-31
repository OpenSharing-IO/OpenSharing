package io.opensharing.client.internal;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.TemporaryCredentials;
import io.opensharing.client.TemporaryCredentials.*;
import java.io.IOException;

public final class CredentialResponses {
  private static final ObjectReader READER =
      ProtocolJson.mapper()
          .addMixIn(TemporaryCredentials.class, CredentialsMixin.class)
          .addMixIn(AwsTempCredentials.class, KeysMixin.class)
          .addMixIn(R2Credentials.class, KeysMixin.class)
          .addMixIn(AzureUserDelegationSas.class, SasMixin.class)
          .addMixIn(GcpOauthToken.class, OauthMixin.class)
          .build()
          .readerFor(TemporaryCredentials.class);

  private CredentialResponses() {}

  public static TemporaryCredentials decode(JsonNode data) {
    if (data == null || !data.isObject()) throw invalid();
    TemporaryCredentials value;
    try {
      value = READER.readValue(data);
    } catch (IOException e) {
      throw invalid();
    }
    int providers =
        (value.awsTempCredentials() == null ? 0 : 1)
            + (value.azureUserDelegationSas() == null ? 0 : 1)
            + (value.gcpOauthToken() == null ? 0 : 1)
            + (value.r2Credentials() == null ? 0 : 1);
    if (providers != 1) throw invalid();
    var aws = value.awsTempCredentials();
    if (aws != null
        && aws.s3Endpoint() != null
        && (aws.s3Region() == null || aws.s3PathStyleAccess() == null)) throw invalid();
    if (aws != null && aws.s3Endpoint() == null && aws.s3PathStyleAccess() != null) throw invalid();
    return value;
  }

  private abstract static class CredentialsMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String location();

    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract long expirationTime();
  }

  private abstract static class KeysMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String accessKeyId();

    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String secretAccessKey();

    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String sessionToken();
  }

  private abstract static class SasMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String sasToken();
  }

  private abstract static class OauthMixin {
    @JsonProperty(required = true)
    @JsonSetter(nulls = Nulls.FAIL)
    abstract String oauthToken();
  }

  private static OpenSharingException invalid() {
    return new OpenSharingException(
        "INVALID_RESPONSE", "Invalid OpenSharing credential response.", null, 200, null);
  }
}
