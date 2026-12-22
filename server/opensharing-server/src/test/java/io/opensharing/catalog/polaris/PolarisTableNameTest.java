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
  void namesNoTableWithoutACatalogNamespaceAndTable() {
    for (String name :
        List.of("campaigns", "marketing.campaigns", "sales..campaigns", ".a.b", "a.b.")) {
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
        "/my%20sales/namespaces/q1%2B2/tables/a%2Fb%23c",
        new PolarisTableName("my sales", List.of("q1+2"), "a/b#c").path());
  }
}
