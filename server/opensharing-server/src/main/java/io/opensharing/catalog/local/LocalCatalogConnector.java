package io.opensharing.catalog.local;

import com.azure.storage.common.StorageSharedKeyCredential;
import com.azure.storage.common.sas.SasProtocol;
import com.azure.storage.file.datalake.DataLakeFileSystemClientBuilder;
import com.azure.storage.file.datalake.sas.DataLakeServiceSasSignatureValues;
import com.azure.storage.file.datalake.sas.PathSasPermission;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.CredentialAccessBoundary;
import com.google.auth.oauth2.DownscopedCredentials;
import com.google.auth.oauth2.GoogleCredentials;
import io.opensharing.asset.table.StorageLocations;
import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.AssetLocation;
import io.opensharing.catalog.AssetPage;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.DataSourceFormat;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.catalog.TableProperties;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.StsClientBuilder;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.Credentials;

/**
 * File-backed catalog for local testing: YAML lookup and placeholder, environment or STS
 * credentials.
 */
public final class LocalCatalogConnector implements CatalogConnector {

  public static final String NAME = "local";

  private static final Logger log = LoggerFactory.getLogger(LocalCatalogConnector.class);
  private static final Duration DEFAULT_TTL = Duration.ofHours(1);
  private static final Duration MIN_STS_TTL =
      Duration.ofSeconds(LocalCatalogFile.MIN_STS_TTL_SECONDS);
  private static final String DEFAULT_STS_REGION = "us-east-1";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern URI_SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:");
  private static final String CLOUD_PLATFORM_SCOPE =
      "https://www.googleapis.com/auth/cloud-platform";
  private static final char[] ALPHANUMERIC =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

  private final Map<String, LocalCatalogFile.Asset> assetsByIdentifier;
  private final List<LocalCatalogFile.Principal> principals;
  private final List<String> adminUserIds;
  private final LocalCatalogFile.Credentials credentials;
  private final StsClient sts;
  private final SecureRandom random = new SecureRandom();

  public LocalCatalogConnector(LocalCatalogFile file) {
    this.credentials = file.credentials();
    this.sts =
        credentials.mode() == LocalCatalogFile.CredentialMode.STS ? stsClient(credentials) : null;
    this.principals = file.principals();
    this.adminUserIds = file.adminUserIds();
    this.assetsByIdentifier =
        file.assets().stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    asset -> key(asset.type(), asset.identifier()),
                    asset -> asset,
                    (a, b) -> {
                      throw new CatalogException(
                          "duplicate asset '" + b.identifier() + "' in local catalog file");
                    }));
    if (credentials.mode() == LocalCatalogFile.CredentialMode.FAKE) {
      log.warn(
          "Local catalog connector is vending placeholder {} credentials that grant no access to "
              + "real storage. Use a real catalog connector for anything but local testing.",
          credentials.provider());
    }
  }

  @Override
  public String name() {
    return NAME;
  }

  /**
   * An Iceberg table with a {@code metadataLocation} also gets the metadata JSON in that local
   * file, and read credentials for its location when {@code options} asks for them.
   */
  @Override
  public ResolvedAsset resolveAsset(Asset lookup, ResolveOptions options, AuthContext auth) {
    LocalCatalogFile.Asset asset = requireAsset(lookup, auth);
    if (asset.type() != AssetType.TABLE
        || DataSourceFormat.fromWireName(asset.format()) != DataSourceFormat.ICEBERG
        || asset.metadataLocation() == null
        || asset.metadataLocation().isBlank()) {
      return resolved(asset);
    }
    String metadata = readMetadata(asset);
    List<StorageCredentials> readCredentials =
        options.readCredentials()
            ? List.of(
                mintReadCredentials(
                    requireStorageLocation(asset.storageLocation(), asset.identifier()),
                    configuredTtl()))
            : List.of();
    return resolved(asset, metadata, readCredentials);
  }

  /**
   * The metadata JSON in the local file at an Iceberg table's {@code metadataLocation}: a {@code
   * file:} URI or a bare path.
   */
  private static String readMetadata(LocalCatalogFile.Asset asset) {
    String location = asset.metadataLocation();
    try {
      // A bare path need not be a legal URI, so only a location with a scheme is parsed as one.
      boolean hasScheme = URI_SCHEME.matcher(location).lookingAt();
      return Files.readString(hasScheme ? Path.of(URI.create(location)) : Path.of(location));
    } catch (IOException | RuntimeException failed) {
      throw new CatalogException(
          "failed to read the Iceberg metadata of '"
              + asset.identifier()
              + "' at '"
              + asset.metadataLocation()
              + "': "
              + failed.getMessage(),
          failed);
    }
  }

  /**
   * Tables whose identifier is this schema plus one more dotted segment, sorted by identifier. The
   * whole listing is in memory, so a page token is just the offset of the page's first table.
   */
  @Override
  public AssetPage listChildren(Asset parent, int maxResults, String pageToken, AuthContext auth) {
    if (maxResults <= 0) {
      throw new IllegalArgumentException("maxResults must be positive");
    }
    if (parent.type() != AssetType.SCHEMA) {
      throw new UnsupportedAssetTypeException(
          "the " + NAME + " catalog only lists the contents of a SCHEMA, not a " + parent.type());
    }
    requireAsset(parent, auth);
    String prefix = parent.fullName().toLowerCase(Locale.ROOT) + ".";
    List<ResolvedAsset> children =
        assetsByIdentifier.values().stream()
            .filter(asset -> asset.type() == AssetType.TABLE)
            .filter(asset -> isChildOf(asset.identifier(), prefix))
            .filter(asset -> allows(asset, auth))
            .sorted(Comparator.comparing(asset -> asset.identifier().toLowerCase(Locale.ROOT)))
            .map(LocalCatalogConnector::resolved)
            .toList();
    int start = offset(pageToken, children.size());
    int end = (int) Math.min((long) start + maxResults, children.size());
    return new AssetPage(
        children.subList(start, end), end < children.size() ? Integer.toString(end) : null);
  }

  private static int offset(String pageToken, int size) {
    if (pageToken == null) {
      return 0;
    }
    try {
      int offset = Integer.parseInt(pageToken);
      if (offset >= 0 && offset <= size) {
        return offset;
      }
    } catch (NumberFormatException ignored) {
      // Reported below like any other token this connector did not issue.
    }
    throw new IllegalArgumentException("pageToken is invalid");
  }

  private static boolean isChildOf(String identifier, String schemaPrefix) {
    String folded = identifier.toLowerCase(Locale.ROOT);
    return folded.startsWith(schemaPrefix)
        && !folded.substring(schemaPrefix.length()).contains(".");
  }

  private static ResolvedAsset resolved(LocalCatalogFile.Asset asset) {
    return resolved(asset, null, List.of());
  }

  private static ResolvedAsset resolved(
      LocalCatalogFile.Asset asset, String metadata, List<StorageCredentials> readCredentials) {
    return ResolvedAsset.builder(asset.type(), asset.identifier())
        .catalogAssetId(catalogAssetId(asset))
        .location(new AssetLocation(asset.storageLocation(), asset.auxiliaryLocations()))
        .additionalProperties(
            asset.type() == AssetType.TABLE
                ? new TableProperties(
                    DataSourceFormat.fromWireName(asset.format()),
                    asset.metadataLocation(),
                    metadata,
                    readCredentials,
                    asset.attributes())
                : null)
        .build();
  }

  private static String catalogAssetId(LocalCatalogFile.Asset asset) {
    return asset.catalogAssetId() != null ? asset.catalogAssetId() : asset.identifier();
  }

  /**
   * Empty {@code shareableBy} means anyone; otherwise it lists user ids. The user name is display
   * only and never grants access.
   */
  private static boolean allows(LocalCatalogFile.Asset asset, AuthContext auth) {
    if (asset.shareableBy().isEmpty()) {
      return true;
    }
    UserContext user = auth == null ? null : auth.user();
    return user != null && asset.shareableBy().contains(user.userId());
  }

  private LocalCatalogFile.Asset requireAsset(Asset lookup, AuthContext auth) {
    LocalCatalogFile.Asset asset = assetsByIdentifier.get(key(lookup.type(), lookup.fullName()));
    if (asset == null) {
      throw new AssetNotFoundException(lookup);
    }
    if (!allows(asset, auth)) {
      throw new AssetAccessDeniedException(lookup, auth == null ? null : auth.user());
    }
    return asset;
  }

  @Override
  public List<StorageCredentials> getStorageCredentials(
      CredentialRequest request, AuthContext auth) {
    Asset lookup = new Asset(request.assetType(), request.assetFullName());
    LocalCatalogFile.Asset asset = requireAsset(lookup, auth);
    if (request.catalogAssetId() != null
        && !request.catalogAssetId().equals(catalogAssetId(asset))) {
      // The name now belongs to another asset than the one the caller resolved.
      throw new AssetNotFoundException(lookup);
    }
    String location = request.storageLocation();
    if (location == null || location.isBlank()) {
      location = asset.storageLocation();
    }
    location = requireStorageLocation(location, request.assetFullName());
    if (!covers(asset, location)) {
      throw new CatalogException(
          "storage location '"
              + location
              + "' is not part of asset '"
              + request.assetFullName()
              + "'");
    }
    return List.of(
        mintReadCredentials(location, request.ttl() != null ? request.ttl() : configuredTtl()));
  }

  private static String requireStorageLocation(String location, String fullName) {
    if (location == null || location.isBlank()) {
      throw new CatalogException(
          "asset '" + fullName + "' has no storage location to scope credentials to");
    }
    return location;
  }

  /** Credentials for {@code location} that last {@code ttl}, as the catalog file configures. */
  private StorageCredentials mintReadCredentials(String location, Duration ttl) {
    Instant expiration = Instant.now().plus(ttl);
    if (credentials.mode() == LocalCatalogFile.CredentialMode.ENV) {
      return envCredentials(location, expiration);
    }
    if (credentials.mode() == LocalCatalogFile.CredentialMode.STS) {
      return stsCredentials(location, ttl);
    }
    CloudProvider provider = credentials.provider();
    return new StorageCredentials(location, provider, fakeValues(provider, expiration), expiration);
  }

  /** Principals listed in {@code adminUserIds} come back marked as admins. */
  @Override
  public UserContext authorize(AuthContext auth, Privilege privilege) {
    if (principals.isEmpty()) {
      throw new UnsupportedOperationException(
          "the " + NAME + " catalog has no principals configured to authorize");
    }
    String token = auth == null || auth.user() == null ? null : auth.user().userAuthToken();
    if (token == null || token.isBlank()) {
      throw new CatalogAuthenticationException("missing bearer token");
    }
    LocalCatalogFile.Principal principal =
        principals.stream()
            .filter(candidate -> token.equals(candidate.bearerToken()))
            .findFirst()
            .orElseThrow(() -> new CatalogAuthenticationException("invalid bearer token"));
    if (privilege != null && !principal.privileges().contains(privilege)) {
      throw new CatalogAuthorizationException(
          "user '" + principal.userId() + "' does not hold " + privilege);
    }
    return new UserContext(
        principal.userId(),
        principal.bearerToken(),
        principal.userName(),
        adminUserIds.contains(principal.userId()));
  }

  private static boolean covers(LocalCatalogFile.Asset asset, String location) {
    if (location.equals(asset.storageLocation())) {
      return true;
    }
    return asset.auxiliaryLocations().contains(location);
  }

  private Duration configuredTtl() {
    Integer seconds = credentials.ttlSeconds();
    return seconds == null ? DEFAULT_TTL : Duration.ofSeconds(seconds);
  }

  /**
   * Credentials minted from the environment, in the form a production catalog vends: AWS keys, an
   * Azure SAS token, or a Google OAuth token.
   */
  private static StorageCredentials envCredentials(String location, Instant expiration) {
    CloudProvider provider = providerFor(location);
    return switch (provider) {
      case AWS, R2 -> new StorageCredentials(location, provider, awsEnvValues(), expiration);
      case AZURE ->
          new StorageCredentials(
              location,
              provider,
              Map.of(StorageCredentials.SAS_TOKEN, directorySas(location, expiration)),
              expiration);
      case GCP -> googleCredentials(location, expiration);
    };
  }

  /**
   * Read and list credentials for the location's prefix and everything under it, minted with
   * AssumeRole and a session policy. The prefix ends at a {@code /}, so {@code vol1} does not reach
   * {@code vol10}. An S3-compatible store is addressed path-style, in us-east-1 unless configured.
   */
  private StorageCredentials stsCredentials(String location, Duration ttl) {
    if (providerFor(location) != CloudProvider.AWS) {
      throw new CatalogException(
          "local catalog credentials.mode is STS but '" + location + "' is not an S3 location");
    }
    String[] bucketAndDirectory = bucketAndDirectory(location);
    String bucket = bucketAndDirectory[0];
    String path = bucketAndDirectory[1];
    if (path.contains("*") || path.contains("?")) {
      throw new CatalogException(
          "cannot scope STS credentials to '" + location + "': IAM reads '*' and '?' as wildcards");
    }
    String prefix = path + "/";
    Duration duration = ttl.compareTo(MIN_STS_TTL) < 0 ? MIN_STS_TTL : ttl;
    AssumeRoleResponse response;
    try {
      response =
          sts.assumeRole(
              request ->
                  request
                      .roleArn(credentials.roleArn())
                      .roleSessionName("opensharing-" + randomString(16))
                      .durationSeconds((int) duration.toSeconds())
                      .policy(readPolicy(bucket, prefix)));
    } catch (SdkException e) {
      throw new CatalogException("STS refused to mint credentials for '" + location + "'", e);
    }
    Credentials minted = response.credentials();
    Map<String, String> values = new LinkedHashMap<>();
    values.put(StorageCredentials.ACCESS_KEY_ID, minted.accessKeyId());
    values.put(StorageCredentials.SECRET_ACCESS_KEY, minted.secretAccessKey());
    values.put(StorageCredentials.SESSION_TOKEN, minted.sessionToken());
    if (credentials.endpoint() != null) {
      values.put(StorageCredentials.ENDPOINT, credentials.endpoint());
      values.put(StorageCredentials.PATH_STYLE_ACCESS, "true");
      values.put(StorageCredentials.REGION, stsRegion(credentials));
    } else if (credentials.region() != null) {
      values.put(StorageCredentials.REGION, credentials.region());
    }
    return new StorageCredentials(location, CloudProvider.AWS, values, minted.expiration());
  }

  /** Allows reading objects under {@code prefix} and listing with a prefix under it. */
  static String readPolicy(String bucket, String prefix) {
    ObjectNode policy = JSON.createObjectNode().put("Version", "2012-10-17");
    ArrayNode statements = policy.putArray("Statement");
    ObjectNode read = statements.addObject().put("Effect", "Allow");
    read.putArray("Action").add("s3:GetObject");
    read.putArray("Resource").add("arn:aws:s3:::" + bucket + "/" + prefix + "*");
    ObjectNode list = statements.addObject().put("Effect", "Allow");
    list.putArray("Action").add("s3:ListBucket");
    list.putArray("Resource").add("arn:aws:s3:::" + bucket);
    list.putObject("Condition")
        .putObject("StringLike")
        .putArray("s3:prefix")
        .add(prefix + "*");
    return policy.toString();
  }

  private static Map<String, String> awsEnvValues() {
    Map<String, String> values = new LinkedHashMap<>();
    values.put(StorageCredentials.ACCESS_KEY_ID, requireEnv("AWS_ACCESS_KEY_ID"));
    values.put(StorageCredentials.SECRET_ACCESS_KEY, requireEnv("AWS_SECRET_ACCESS_KEY"));
    String region = firstEnv("AWS_REGION", "AWS_DEFAULT_REGION");
    if (region != null) {
      values.put(StorageCredentials.REGION, region);
    }
    String session = firstEnv("AWS_SESSION_TOKEN");
    if (session != null) {
      values.put(StorageCredentials.SESSION_TOKEN, session);
    }
    return values;
  }

  /**
   * A read and list SAS for the location's directory and everything under it, signed with
   * AZURE_TEST_ACCOUNT_KEY. Directory SAS tokens need a hierarchical namespace account.
   */
  private static String directorySas(String location, Instant expiration) {
    URI uri = URI.create(location);
    String container = uri.getUserInfo();
    String host = uri.getHost();
    if (container == null || host == null || !host.contains(".")) {
      throw new CatalogException(
          "Azure storage location '" + location + "' has no container or account host");
    }
    String account = host.substring(0, host.indexOf('.'));
    DataLakeServiceSasSignatureValues values =
        new DataLakeServiceSasSignatureValues(
                OffsetDateTime.ofInstant(expiration, ZoneOffset.UTC),
                new PathSasPermission().setReadPermission(true).setListPermission(true))
            .setProtocol(SasProtocol.HTTPS_ONLY);
    // Generating a SAS sends no request, so the client gets a transport that refuses them. The
    // directory client comes from the file system client: a builder path counts as one segment
    // in the SAS depth, so the token would not authenticate.
    return new DataLakeFileSystemClientBuilder()
        .httpClient(request -> Mono.error(new UnsupportedOperationException("no requests")))
        .endpoint("https://" + host)
        .fileSystemName(container)
        .credential(new StorageSharedKeyCredential(account, requireEnv("AZURE_TEST_ACCOUNT_KEY")))
        .buildClient()
        .getDirectoryClient(directory(uri, location))
        .generateSas(values);
  }

  /**
   * A Google OAuth token from application default credentials, which read
   * GOOGLE_APPLICATION_CREDENTIALS, downscoped to reading and listing objects under the location.
   * The token's own expiry wins when it comes first.
   */
  private static StorageCredentials googleCredentials(String location, Instant expiration) {
    URI uri = URI.create(location);
    String bucket = uri.getHost();
    if (bucket == null) {
      throw new CatalogException("GCS storage location '" + location + "' has no bucket");
    }
    String directory = directory(uri, location);
    String objects = "projects/_/buckets/" + bucket + "/objects/" + directory;
    String listPrefix = "api.getAttribute('storage.googleapis.com/objectListPrefix', '')";
    CredentialAccessBoundary boundary =
        CredentialAccessBoundary.newBuilder()
            .addRule(
                CredentialAccessBoundary.AccessBoundaryRule.newBuilder()
                    .setAvailableResource("//storage.googleapis.com/projects/_/buckets/" + bucket)
                    .addAvailablePermission("inRole:roles/storage.objectViewer")
                    .setAvailabilityCondition(
                        CredentialAccessBoundary.AccessBoundaryRule.AvailabilityCondition
                            .newBuilder()
                            // List prefixes include the trailing slash so table1 does not
                            // authorize listing table10.
                            .setExpression(
                                "resource.name == '" + objects + "'"
                                    + " || resource.name.startsWith('" + objects + "/')"
                                    + " || " + listPrefix + ".startsWith('" + directory + "/')")
                            .build())
                    .build())
            .build();
    AccessToken token;
    try {
      token =
          DownscopedCredentials.newBuilder()
              .setSourceCredential(
                  GoogleCredentials.getApplicationDefault().createScoped(CLOUD_PLATFORM_SCOPE))
              .setCredentialAccessBoundary(boundary)
              .build()
              .refreshAccessToken();
    } catch (IOException e) {
      throw new CatalogException(
          "Google application default credentials cannot mint an OAuth token", e);
    }
    Instant tokenExpiry =
        token.getExpirationTime() == null ? null : token.getExpirationTime().toInstant();
    return new StorageCredentials(
        location,
        CloudProvider.GCP,
        Map.of(StorageCredentials.OAUTH_TOKEN, token.getTokenValue()),
        tokenExpiry != null && tokenExpiry.isBefore(expiration) ? tokenExpiry : expiration);
  }

  /**
   * The bucket and key of an S3 location without trailing slashes, split literally as the signers
   * do: {@code ?}, {@code #} and {@code %} belong to the key.
   */
  static String[] bucketAndDirectory(String location) {
    String[] bucketAndKey = null;
    try {
      bucketAndKey = StorageLocations.bucketAndKey(location);
    } catch (IllegalStateException e) {
      // No bucket or no key; refused below.
    }
    String directory = bucketAndKey == null ? "" : bucketAndKey[1].replaceAll("/+$", "");
    if (directory.isEmpty()) {
      throw new CatalogException(
          "storage location '"
              + location
              + "' has no bucket and directory to scope credentials to");
    }
    return new String[] {bucketAndKey[0], directory};
  }

  /** The location's path without its leading and trailing slashes. */
  private static String directory(URI uri, String location) {
    String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("^/+|/+$", "");
    if (path.isEmpty()) {
      throw new CatalogException(
          "storage location '" + location + "' has no directory to scope credentials to");
    }
    return path;
  }

  /** Signs with the default AWS credentials chain: environment, system properties or profile. */
  private static StsClient stsClient(LocalCatalogFile.Credentials config) {
    StsClientBuilder builder = StsClient.builder().region(Region.of(stsRegion(config)));
    if (config.endpoint() != null) {
      builder.endpointOverride(URI.create(config.endpoint()));
    }
    return builder.build();
  }

  private static String stsRegion(LocalCatalogFile.Credentials config) {
    return config.region() == null ? DEFAULT_STS_REGION : config.region();
  }

  private static CloudProvider providerFor(String location) {
    String scheme = URI.create(location).getScheme();
    if (scheme == null) {
      throw new CatalogException("storage location '" + location + "' has no URI scheme");
    }
    return switch (scheme.toLowerCase(Locale.ROOT)) {
      case "s3", "s3a" -> CloudProvider.AWS;
      case "abfs", "abfss", "wasb", "wasbs" -> CloudProvider.AZURE;
      case "gs" -> CloudProvider.GCP;
      default ->
          throw new CatalogException(
              "cannot select environment credentials for storage scheme '" + scheme + "'");
    };
  }

  private static String requireEnv(String name) {
    String value = firstEnv(name);
    if (value == null) {
      throw new CatalogException(
          "local catalog credentials.mode is ENV but environment variable '" + name + "' is unset");
    }
    return value;
  }

  private static String firstEnv(String... names) {
    for (String name : names) {
      String value = System.getenv(name);
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return null;
  }

  private Map<String, String> fakeValues(CloudProvider provider, Instant expiration) {
    Map<String, String> values = new HashMap<>();
    switch (provider) {
      case AWS, R2 -> {
        values.put(
            StorageCredentials.ACCESS_KEY_ID,
            "ASIA" + randomString(16).toUpperCase(Locale.ROOT));
        values.put(StorageCredentials.SECRET_ACCESS_KEY, randomString(40));
        values.put(StorageCredentials.SESSION_TOKEN, "local-fake-session-" + randomString(48));
      }
      case AZURE ->
          values.put(
              StorageCredentials.SAS_TOKEN,
              "sv=2024-11-04&se=" + expiration + "&sp=rl&sig=" + randomString(32));
      case GCP ->
          values.put(StorageCredentials.OAUTH_TOKEN, "ya29.local-fake-" + randomString(32));
    }
    return values;
  }

  private String randomString(int length) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(ALPHANUMERIC[random.nextInt(ALPHANUMERIC.length)]);
    }
    return sb.toString();
  }

  private static String key(AssetType type, String identifier) {
    return type + ":" + identifier.toLowerCase(Locale.ROOT);
  }
}
