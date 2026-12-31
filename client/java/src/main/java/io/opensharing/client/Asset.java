package io.opensharing.client;

/** An asset exposed within a share schema. */
public sealed interface Asset permits Table, Volume {
  String name();

  String share();

  String schema();
}
