package io.opensharing.asset.table;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.exception.CatalogException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageLocationsTest {

  @Test
  void prefixCoversItselfAndLocationsBelowItIgnoringTrailingSlashes() {
    for (String prefix : new String[] {"s3://bucket/table/", "s3://bucket/table"}) {
      assertTrue(StorageLocations.covers(prefix, "s3://bucket/table"));
      assertTrue(StorageLocations.covers(prefix, "s3://bucket/table/"));
      assertTrue(StorageLocations.covers(prefix, "s3://bucket/table/_delta_log/"));
      assertFalse(StorageLocations.covers(prefix, "s3://bucket/table2"));
      assertFalse(StorageLocations.covers(prefix, "s3://bucket/"));
    }
    assertFalse(StorageLocations.covers("", "s3://bucket/table"));
  }

  @Test
  void sameLocationIgnoringTrailingSlashes() {
    assertTrue(StorageLocations.same("s3://bucket/table", "s3://bucket/table//"));
    assertFalse(StorageLocations.same("s3://bucket/table", "s3://bucket/table2"));
  }

  @Test
  void comparesALongRunOfSlashesInLinearTime() {
    String slashes = "s3://bucket/table" + "/".repeat(1_000_000);
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          assertFalse(StorageLocations.same(slashes + "x", "s3://bucket/table"));
          assertTrue(StorageLocations.same(slashes, "s3://bucket/table"));
        });
  }

  @Test
  void icebergPathsCompareEquivalentLocalLocationsAsEqual(@TempDir Path tables) {
    // Path.toUri() and File.toURI() spell the same directory differently.
    String root = tables.toUri().toString();
    String metadata = tables.toFile().toURI() + "trips/metadata/v1.json";
    assertTrue(root.startsWith("file:///"));
    assertTrue(metadata.startsWith("file:/") && !metadata.startsWith("file:///"));
    // Both, and the bare path, compare as the same local tree.
    assertTrue(
        StorageLocations.covers(
            StorageLocations.icebergPath(root), StorageLocations.icebergPath(metadata)));
    assertTrue(
        StorageLocations.covers(
            StorageLocations.icebergPath(tables.toString()),
            StorageLocations.icebergPath(metadata)));
    // A path that climbs out of the directory is not under it.
    assertFalse(
        StorageLocations.covers(
            StorageLocations.icebergPath(root + "trips/"),
            StorageLocations.icebergPath(root + "trips/../elsewhere/v1.json")));
  }

  @Test
  void rejectsAMalformedLocalLocationAsACatalogFailure() {
    assertThrows(CatalogException.class, () -> StorageLocations.icebergPath("file:relative/x"));
  }

  @Test
  void r2CredentialsCoverOnlyTheirOwnAccount() {
    String accountA = "r2://bucket@a.r2.cloudflarestorage.com/t/";
    // The same account covers its own table.
    assertTrue(
        StorageLocations.credentialCovers("r2://bucket@a.r2.cloudflarestorage.com/", accountA));
    // Another account's bucket of the same name does not.
    assertFalse(
        StorageLocations.credentialCovers("r2://bucket@b.r2.cloudflarestorage.com/t/", accountA));
    // An s3:// prefix, as Iceberg addresses R2, names no account and covers by bucket and key.
    assertTrue(StorageLocations.credentialCovers("s3://bucket/t/", accountA));
    // But an R2 prefix doesn't cover an S3 table's location of the same bucket and key.
    assertFalse(
        StorageLocations.credentialCovers(
            "r2://bucket@a.r2.cloudflarestorage.com/t/", "s3://bucket/t/x/"));
  }

  @Test
  void icebergPathsUnderAnR2LocationAreInItsOwnAccount() {
    String root = "r2://bucket@a.r2.cloudflarestorage.com/t/";
    // Iceberg writes an R2 table's metadata at s3:// paths, which name no account.
    assertTrue(StorageLocations.icebergCovers(root, "s3://bucket/t/metadata/v1.json"));
    assertTrue(
        StorageLocations.icebergCovers(
            root, "r2://bucket@a.r2.cloudflarestorage.com/t/metadata/v1.json"));
    // A path in another account's bucket of the same name is not under the table's location.
    assertFalse(
        StorageLocations.icebergCovers(
            root, "r2://bucket@b.r2.cloudflarestorage.com/t/metadata/v1.json"));
    // Nor is an R2 path under an S3 table's location of the same bucket and key.
    assertFalse(
        StorageLocations.icebergCovers(
            "s3://bucket/t/", "r2://bucket@a.r2.cloudflarestorage.com/t/metadata/v1.json"));
  }

  @Test
  void azureLocationsWithAndWithoutTlsAreTheSame() {
    // abfs and abfss, like wasb and wasbs, differ only in whether requests use TLS.
    assertTrue(
        StorageLocations.credentialCovers(
            "abfs://c@acct.dfs.core.windows.net/", "abfss://c@acct.dfs.core.windows.net/t/"));
    assertTrue(
        StorageLocations.credentialCovers(
            "abfss://c@acct.dfs.core.windows.net/", "abfs://c@acct.dfs.core.windows.net/t/"));
    assertTrue(
        StorageLocations.credentialCovers(
            "wasb://c@acct.blob.core.windows.net/", "wasbs://c@acct.blob.core.windows.net/t/"));
  }

  @Test
  void wasbLocationsAreTheirAccountsDataLakeLocations() {
    // Iceberg reads WASB paths through the Data Lake APIs, at the account's Data Lake host.
    assertEquals(
        "abfss://c@acct.dfs.core.windows.net/t/",
        StorageLocations.icebergPath("wasbs://c@acct.blob.core.windows.net/t/"));
    assertTrue(
        StorageLocations.credentialCovers(
            "wasbs://c@acct.blob.core.windows.net/", "abfss://c@acct.dfs.core.windows.net/t/"));
    // At another host, a WASB location is only its wasbs form.
    assertEquals(
        "wasbs://c@blobs.example.com/t/",
        StorageLocations.icebergPath("wasb://c@blobs.example.com/t/"));
  }

  @Test
  void abfssCoversNoWasbLocation() {
    String wasb = "wasbs://c@acct.blob.core.windows.net/t/";
    String abfss = "abfss://c@acct.dfs.core.windows.net/t/";
    // A WASB table's paths can be abfss ones, but a WASB path is not under an abfss location.
    assertTrue(StorageLocations.icebergCovers(wasb, abfss + "metadata/v1.json"));
    assertFalse(StorageLocations.icebergCovers(abfss, wasb + "metadata/v1.json"));
    // Iceberg looks a WASB path's token up by the Blob host, and an abfss credential has none.
    assertTrue(StorageLocations.credentialCovers(wasb, wasb));
    assertFalse(StorageLocations.credentialCovers(abfss, wasb));
  }

  @Test
  void rootCredentialIsTheMostSpecificCoveringOne() {
    List<String> prefixes = List.of("s3://bucket/", "s3://other/x/y/z/", "s3://bucket/t/");
    // The table's own credential, not the longer one elsewhere or the bucket-wide one.
    assertEquals(2, StorageLocations.rootCredential(prefixes, "s3://bucket/t/", false));
    assertEquals(2, StorageLocations.rootCredential(prefixes, "s3://bucket/t/", true));
    // None covers a table in another bucket.
    assertEquals(-1, StorageLocations.rootCredential(prefixes, "s3://moved/t/", true));
  }

  @Test
  void rootCredentialSeesARecordedRootStaleAfterAMoveInTheSameBucket() {
    // The table moved from s3://bucket/old/ to s3://bucket/new/; the catalog also vends the bucket.
    List<String> prefixes = List.of("s3://bucket/new/", "s3://bucket/");
    // The bucket-wide credential still covers the recorded root, but it is not the table's.
    assertEquals(-1, StorageLocations.rootCredential(prefixes, "s3://bucket/old/", true));
    // For a current root, such as loadTable's, the bucket-wide credential covers it.
    assertEquals(1, StorageLocations.rootCredential(prefixes, "s3://bucket/old/", false));
    // An R2 bucket-wide credential still sees a table moved to a prefix vended in s3:// form.
    assertEquals(
        -1,
        StorageLocations.rootCredential(
            List.of("r2://bucket@a.r2.cloudflarestorage.com/", "s3://bucket/new/"),
            "r2://bucket@a.r2.cloudflarestorage.com/old/",
            true));
    // R2 accounts count: another account's bucket of the same name covers nothing.
    assertEquals(
        -1,
        StorageLocations.rootCredential(
            List.of("r2://bucket@b.r2.cloudflarestorage.com/t/"),
            "r2://bucket@a.r2.cloudflarestorage.com/t/",
            true));
  }

  @Test
  void icebergPathsUseTheR2BucketsS3Path() {
    // Preserve Hadoop path characters without URI parsing or encoding.
    assertEquals(
        "s3://bucket/table with space%/",
        StorageLocations.icebergPath(
            "r2://bucket@account.r2.cloudflarestorage.com/table with space%/"));
    // A bucket-root credential also has an S3 prefix.
    assertEquals(
        "s3://bucket/",
        StorageLocations.icebergPath("r2://bucket@account.r2.cloudflarestorage.com"));
    // Other storage schemes remain unchanged.
    assertEquals(
        "abfss://container@account.dfs.core.windows.net/table/",
        StorageLocations.icebergPath("abfss://container@account.dfs.core.windows.net/table/"));
    // Metadata written by Iceberg is covered by the catalog's R2 table root.
    assertTrue(
        StorageLocations.covers(
            StorageLocations.icebergPath("r2://bucket@account.r2.cloudflarestorage.com/t/"),
            StorageLocations.icebergPath("s3://bucket/t/metadata/v1.json")));
    // Normalizing schemes must not loosen directory boundaries.
    assertFalse(
        StorageLocations.covers(
            StorageLocations.icebergPath("r2://bucket@account.r2.cloudflarestorage.com/t/"),
            StorageLocations.icebergPath("s3://bucket/two/metadata/v1.json")));
  }

  @Test
  void rejectsAMalformedR2LocationAsACatalogFailure() {
    // An R2 location without bucket@account is a catalog error rather than an unchecked one.
    assertThrows(
        CatalogException.class, () -> StorageLocations.icebergPath("r2://no-account/table/"));
  }

  @Test
  void icebergPathsCompareS3AliasesAsS3() {
    // Spark's Hadoop file IO writes s3a:// paths for a table the catalog reports at s3://.
    assertEquals("s3://bucket/t/m.json", StorageLocations.icebergPath("s3a://bucket/t/m.json"));
    // s3n and an upper-case scheme compare the same way.
    assertEquals("s3://bucket/t/", StorageLocations.icebergPath("S3N://bucket/t/"));
    // So an s3:// table location covers metadata written at s3a://.
    assertTrue(
        StorageLocations.covers(
            StorageLocations.icebergPath("s3://bucket/t/"),
            StorageLocations.icebergPath("s3a://bucket/t/metadata/v1.json")));
  }
}
