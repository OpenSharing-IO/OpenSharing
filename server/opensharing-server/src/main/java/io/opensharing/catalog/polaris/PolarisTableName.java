package io.opensharing.catalog.polaris;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * A Polaris table, named in OpenSharing by its full name {@code catalog.namespace.table}: the
 * Polaris catalog, the levels of the table's namespace, then the table. A full name has no way to
 * quote a dot, so a Polaris name with one can't be shared.
 *
 * @param catalog the Polaris catalog, which is also its prefix in the Iceberg REST API
 * @param namespace the levels of the table's namespace, outermost first; at least one
 * @param table the table's own name
 */
record PolarisTableName(String catalog, List<String> namespace, String table) {

  /** Joins a nested namespace's levels in a request path, as the Iceberg REST spec does. */
  private static final String NAMESPACE_SEPARATOR = "\u001f";

  PolarisTableName {
    namespace = List.copyOf(namespace);
  }

  /** The table {@code fullName} names, or empty unless it has three or more non-empty parts. */
  static Optional<PolarisTableName> parse(String fullName) {
    List<String> parts = Arrays.asList(fullName.split("\\.", -1));
    if (parts.size() < 3 || parts.stream().anyMatch(String::isEmpty)) {
      return Optional.empty();
    }
    return Optional.of(
        new PolarisTableName(
            parts.get(0), parts.subList(1, parts.size() - 1), parts.get(parts.size() - 1)));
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
