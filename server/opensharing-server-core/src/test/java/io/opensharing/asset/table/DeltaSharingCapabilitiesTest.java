package io.opensharing.asset.table;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.delta.kernel.internal.actions.Protocol;
import io.opensharing.asset.table.DeltaSharingCapabilities.ResponseFormat;
import io.opensharing.http.ApiException;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DeltaSharingCapabilitiesTest {

  @Test
  void defaultsToParquetWithoutAHeader() {
    assertEquals(ResponseFormat.PARQUET, DeltaSharingCapabilities.choose(null, 1));
    assertEquals(ResponseFormat.PARQUET, DeltaSharingCapabilities.choose("", 1));
    assertEquals(
        "responseformat=parquet", DeltaSharingCapabilities.responded(ResponseFormat.PARQUET));
    assertEquals("responseformat=delta", DeltaSharingCapabilities.responded(ResponseFormat.DELTA));
    assertEquals(
        "responseformat=parquet;includeendstreamaction=true",
        DeltaSharingCapabilities.responded(ResponseFormat.PARQUET, true));
    assertFalse(DeltaSharingCapabilities.includeEndStreamAction(null));
    assertTrue(
        DeltaSharingCapabilities.includeEndStreamAction("includeendstreamaction=true"));
  }

  @Test
  void answersInParquetOnlyForReaderVersion1TablesWhenTheClientAcceptsIt() {
    assertEquals(ResponseFormat.DELTA, DeltaSharingCapabilities.choose("responseformat=delta", 1));
    assertEquals(
        ResponseFormat.PARQUET, DeltaSharingCapabilities.choose("responseformat=parquet", 1));
    assertEquals(
        ResponseFormat.PARQUET,
        DeltaSharingCapabilities.choose("responseFormat=delta,parquet", 1));
    assertEquals(
        ResponseFormat.DELTA,
        DeltaSharingCapabilities.choose(
            "RESPONSEFORMAT=PARQUET,DELTA;readerfeatures=deletionvectors", 3));
    assertEquals(
        ResponseFormat.DELTA, DeltaSharingCapabilities.choose("responseformat=parquet", 2));
    assertEquals(ResponseFormat.DELTA, DeltaSharingCapabilities.choose(null, 3));
  }

  @Test
  void rejectsUnknownFormatsAndIgnoresUnknownKeys() {
    assertThrows(ApiException.class, () -> choose("responseformat=json"));
    assertThrows(ApiException.class, () -> choose("responseformat="));
    assertThrows(ApiException.class, () -> choose("includeendstreamaction=yes"));
    assertEquals(ResponseFormat.PARQUET, choose("not-a-capability"));
    assertEquals(ResponseFormat.PARQUET, choose("unknown=true"));
    assertEquals(ResponseFormat.DELTA, choose("unknown=true;responseformat=delta;=x"));
    assertEquals(ResponseFormat.PARQUET, choose("asyncquery=true"));
    assertEquals(ResponseFormat.DELTA, choose("responseformat=delta;asyncquery=true"));
    assertEquals(ResponseFormat.PARQUET, choose("readerfeatures=notAFeature"));
  }


  @Test
  void refusesS3CompatibleAndR2CredentialsToClientsThatDidNotListThem() {
    TemporaryCredentials aws = credentials(null, null);
    TemporaryCredentials s3Compatible = credentials("https://s3.example.com", null);
    TemporaryCredentials r2 =
        credentials(null, new TemporaryCredentials.R2Credentials("key", "secret", "session"));

    assertDoesNotThrow(() -> DeltaSharingCapabilities.requireStorageType(null, aws));
    assertThrows(
        ApiException.class, () -> DeltaSharingCapabilities.requireStorageType(null, s3Compatible));
    assertThrows(
        ApiException.class,
        () -> DeltaSharingCapabilities.requireStorageType("storagetypes=s3compatible", r2));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireStorageType(
                "responseformat=delta;StorageTypes=R2, S3Compatible", s3Compatible));
    assertDoesNotThrow(
        () -> DeltaSharingCapabilities.requireStorageType("storagetypes=s3compatible,r2", r2));
  }
  private static ResponseFormat choose(String header) {
    return DeltaSharingCapabilities.choose(header, 1);
  }

  @Test
  void queryRequiresReaderFeaturesOnlyFromClientsThatAcceptDelta() {
    Protocol basic = new Protocol(1, 2);
    Protocol columnMapping = new Protocol(2, 5);
    Protocol advanced =
        new Protocol(3, 7, Set.of("columnMapping", "deletionVectors"), Set.of("columnMapping"));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                null, ResponseFormat.PARQUET, basic));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta", ResponseFormat.DELTA, basic));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta;readerfeatures=columnmapping,deletionvectors,newfeature",
                ResponseFormat.DELTA,
                advanced));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta", ResponseFormat.DELTA, columnMapping));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=parquet", ResponseFormat.DELTA, advanced));
    assertDoesNotThrow(
        () -> DeltaSharingCapabilities.requireReaderFeatures(null, ResponseFormat.DELTA, advanced));
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=parquet", ResponseFormat.PARQUET, advanced));
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=parquet", ResponseFormat.PARQUET, columnMapping));
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta", ResponseFormat.DELTA, advanced));
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta;readerfeatures=columnmapping",
                ResponseFormat.DELTA,
                advanced));
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireReaderFeatures(
                "responseformat=delta;readerfeatures=notAFeature",
                ResponseFormat.DELTA,
                advanced));
  }

  @Test
  void refusesColumnMappingToClientsThatDidNotAdvertiseIt() {
    Map<String, String> mapped = Map.of("delta.columnMapping.mode", "name");
    ApiException refused =
        assertThrows(
            ApiException.class,
            () ->
                DeltaSharingCapabilities.requireColumnMappingSupport(
                    "responseformat=parquet", mapped, 3));
    assertEquals(
        "Table features delta.columnMapping.mode are found in table version: 3.",
        refused.getMessage());
    assertThrows(
        ApiException.class,
        () ->
            DeltaSharingCapabilities.requireColumnMappingSupport(
                "responseformat=delta;readerfeatures=deletionVectors", mapped, 3));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireColumnMappingSupport(
                "responseformat=delta;readerfeatures=columnMapping", mapped, 3));
    assertDoesNotThrow(
        () ->
            DeltaSharingCapabilities.requireColumnMappingSupport(
                "responseformat=parquet", Map.of("delta.columnMapping.mode", "none"), 3));
    assertDoesNotThrow(
        () -> DeltaSharingCapabilities.requireColumnMappingSupport(null, Map.of(), 3));
  }

  private static TemporaryCredentials credentials(
      String s3Endpoint, TemporaryCredentials.R2Credentials r2) {
    TemporaryCredentials.AwsTempCredentials aws =
        r2 != null
            ? null
            : new TemporaryCredentials.AwsTempCredentials(
                "key",
                "secret",
                "session",
                s3Endpoint,
                "us-east-1",
                s3Endpoint == null ? null : true);
    return new TemporaryCredentials("s3://bucket/table/", aws, null, null, r2, 0L);
  }
}
