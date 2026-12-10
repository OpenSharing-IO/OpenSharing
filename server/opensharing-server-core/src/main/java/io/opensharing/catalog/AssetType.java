package io.opensharing.catalog;

/** Kinds of catalog asset. A share holds tables and volumes; schemas are their parents. */
public enum AssetType {
  TABLE,
  SCHEMA,
  VOLUME
}
