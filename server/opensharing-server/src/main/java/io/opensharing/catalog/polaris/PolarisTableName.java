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

  /** The characters Polaris doesn't allow in a name, the backtick among them. */
  private static final String FORBIDDEN = "/\\:*?\"<>|#+`";

  /** Holds to the rules {@link #parse} reads names by, so a name built in code can't break them. */
  PolarisTableName {
    namespace = List.copyOf(namespace);
    if (namespace.isEmpty()) {
      throw new IllegalArgumentException("a Polaris table's namespace has at least one level");
    }
    if (!isPart(catalog)
        || !isPart(table)
        || !namespace.stream().allMatch(PolarisTableName::isPart)) {
      throw new IllegalArgumentException(
          "not the parts of a Polaris table's name: " + catalog + ", " + namespace + ", " + table);
    }
  }

  /**
   * The table {@code fullName} names, or empty unless it has three or more non-empty parts. A part
   * that holds a dot is in backticks, and only such a part is, so a table has one full name: a
   * backtick anywhere else names no table.
   *
   * <p>A part names no table unless it's a name Polaris allows, by the rules of its {@code
   * EntityNameValidator}: not empty, {@code .} or {@code ..}, with no control character, no space
   * at either end, and none of {@code /\:*?"<>|#+`}. So no part is a dot segment or holds a path
   * separator a proxy could decode, which would move the request to another resource, nor the unit
   * separator, which would split one namespace level into two.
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
        if (part.indexOf('.') < 0) {
          return Optional.empty();
        }
      } else {
        int dot = fullName.indexOf('.', start);
        end = dot < 0 ? fullName.length() : dot;
        part = fullName.substring(start, end);
        if (part.indexOf(QUOTE) >= 0) {
          return Optional.empty();
        }
      }
      if (!isPart(part)) {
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

  /** Whether {@code part} is a name Polaris allows: see {@link #parse}. */
  private static boolean isPart(String part) {
    if (part == null || part.isEmpty() || part.equals(".") || part.equals("..")) {
      return false;
    }
    if (Character.isWhitespace(part.charAt(0))
        || Character.isWhitespace(part.charAt(part.length() - 1))) {
      return false;
    }
    return part.chars().noneMatch(c -> Character.isISOControl(c) || FORBIDDEN.indexOf(c) >= 0);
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
