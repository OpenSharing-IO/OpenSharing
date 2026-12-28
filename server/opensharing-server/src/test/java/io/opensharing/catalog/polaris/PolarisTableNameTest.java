package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PolarisTableNameTest {

  @Test
  void readsTheCatalogNamespaceAndTable() {
    assertEquals(
        new PolarisTableName("sales", List.of("marketing"), "campaigns"),
        PolarisTableName.parse("sales.marketing.campaigns").orElseThrow());
  }

  @Test
  void readsEveryLevelOfANestedNamespace() {
    assertEquals(
        new PolarisTableName("sales", List.of("eu", "marketing"), "campaigns"),
        PolarisTableName.parse("sales.eu.marketing.campaigns").orElseThrow());
  }

  @Test
  void readsAPartInBackticksWithItsDots() {
    assertEquals(
        new PolarisTableName("sales", List.of("eu"), "marketing.campaigns"),
        PolarisTableName.parse("sales.eu.`marketing.campaigns`").orElseThrow());
    assertEquals(
        new PolarisTableName("sales.eu", List.of("q1.2026"), "campaigns"),
        PolarisTableName.parse("`sales.eu`.`q1.2026`.campaigns").orElseThrow());
  }

  @Test
  void namesNoTableWithoutACatalogNamespaceAndTable() {
    for (String name :
        List.of(
            "campaigns",
            "marketing.campaigns",
            "sales..campaigns",
            ".a.b",
            "a.b.",
            "a.b.``",
            "`a.b`.c")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void namesNoTableWithAStrayBacktick() {
    for (String name : List.of("sales.eu.`campaigns", "sales.eu.`marketing`x", "sales.e`u.t")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void namesNoTableWithAPartOfDotsAlone() {
    for (String name : List.of("sales.`..`.campaigns", "`..`.marketing.campaigns", "sales.`.`.t")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void namesNoTableWithAControlCharacterInAPart() {
    for (String name : List.of("sales.eu\u001fmarketing.campaigns", "sales.`eu\nmarketing`.t")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void joinsTheNamespacesLevelsWithTheUnitSeparator() {
    assertEquals(
        "/sales/namespaces/eu%1Fmarketing/tables/campaigns",
        PolarisTableName.parse("sales.eu.marketing.campaigns").orElseThrow().path());
  }

  @Test
  void encodesEachPartAsOnePathSegment() {
    assertEquals(
        "/my%20sales/namespaces/q1%2B2/tables/a%2Fb%23c.d",
        new PolarisTableName("my sales", List.of("q1+2"), "a/b#c.d").path());
  }
}
