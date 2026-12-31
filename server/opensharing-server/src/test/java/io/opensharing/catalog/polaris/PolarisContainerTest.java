package io.opensharing.catalog.polaris;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.common.HttpMethod;
import io.opensharing.TestServer;
import io.opensharing.TestServer.Response;
import io.opensharing.asset.table.StorageLocations;
import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.catalog.StorageOperation;
import io.opensharing.catalog.TableProperties;
import io.opensharing.config.ServerProperties;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The connector against a real Polaris, which the other Polaris tests fake from reading Polaris's
 * source, so they can't tell when that reading is wrong. floci stands in for S3, STS and IAM, with
 * IAM policies enforced, so credentials Polaris vends can do no more than the policy Polaris scopes
 * them to. The last tests run OpenSharing itself on that Polaris, and call its provider and
 * recipient APIs. Skipped without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class PolarisContainerTest {

  private static final String POLARIS_IMAGE =
      "apache/polaris:1.10.0"
          + "@sha256:995bc8a05662032b966fb8de4e4fc0c20e08e10eb7cc0f48ee98eb9b1994c101";

  private static final String FLOCI_IMAGE =
      "floci/floci:2.7.0"
          + "@sha256:a1e100040c3930a17ac3cf475a26688bd9c11b87ddfed37a3064259312338687";

  private static final String REGION = "us-east-1";
  private static final String ROOT_SECRET = "root-secret";
  private static final String ALL = "PRINCIPAL_ROLE:ALL";

  /** The key of floci's deployer user, which floci seeds with every permission. */
  private static final String DEPLOYER_KEY = "floci";

  /** The role Polaris assumes to vend credentials, in floci's default account. */
  private static final String ROLE = "polaris-sales";

  private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/" + ROLE;
  private static final String BUCKET = "opensharing-test";
  private static final String TABLE = "sales.marketing.campaigns";
  private static final Asset CAMPAIGNS = new Asset(AssetType.TABLE, TABLE);
  private static final Asset BUDGETS = new Asset(AssetType.TABLE, "sales.finance.budgets");
  private static final String LOCATION = "s3://" + BUCKET + "/sales/marketing/campaigns";
  private static final String MANAGEMENT = PolarisClient.MANAGEMENT_API;
  private static final String CATALOG = PolarisClient.CATALOG_API + "/sales";

  /** Lets the account's users, among them the deployer Polaris calls STS as, assume the role. */
  private static final String TRUST_POLICY =
      """
      {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
        "Principal": {"AWS": "arn:aws:iam::000000000000:root"}, "Action": "sts:AssumeRole"}]}
      """;

  /**
   * Everything Polaris needs in the bucket, writes included, so that what a vended credential may
   * do is decided by the narrower policy Polaris passes when it assumes the role.
   */
  private static final String S3_POLICY =
      """
      {"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow",
         "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload"],
         "Resource": "arn:aws:s3:::%s/*"},
        {"Effect": "Allow", "Action": ["s3:ListBucket", "s3:GetBucketLocation"],
         "Resource": "arn:aws:s3:::%s"}]}
      """
          .formatted(BUCKET, BUCKET);

  private static final String PROVIDER_API = "/api/1.0/opensharing/provider";
  private static final String PROTOCOL_API = "/api/1.0/opensharing";
  private static final String ICEBERG_API = PROTOCOL_API + "/iceberg";

  /** A call made for a recipient, which names the share's owner and carries no token. */
  private static final AuthContext FOR_RECIPIENT =
      new AuthContext("opensharing-server", UserContext.fromUserIdAndName("42", null));

  private static final HttpClient HTTP =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Network NETWORK = Network.newNetwork();

  @Container
  private static final GenericContainer<?> FLOCI =
      new GenericContainer<>(DockerImageName.parse(FLOCI_IMAGE))
          .withNetwork(NETWORK)
          .withNetworkAliases("floci")
          .withExposedPorts(4566)
          .withEnv("FLOCI_DEFAULT_REGION", REGION)
          .withEnv("FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED", "true")
          .withEnv("FLOCI_SERVICES_IAM_SEED_DEPLOYER_PRINCIPAL", "true")
          .waitingFor(Wait.forHttp("/_floci/health").forPort(4566));

  /** Polaris as its quickstart runs it, calling floci for STS as the deployer. */
  @Container
  private static final GenericContainer<?> POLARIS =
      new GenericContainer<>(DockerImageName.parse(POLARIS_IMAGE))
          .withNetwork(NETWORK)
          .withExposedPorts(8181, 8182)
          .withEnv("POLARIS_BOOTSTRAP_CREDENTIALS", "POLARIS,root," + ROOT_SECRET)
          .withEnv("polaris.realm-context.realms", "POLARIS")
          .withEnv("AWS_REGION", REGION)
          .withEnv("AWS_ACCESS_KEY_ID", DEPLOYER_KEY)
          .withEnv("AWS_SECRET_ACCESS_KEY", DEPLOYER_KEY)
          .withEnv("quarkus.otel.sdk.disabled", "true")
          .dependsOn(FLOCI)
          .waitingFor(
              Wait.forHttp("/q/health").forPort(8182).withStartupTimeout(Duration.ofMinutes(2)));

  /** Prints the containers' logs on the first failure, since CI is where these tests run. */
  @RegisterExtension static final ContainerLogs LOGS = new ContainerLogs();

  private static String polarisUri;
  private static String s3Endpoint;
  private static String rootToken;
  private static final Map<String, String> clientIds = new HashMap<>();
  private static final Map<String, String> clientSecrets = new HashMap<>();
  private static final Set<String> namespaces = new HashSet<>();
  private static PolarisCatalogConnector server;

  /** The OpenSharing server, with this Polaris as its catalog. */
  private static TestServer sharing;

  /**
   * Sets Polaris up as the README does, with namespace grants: a catalog on floci's S3 with three
   * namespaces, and the server's principal with a role that reads two of them, not finance.
   *
   * <p>alice holds the roles for creating shares and recipients and for reading every share, and,
   * through another role, read access to the marketing namespace. bob holds the role for reading
   * every recipient, and a role with no grants. carol holds a role the connector can be configured
   * to make admins of. The server takes alice's sharing role as the provider role, which a
   * provider's token may name instead of all of their roles.
   */
  @BeforeAll
  static void setUpPolaris() throws Exception {
    polarisUri = "http://" + POLARIS.getHost() + ":" + POLARIS.getMappedPort(8181);
    s3Endpoint = "http://" + FLOCI.getHost() + ":" + FLOCI.getMappedPort(4566);
    try (S3Client s3 = s3(AwsBasicCredentials.create(DEPLOYER_KEY, DEPLOYER_KEY), true)) {
      s3.createBucket(b -> b.bucket(BUCKET));
    }
    iam("CreateRole", "RoleName", ROLE, "AssumeRolePolicyDocument", TRUST_POLICY);
    iam("PutRolePolicy", "RoleName", ROLE, "PolicyName", "s3", "PolicyDocument", S3_POLICY);

    clientIds.put("root", "root");
    clientSecrets.put("root", ROOT_SECRET);
    rootToken = tokenOf("root", ALL);
    asRoot(
        "POST",
        MANAGEMENT + "/catalogs",
        """
        {"catalog": {"name": "sales", "type": "INTERNAL",
          "properties": {"default-base-location": "s3://%s/sales"},
          "storageConfigInfo": {"storageType": "S3", "allowedLocations": ["s3://%s/sales"],
            "roleArn": "%s", "region": "%s", "endpoint": "%s",
            "endpointInternal": "http://floci:4566", "stsEndpoint": "http://floci:4566",
            "pathStyleAccess": true, "kmsUnavailable": true}}}
        """
            .formatted(BUCKET, BUCKET, ROLE_ARN, REGION, s3Endpoint));
    // As Polaris's quickstart does, so that root, a service admin, may create tables.
    grant("catalog_admin", "{\"type\": \"catalog\", \"privilege\": \"CATALOG_MANAGE_CONTENT\"}");
    table("marketing", "campaigns");
    table("eu", "marketing.campaigns");
    table("finance", "budgets");

    principalWithRole("opensharing", "opensharing_reader");
    catalogRole(
        "opensharing_reader",
        "opensharing_reader",
        readsNamespace("marketing"),
        readsNamespace("eu"));
    principalWithRole("alice", "opensharing_provider");
    assignRole("alice", "share_reader");
    assignRole("alice", "marketing_analyst");
    catalogRole("marketing_analyst", "marketing_reader", readsNamespace("marketing"));
    principalWithRole("bob", "bystander");
    assignRole("bob", "recipient_reader");
    principalWithRole("carol", "sharing_admin");

    server = connector("opensharing", "opensharing_reader");
    sharing = TestServer.start(settings("opensharing", "opensharing_reader", Map.of()));
  }

  @AfterAll
  static void stopSharing() {
    if (sharing != null) {
      sharing.close();
    }
  }

  @Test
  void startsOncePolarisAcceptsTheServersToken() {
    assertEquals("polaris", connector("opensharing", "opensharing_reader").name());
  }

  @Test
  void refusesToStartWithARoleTheServersPrincipalDoesNotHold() {
    // Polaris issues a token for any role, and rejects one the principal doesn't hold when used.
    CatalogException failed =
        assertThrows(
            CatalogException.class, () -> connector("opensharing", "opensharing_provider"));
    assertEquals(
        "Polaris rejected the OpenSharing server's token: its principal must hold the principal"
            + " role in catalog.polaris.scope",
        failed.getMessage());
  }

  @Test
  void authenticatesAProviderAsTheirPrincipal() {
    UserContext alice = server.authorize(as(tokenOf("alice", ALL)), null);

    assertEquals("alice", alice.userName());
    assertTrue(Long.parseLong(alice.userId()) > 0, alice.userId());
    assertFalse(alice.admin());
  }

  @Test
  void rejectsATokenPolarisDidNotIssue() {
    assertThrows(
        CatalogAuthenticationException.class,
        () -> server.authorize(as("not-a-polaris-token"), null));
  }

  @Test
  void rejectsAPolarisTokenWhoseSignatureWasAltered() {
    String token = tokenOf("alice", ALL);
    int signature = token.lastIndexOf('.') + 1;
    // Its claims still name alice, so only Polaris checking the signature tells it apart.
    String altered =
        token.substring(0, signature)
            + (token.charAt(signature) == 'A' ? 'B' : 'A')
            + token.substring(signature + 1);

    assertThrows(CatalogAuthenticationException.class, () -> server.authorize(as(altered), null));
  }

  @Test
  void refusesATokenNarrowedToRolesOtherThanTheProviderRole() {
    // As alice might hand a job, which Polaris accepts for her marketing role alone.
    String narrow = tokenOf("alice", "PRINCIPAL_ROLE:marketing_analyst");

    CatalogAuthorizationException refused =
        assertThrows(CatalogAuthorizationException.class, () -> server.authorize(as(narrow), null));
    assertEquals(
        "user 'alice' must use a token issued with scope PRINCIPAL_ROLE:ALL, or one that includes"
            + " PRINCIPAL_ROLE:opensharing_provider",
        refused.getMessage());
  }

  @Test
  void acceptsATokenNamingTheProviderRoleForAPrincipalWhoHoldsIt() {
    String named = tokenOf("alice", "PRINCIPAL_ROLE:opensharing_provider");

    assertEquals("alice", server.authorize(as(named), null).userName());
    // The provider role is also the one that grants CREATE_SHARE.
    assertEquals("alice", server.authorize(as(named), Privilege.CREATE_SHARE).userName());
  }

  @Test
  void rejectsATokenNamingTheProviderRoleForAPrincipalWhoDoesNotHoldIt() {
    // Polaris issues bob a token of a role he doesn't hold, and rejects it when it's used.
    String named = tokenOf("bob", "PRINCIPAL_ROLE:opensharing_provider");

    assertThrows(CatalogAuthenticationException.class, () -> server.authorize(as(named), null));
  }

  @Test
  void makesAServiceAdminAnAdminWhoHoldsNoPrivilegeThroughIt() {
    UserContext root = server.authorize(as(tokenOf("root", ALL)), null);

    assertEquals("root", root.userName());
    assertTrue(root.admin());
    // root holds no role but service_admin.
    assertThrows(
        CatalogAuthorizationException.class,
        () -> server.authorize(as(tokenOf("root", ALL)), Privilege.USE_RECIPIENT));
  }

  @Test
  void grantsEachSharingPrivilegeToTheHoldersOfItsRoleOnly() {
    String alice = tokenOf("alice", ALL);
    String bob = tokenOf("bob", ALL);

    for (Privilege privilege : Privilege.values()) {
      boolean recipients = privilege == Privilege.USE_RECIPIENT;
      assertEquals(!recipients, holds(alice, privilege), "alice, " + privilege);
      assertEquals(recipients, holds(bob, privilege), "bob, " + privilege);
    }
  }

  @Test
  void makesMembersOfTheConfiguredAdminRoleAdminsInsteadOfServiceAdmins() {
    PolarisCatalogConnector connector =
        connector(
            "opensharing",
            "opensharing_reader",
            Map.of("catalog.polaris.roles.admin", "sharing_admin"));

    assertTrue(connector.authorize(as(tokenOf("carol", ALL)), null).admin());
    assertFalse(connector.authorize(as(tokenOf("root", ALL)), null).admin());
  }

  @Test
  void refusesAPrivilegeWhoseRoleTheProvidersTokenDoesNotCover() {
    // alice holds the sharing role, but this token carries only her other role.
    String narrow = tokenOf("alice", "PRINCIPAL_ROLE:marketing_analyst");

    assertThrows(
        CatalogAuthorizationException.class,
        () -> server.authorize(as(narrow), Privilege.CREATE_SHARE));
  }

  @Test
  void resolvesATableForARecipientWithCredentialsThatCanOnlyRead() {
    ResolvedAsset table =
        server.resolveAsset(CAMPAIGNS, ResolveOptions.WITH_READ_CREDENTIALS, FOR_RECIPIENT);

    assertFalse(table.catalogAssetId().isBlank());
    assertEquals(LOCATION, table.location().storageLocation());
    TableProperties properties = (TableProperties) table.additionalProperties();
    assertTrue(
        properties.metadataLocation().startsWith(LOCATION + "/metadata/"),
        properties.metadataLocation());
    StorageCredentials credentials = only(properties.readCredentials());
    assertTrue(StorageLocations.same(LOCATION, credentials.prefix()), credentials.prefix());
    assertEquals(CloudProvider.AWS, credentials.provider());
    assertEquals(s3Endpoint, credentials.credentials().get(StorageCredentials.ENDPOINT));
    assertEquals("true", credentials.credentials().get(StorageCredentials.PATH_STYLE_ACCESS));
    assertEquals(REGION, credentials.credentials().get(StorageCredentials.REGION));
    assertNotNull(credentials.credentials().get(StorageCredentials.SESSION_TOKEN));
    assertNotNull(credentials.expiration());
    assertReadsButCannotWrite(credentials, properties.metadataLocation());
  }

  @Test
  void vendsCredentialsForASharedTableThatCanOnlyRead() {
    ResolvedAsset table = server.resolveAsset(CAMPAIGNS, ResolveOptions.DEFAULT, FOR_RECIPIENT);

    StorageCredentials credentials =
        only(
            server.getStorageCredentials(
                new CredentialRequest(
                    AssetType.TABLE,
                    TABLE,
                    table.catalogAssetId(),
                    null,
                    StorageOperation.READ,
                    null),
                FOR_RECIPIENT));
    assertReadsButCannotWrite(
        credentials, ((TableProperties) table.additionalProperties()).metadataLocation());
  }

  @Test
  void vendsCredentialsThatCanWriteToAPrincipalThatMayWrite() {
    // The write the other tests expect refused is one these credentials make, so a refusal there
    // comes from the policy Polaris scoped the credentials to.
    PolarisClient polaris = new PolarisClient(URI.create(polarisUri), "POLARIS");
    PolarisClient.LoadedTable loaded =
        polaris.loadTable(
            PolarisTableName.parse(TABLE).orElseThrow(), tokenOf("root", ALL), true, false);
    StorageCredentials credentials =
        only(
            PolarisStorageCredentials.from(
                loaded.storageCredentials(), loaded.config(), loaded.location()));

    Map<String, String> values = credentials.credentials();
    assertEquals(s3Endpoint, values.get(StorageCredentials.ENDPOINT));
    try (S3Client s3 =
        s3(
            AwsSessionCredentials.create(
                values.get(StorageCredentials.ACCESS_KEY_ID),
                values.get(StorageCredentials.SECRET_ACCESS_KEY),
                values.get(StorageCredentials.SESSION_TOKEN)),
            true)) {
      s3.putObject(
          b -> b.bucket(BUCKET).key(key(LOCATION) + "/data/written.txt"),
          RequestBody.fromString("written"));
    }
  }

  @Test
  void checksAProvidersAccessToATableTheyAdd() {
    String uuid =
        server.resolveAsset(CAMPAIGNS, ResolveOptions.DEFAULT, FOR_RECIPIENT).catalogAssetId();

    assertEquals(
        uuid,
        server
            .resolveAsset(CAMPAIGNS, ResolveOptions.DEFAULT, as(tokenOf("alice", ALL)))
            .catalogAssetId());
    assertThrows(
        AssetAccessDeniedException.class,
        () -> server.resolveAsset(CAMPAIGNS, ResolveOptions.DEFAULT, as(tokenOf("bob", ALL))));
  }

  @Test
  void reportsATableMissingFromPolarisAsNotFound() {
    assertThrows(
        AssetNotFoundException.class,
        () ->
            server.resolveAsset(
                new Asset(AssetType.TABLE, "sales.marketing.missing"),
                ResolveOptions.DEFAULT,
                FOR_RECIPIENT));
  }

  @Test
  void hidesATableTheServersRoleMayNotReadFromRecipients() {
    assertThrows(
        AssetAccessDeniedException.class,
        () -> server.resolveAsset(BUDGETS, ResolveOptions.DEFAULT, FOR_RECIPIENT));
  }

  @Test
  void refusesToAddATableTheServerCannotServe() {
    // root may read finance, but the server may not, so recipients could never read the table.
    assertThrows(
        AssetAccessDeniedException.class,
        () -> server.resolveAsset(BUDGETS, ResolveOptions.DEFAULT, as(tokenOf("root", ALL))));
  }

  @Test
  void readsATableWithADotInItsNameWhenTheNameIsQuoted() {
    ResolvedAsset table =
        server.resolveAsset(
            new Asset(AssetType.TABLE, "sales.eu.`marketing.campaigns`"),
            ResolveOptions.DEFAULT,
            FOR_RECIPIENT);

    assertTrue(
        table.location().storageLocation().endsWith("/eu/marketing.campaigns"),
        table.location().storageLocation());
  }

  @Test
  void aRecipientReadsATableAProviderSharedThroughTheSharesIcebergCatalog() {
    String recipient = shareCampaigns("q1_marketing", "beta_corp", tokenOf("alice", ALL));
    String tables = ICEBERG_API + "/v1/shares/q1_marketing/namespaces/marketing/tables";

    Response listed = sharing.get(tables, recipient);
    assertEquals(200, listed.status(), listed.text());
    assertEquals("campaigns", listed.body().path("identifiers").path(0).path("name").asText());

    Response loaded =
        sharing.call(
            HttpMethod.GET,
            tables + "/campaigns",
            recipient,
            null,
            "X-Iceberg-Access-Delegation",
            "vended-credentials");
    assertEquals(200, loaded.status(), loaded.text());
    String metadataLocation = loaded.body().path("metadata-location").asText();
    assertTrue(metadataLocation.startsWith(LOCATION + "/metadata/"), metadataLocation);
    JsonNode vended = loaded.body().path("storage-credentials").path(0).path("config");
    assertEquals(s3Endpoint, vended.path("s3.endpoint").asText());
    assertReadsButCannotWrite(
        AwsSessionCredentials.create(
            vended.path("s3.access-key-id").asText(),
            vended.path("s3.secret-access-key").asText(),
            vended.path("s3.session-token").asText()),
        metadataLocation);
  }

  @Test
  void aRecipientGetsTemporaryCredentialsForASharedTableThatCanOnlyRead() {
    String recipient = shareCampaigns("q2_marketing", "gamma_corp", tokenOf("alice", ALL));

    Response vended =
        sharing.post(
            PROTOCOL_API
                + "/shares/q2_marketing/schemas/marketing/tables/campaigns"
                + "/temporary-table-credentials",
            recipient,
            null);
    assertEquals(200, vended.status(), vended.text());
    JsonNode aws = vended.body().path("credentials").path("awsTempCredentials");
    assertEquals(s3Endpoint, aws.path("s3Endpoint").asText());
    TableProperties table =
        (TableProperties)
            server
                .resolveAsset(CAMPAIGNS, ResolveOptions.DEFAULT, FOR_RECIPIENT)
                .additionalProperties();
    assertReadsButCannotWrite(
        AwsSessionCredentials.create(
            aws.path("accessKeyId").asText(),
            aws.path("secretAccessKey").asText(),
            aws.path("sessionToken").asText()),
        table.metadataLocation());
  }

  @Test
  void refusesProvidersWhatPolarisDoesNotLetThem() {
    // bob holds no role that lets him create shares.
    Response share =
        sharing.post(PROVIDER_API + "/shares", tokenOf("bob", ALL), "{\"name\": \"bobs\"}");
    assertEquals(403, share.status(), share.text());

    // alice may not read finance, so she may not share its table.
    String alice = tokenOf("alice", ALL);
    assertEquals(201, sharing.post(PROVIDER_API + "/shares", alice, "{\"name\": \"q3\"}").status());
    Response added =
        sharing.patch(
            PROVIDER_API + "/shares/q3",
            alice,
            addTable("sales.finance.budgets", "finance.budgets"));
    assertEquals(403, added.status(), added.text());
  }

  @Test
  void refusesANarrowTokenWhatItsOwnerMayDo() {
    String alice = tokenOf("alice", ALL);
    Response invited =
        sharing.post(
            PROVIDER_API + "/recipients",
            alice,
            "{\"name\": \"job_target\", \"authenticationType\": \"TOKEN\", \"tokenExpirationDays\":"
                + " 30}");
    assertEquals(201, invited.status(), invited.text());

    // A token of alice's marketing role alone may neither read the recipient's activation link
    // nor rotate its token, though alice owns it.
    String narrow = tokenOf("alice", "PRINCIPAL_ROLE:marketing_analyst");
    Response read = sharing.get(PROVIDER_API + "/recipients/job_target", narrow);
    assertEquals(403, read.status(), read.text());
    Response rotated =
        sharing.post(PROVIDER_API + "/recipients/job_target/rotate-token", narrow, "{}");
    assertEquals(403, rotated.status(), rotated.text());
  }

  /**
   * Shares the campaigns table through the provider API as {@code provider}, with a new recipient,
   * and returns the recipient's bearer token, from the profile its activation link serves.
   */
  private static String shareCampaigns(String share, String recipient, String provider) {
    Response created =
        sharing.post(PROVIDER_API + "/shares", provider, "{\"name\": \"%s\"}".formatted(share));
    assertEquals(201, created.status(), created.text());
    Response added =
        sharing.patch(
            PROVIDER_API + "/shares/" + share, provider, addTable(TABLE, "marketing.campaigns"));
    assertEquals(200, added.status(), added.text());
    Response invited =
        sharing.post(
            PROVIDER_API + "/recipients",
            provider,
            "{\"name\": \"%s\", \"authenticationType\": \"TOKEN\", \"tokenExpirationDays\": 30}"
                .formatted(recipient));
    assertEquals(201, invited.status(), invited.text());
    Response profile =
        sharing.get(URI.create(invited.body().path("activationUrl").asText()).getPath(), null);
    assertEquals(200, profile.status(), profile.text());
    Response granted =
        sharing.patch(
            PROVIDER_API + "/shares/" + share + "/permissions",
            provider,
            "{\"changes\": [{\"recipientName\": \"%s\", \"add\": [\"SELECT\"]}]}"
                .formatted(recipient));
    assertEquals(200, granted.status(), granted.text());
    return profile.body().path("bearerToken").asText();
  }

  private static String addTable(String name, String sharedAs) {
    return "{\"updates\": [{\"action\": \"ADD\", \"dataObject\":"
        + " {\"name\": \"%s\", \"type\": \"TABLE\", \"sharedAs\": \"%s\"}}]}"
            .formatted(name, sharedAs);
  }

  /** {@code credentials} read the table's metadata, and can't write under its location. */
  private static void assertReadsButCannotWrite(
      StorageCredentials credentials, String metadataLocation) {
    Map<String, String> values = credentials.credentials();
    assertEquals(s3Endpoint, values.get(StorageCredentials.ENDPOINT));
    assertEquals("true", values.get(StorageCredentials.PATH_STYLE_ACCESS));
    assertReadsButCannotWrite(
        AwsSessionCredentials.create(
            values.get(StorageCredentials.ACCESS_KEY_ID),
            values.get(StorageCredentials.SECRET_ACCESS_KEY),
            values.get(StorageCredentials.SESSION_TOKEN)),
        metadataLocation);
  }

  private static void assertReadsButCannotWrite(
      AwsCredentials credentials, String metadataLocation) {
    try (S3Client s3 = s3(credentials, true)) {
      URI metadata = URI.create(metadataLocation);
      byte[] read =
          s3.getObjectAsBytes(b -> b.bucket(metadata.getHost()).key(key(metadataLocation)))
              .asByteArray();
      assertTrue(read.length > 0);
      S3Exception refused =
          assertThrows(
              S3Exception.class,
              () ->
                  s3.putObject(
                      b -> b.bucket(BUCKET).key(key(LOCATION) + "/data/forged.txt"),
                      RequestBody.fromString("forged")));
      assertEquals(403, refused.statusCode(), refused.getMessage());
    }
  }

  /** A connector as the server builds one, for {@code principal} with {@code role} as scope. */
  private static PolarisCatalogConnector connector(String principal, String role) {
    return connector(principal, role, Map.of());
  }

  private static PolarisCatalogConnector connector(
      String principal, String role, Map<String, String> settings) {
    return PolarisCatalogConnector.create(
        PolarisConfig.from(new ServerProperties(settings(principal, role, settings))));
  }

  /** The server's settings for Polaris, as {@code principal} with {@code role} as its scope. */
  private static Properties settings(String principal, String role, Map<String, String> settings) {
    Properties properties = new Properties();
    properties.setProperty("catalog.type", "polaris");
    properties.setProperty("catalog.polaris.uri", polarisUri);
    properties.setProperty("catalog.polaris.realm", "POLARIS");
    properties.setProperty("catalog.polaris.client-id", clientIds.get(principal));
    properties.setProperty("catalog.polaris.client-secret", clientSecrets.get(principal));
    properties.setProperty("catalog.polaris.scope", "PRINCIPAL_ROLE:" + role);
    properties.setProperty("catalog.polaris.roles.provider", "opensharing_provider");
    properties.setProperty("catalog.polaris.roles.create-share", "opensharing_provider");
    properties.setProperty("catalog.polaris.roles.create-recipient", "opensharing_provider");
    properties.setProperty("catalog.polaris.roles.use-share", "share_reader");
    properties.setProperty("catalog.polaris.roles.use-recipient", "recipient_reader");
    settings.forEach(properties::setProperty);
    return properties;
  }

  /** Whether the server's connector grants {@code privilege} to {@code token}'s principal. */
  private static boolean holds(String token, Privilege privilege) {
    try {
      server.authorize(as(token), privilege);
      return true;
    } catch (CatalogAuthorizationException refused) {
      return false;
    }
  }

  /** A provider's own request with {@code token}, as the provider API authorizes it. */
  private static AuthContext as(String token) {
    return new AuthContext("opensharing-server", new UserContext(null, token, null));
  }

  private static String tokenOf(String principal, String scope) {
    return new PolarisClient(URI.create(polarisUri), "POLARIS")
        .clientCredentials(clientIds.get(principal), clientSecrets.get(principal), scope)
        .value();
  }

  private static void principalWithRole(String principal, String role) throws Exception {
    JsonNode created =
        asRoot(
            "POST",
            MANAGEMENT + "/principals",
            "{\"principal\": {\"name\": \"%s\"}}".formatted(principal));
    clientIds.put(principal, created.path("credentials").path("clientId").asText());
    clientSecrets.put(principal, created.path("credentials").path("clientSecret").asText());
    assignRole(principal, role);
  }

  private static void assignRole(String principal, String role) throws Exception {
    asRoot(
        "POST",
        MANAGEMENT + "/principal-roles",
        "{\"principalRole\": {\"name\": \"%s\"}}".formatted(role));
    asRoot(
        "PUT",
        MANAGEMENT + "/principals/" + principal + "/principal-roles",
        "{\"principalRole\": {\"name\": \"%s\"}}".formatted(role));
  }

  /** Gives {@code principalRole} a new catalog role in sales that holds {@code grants}. */
  private static void catalogRole(String principalRole, String catalogRole, String... grants)
      throws Exception {
    asRoot(
        "POST",
        MANAGEMENT + "/catalogs/sales/catalog-roles",
        "{\"catalogRole\": {\"name\": \"%s\"}}".formatted(catalogRole));
    for (String grant : grants) {
      grant(catalogRole, grant);
    }
    asRoot(
        "PUT",
        MANAGEMENT + "/principal-roles/" + principalRole + "/catalog-roles/sales",
        "{\"catalogRole\": {\"name\": \"%s\"}}".formatted(catalogRole));
  }

  private static void grant(String catalogRole, String grant) throws Exception {
    asRoot(
        "PUT",
        MANAGEMENT + "/catalogs/sales/catalog-roles/" + catalogRole + "/grants",
        "{\"grant\": " + grant + "}");
  }

  private static String readsNamespace(String namespace) {
    return "{\"type\": \"namespace\", \"namespace\": [\"%s\"], \"privilege\": \"TABLE_READ_DATA\"}"
        .formatted(namespace);
  }

  /** Creates {@code namespace}, unless it exists, and the table {@code name} in it, as root. */
  private static void table(String namespace, String name) throws Exception {
    if (!namespaces.contains(namespace)) {
      asRoot("POST", CATALOG + "/namespaces", "{\"namespace\": [\"%s\"]}".formatted(namespace));
      namespaces.add(namespace);
    }
    asRoot("POST", CATALOG + "/namespaces/" + namespace + "/tables", tableJson(name));
  }

  private static String tableJson(String name) {
    return """
           {"name": "%s", "schema": {"type": "struct", "schema-id": 0, "fields": [
             {"id": 1, "name": "id", "required": true, "type": "long"},
             {"id": 2, "name": "budget", "required": false, "type": "double"}]}}
           """
        .formatted(name);
  }

  /** Polaris's answer to {@code body} sent as root, which must be a success. */
  private static JsonNode asRoot(String method, String path, String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(polarisUri + path))
            .header("Authorization", "Bearer " + rootToken)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .method(method, BodyPublishers.ofString(body))
            .build();
    HttpResponse<String> response = HTTP.send(request, BodyHandlers.ofString());
    if (response.statusCode() / 100 != 2) {
      throw new AssertionError(
          method + " " + path + " answered " + response.statusCode() + ": " + response.body());
    }
    return response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
  }

  /** Calls floci's IAM as the deployer, signed as the AWS SDK's IAM client signs its calls. */
  private static void iam(String action, String... parameters) throws Exception {
    StringJoiner form = new StringJoiner("&");
    form.add("Action=" + action).add("Version=2010-05-08");
    for (int i = 0; i < parameters.length; i += 2) {
      form.add(parameters[i] + "=" + URLEncoder.encode(parameters[i + 1], UTF_8));
    }
    String body = form.toString();
    SignedRequest signed =
        AwsV4HttpSigner.create()
            .sign(
                r ->
                    r.identity(AwsCredentialsIdentity.create(DEPLOYER_KEY, DEPLOYER_KEY))
                        .request(
                            SdkHttpRequest.builder()
                                .method(SdkHttpMethod.POST)
                                .uri(URI.create(s3Endpoint + "/"))
                                .putHeader(
                                    "Content-Type",
                                    "application/x-www-form-urlencoded; charset=utf-8")
                                .build())
                        .payload(ContentStreamProvider.fromUtf8String(body))
                        .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "iam")
                        .putProperty(AwsV4HttpSigner.REGION_NAME, REGION));
    HttpRequest.Builder request =
        HttpRequest.newBuilder(signed.request().getUri()).POST(BodyPublishers.ofString(body));
    // The JDK sends Host and Content-Length itself, with the values that were signed.
    signed
        .request()
        .forEachHeader(
            (name, values) -> {
              if (!name.equalsIgnoreCase("Host") && !name.equalsIgnoreCase("Content-Length")) {
                values.forEach(value -> request.header(name, value));
              }
            });
    HttpResponse<String> response = HTTP.send(request.build(), BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new AssertionError(
          "IAM " + action + " answered " + response.statusCode() + ": " + response.body());
    }
  }

  private static S3Client s3(AwsCredentials credentials, boolean pathStyle) {
    return S3Client.builder()
        .endpointOverride(URI.create(s3Endpoint))
        .forcePathStyle(pathStyle)
        .region(Region.of(REGION))
        .credentialsProvider(StaticCredentialsProvider.create(credentials))
        .build();
  }

  /** The object key of an {@code s3://bucket/key} location. */
  private static String key(String location) {
    return URI.create(location).getPath().substring(1);
  }

  private static <T> T only(List<T> items) {
    assertEquals(1, items.size(), items.toString());
    return items.get(0);
  }

  private static final class ContainerLogs
      implements TestExecutionExceptionHandler, LifecycleMethodExecutionExceptionHandler {

    private final AtomicBoolean printed = new AtomicBoolean();

    @Override
    public void handleTestExecutionException(ExtensionContext context, Throwable failure)
        throws Throwable {
      print();
      throw failure;
    }

    @Override
    public void handleBeforeAllMethodExecutionException(ExtensionContext context, Throwable failure)
        throws Throwable {
      print();
      throw failure;
    }

    private void print() {
      if (printed.compareAndSet(false, true)) {
        System.err.println("=== Polaris logs ===\n" + POLARIS.getLogs());
        System.err.println("=== floci logs ===\n" + FLOCI.getLogs());
      }
    }
  }
}
