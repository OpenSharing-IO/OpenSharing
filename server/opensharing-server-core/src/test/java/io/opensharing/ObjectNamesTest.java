package io.opensharing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ObjectNamesTest {

  @Test
  void lowercasesShareNames() {
    assertEquals("vaccine_share", ObjectNames.validateShareName("Vaccine_Share"));
    assertEquals("acme_partner", ObjectNames.validateRecipientName("Acme_Partner"));
  }

  @Test
  void acceptsOrdinaryNames() {
    assertEquals("vaccine_share", ObjectNames.validateShareName("vaccine_share"));
    assertEquals("acme-data", ObjectNames.validateSchemaName("acme-data"));
    assertEquals("orders", ObjectNames.validateAssetName("orders"));
  }

  @Test
  void rejectsRestrictedCharacters() {
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName("my share"));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName("a/b"));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName("a\u0001b"));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName("a\u007fb"));
  }

  @Test
  void rejectsPeriodOnlyForSchemasAndAssets() {
    assertEquals("share.with.dots", ObjectNames.validateShareName("share.with.dots"));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateSchemaName("a.b"));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateAssetName("a.b"));
  }

  @Test
  void rejectsNamesThatAreDotSegments() {
    // Names that allow periods can't be . or .., which a URL path can't carry as a segment.
    for (String name : new String[] {".", ".."}) {
      assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName(name));
      assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateRecipientName(name));
    }
  }

  @Test
  void rejectsEmptyAndOverlongNames() {
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName(""));
    assertThrows(IllegalArgumentException.class, () -> ObjectNames.validateShareName(null));
    assertThrows(
        IllegalArgumentException.class, () -> ObjectNames.validateShareName("x".repeat(256)));
  }

  @Test
  void normalizesForCaseInsensitiveComparison() {
    assertEquals("vaccine_share", ObjectNames.normalize("Vaccine_Share"));
  }
}
