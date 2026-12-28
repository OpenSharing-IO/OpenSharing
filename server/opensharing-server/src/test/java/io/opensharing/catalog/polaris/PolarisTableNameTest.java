package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    // The quoted part has a dot, so its control character is what names no table.
    for (String name : List.of("sales.eu\u001fmarketing.campaigns", "sales.`eu.\nmarketing`.t")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void namesNoTableWithAPartQuotedThatHasNoDot() {
    // So that a table has one full name, which shares compare as a string.
    for (String name :
        List.of("`sales`.eu.campaigns", "sales.`eu`.campaigns", "sales.eu.`campaigns`")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void namesNoTableWithAPartPolarisDoesNotAllow() {
    for (String name :
        List.of(
            "sales.eu.a/b",
            "sales.`eu.a/../b`.t",
            "sales.eu.a\\b",
            "sales.eu.c#d",
            "sales.eu.c+d",
            "sales.eu.c:d",
            "sales.eu. campaigns",
            "sales.`eu.q1 `.t")) {
      assertTrue(PolarisTableName.parse(name).isEmpty(), name);
    }
  }

  @Test
  void refusesToBuildANameThatParseWouldNotRead() {
    for (List<String> namespace :
        List.of(List.<String>of(), List.of(".."), List.of(""), List.of("eu\u001fmarketing"))) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new PolarisTableName("sales", namespace, "campaigns"),
          namespace.toString());
    }
    for (String[] parts :
        new String[][] {
          {".", "eu", "t"},
          {"sa`les", "eu", "t"},
          {"sales", "a/b", "t"},
          {"sales", "eu", ".."},
          {"sales", "eu", "c#d"},
          {"sales", "eu", "a`b"}
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new PolarisTableName(parts[0], List.of(parts[1]), parts[2]),
          String.join(", ", parts));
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
        "/my%20sales/namespaces/q1%262%25/tables/caf%C3%A9.d",
        new PolarisTableName("my sales", List.of("q1&2%"), "café.d").path());
  }
}
