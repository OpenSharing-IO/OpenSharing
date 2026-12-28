package io.opensharing.catalog.polaris;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A Polaris table, named in OpenSharing by its full name {@code catalog.namespace.table}: the
 * Polaris catalog, the levels of the table's namespace, then the table. Polaris allows dots in
 * names, so a part that has one is quoted in backticks, which Polaris doesn't allow: {@code
 * sales.eu.`marketing.campaigns`} is the table {@code marketing.campaigns} in the namespace {@code
 * eu}, while {@code sales.eu.marketing.campaigns} is the table {@code campaigns} in {@code
 * eu.marketing}.
 *
 * @param catalog the Polaris catalog, which is also its prefix in the Iceberg REST API
 * @param namespace the levels of the table's namespace, outermost first; at least one
 * @param table the table's own name
 */
record PolarisTableName(String catalog, List<String> namespace, String table) {

  /** Joins a nested namespace's levels in a request path, as the Iceberg REST spec does. */
  private static final String NAMESPACE_SEPARATOR = "\u001f";

  private static final char QUOTE = '`';

  PolarisTableName {
    namespace = List.copyOf(namespace);
  }

  /**
   * The table {@code fullName} names, or empty unless it has three or more non-empty parts. A part
   * in backticks may hold dots; a backtick anywhere else names no table.
   *
   * <p>A part of dots alone, such as {@code `..`}, names no table: in a path it would be a dot
   * segment, which can move the request to another resource. Neither does a part with a control
   * character: the unit separator would split one namespace level into two.
   */
  static Optional<PolarisTableName> parse(String fullName) {
    List<String> parts = new ArrayList<>();
    int start = 0;
    while (true) {
      int end;
      String part;
      if (start < fullName.length() && fullName.charAt(start) == QUOTE) {
        int close = fullName.indexOf(QUOTE, start + 1);
        end = close + 1;
        if (close < 0 || (end < fullName.length() && fullName.charAt(end) != '.')) {
          return Optional.empty();
        }
        part = fullName.substring(start + 1, close);
      } else {
        int dot = fullName.indexOf('.', start);
        end = dot < 0 ? fullName.length() : dot;
        part = fullName.substring(start, end);
        if (part.indexOf(QUOTE) >= 0) {
          return Optional.empty();
        }
      }
      if (part.isEmpty() || part.chars().allMatch(c -> c == '.') || hasControlCharacter(part)) {
        return Optional.empty();
      }
      parts.add(part);
      if (end == fullName.length()) {
        break;
      }
      start = end + 1;
    }
    if (parts.size() < 3) {
      return Optional.empty();
    }
    return Optional.of(
        new PolarisTableName(
            parts.get(0), parts.subList(1, parts.size() - 1), parts.get(parts.size() - 1)));
  }

  private static boolean hasControlCharacter(String part) {
    return part.chars().anyMatch(Character::isISOControl);
  }

  /**
   * The table's path under the Iceberg REST API's {@code v1}: {@code
   * /<catalog>/namespaces/<namespace>/tables/<table>}, each part percent-encoded.
   */
  String path() {
    return segment(catalog)
        + "/namespaces"
        + segment(String.join(NAMESPACE_SEPARATOR, namespace))
        + "/tables"
        + segment(table);
  }

  /**
   * {@code value} as one path segment. A path takes {@code +} literally, so a space is {@code %20}
   * rather than the {@code +} form encoding gives it.
   */
  private static String segment(String value) {
    return "/" + URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
