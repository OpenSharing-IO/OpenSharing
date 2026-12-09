package io.opensharing.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.asset.SharedDataObjectEntity;
import io.opensharing.catalog.AssetType;
import io.opensharing.runtime.OpenSharing;
import io.opensharing.share.ShareEntity;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * The migrations leave Hibernate's update nothing structural to do: the migrated schema is what the
 * entities map to, so a migration that misses a table, column or type shows up here as a statement
 * to apply.
 */
class JpaTransactionsTest {

  @Test
  void upgradesAV1DatabaseToShareAVolumeUnderATablesNameAndAlias() {
    String url = "jdbc:h2:mem:upgrades-v1;DB_CLOSE_DELAY=-1";
    assertUpgradesFromV1(url, "sa", "", "h2", id -> id);
  }

  /**
   * Shares a table on V1, migrates to the latest version, and checks that the table survived and
   * that a volume, but not a second table, can then take its catalog name and alias. {@code uuid}
   * binds an id as the database stores it.
   */
  static void assertUpgradesFromV1(
      String url,
      String user,
      String password,
      String database,
      Function<UUID, Object> uuid) {
    Flyway.configure(JpaTransactionsTest.class.getClassLoader())
        .dataSource(url, user, password)
        .locations("classpath:db/migration/" + database)
        .target("1")
        .load()
        .migrate();
    UUID shareId = UUID.randomUUID();
    insertV1TableShare(url, user, password, uuid, shareId);

    Map<String, String> all =
        Map.of(
            "hibernate.connection.url", url,
            "hibernate.connection.username", user,
            "hibernate.connection.password", password);
    try (JpaTransactions transactions = new JpaTransactions(OpenSharing.entities(), all)) {
      SharedDataObjectEntity table =
          transactions.inTransaction(
              true,
              em ->
                  em.createQuery(
                          "select o from SharedDataObjectEntity o where o.share.id = :shareId",
                          SharedDataObjectEntity.class)
                      .setParameter("shareId", shareId)
                      .getSingleResult());
      assertEquals(AssetType.TABLE, table.getType());
      assertEquals("sales.orders", table.getSharedAs());

      persist(transactions, shareId, AssetType.VOLUME, "main.sales.orders", "orders");
      assertViolates(
          "uk_shared_objects_source",
          () -> persist(transactions, shareId, AssetType.TABLE, "main.sales.orders", "renamed"));
      assertViolates(
          "uk_shared_objects_alias",
          () -> persist(transactions, shareId, AssetType.TABLE, "main.sales.other", "orders"));
    }
  }

  @Test
  void migratesASchemaWithNoTablesOrColumnsLeftToAdd() {
    String url = "jdbc:h2:mem:matches-v1;DB_CLOSE_DELAY=-1";
    Flyway.configure(getClass().getClassLoader())
        .dataSource(url, "sa", "")
        .locations("classpath:db/migration/h2")
        .load()
        .migrate();

    List<String> statements = HibernateUpdateStatements.of(url, "sa", "");
    // H2 reports the index backing a unique constraint under a generated name, so Hibernate
    // cannot match the constraint and re-creates it. Nothing besides that may change.
    assertTrue(
        statements.stream().noneMatch(JpaTransactionsTest::addsTablesOrColumns),
        () -> String.join(";\n", statements));
    assertTrue(
        statements.stream().noneMatch(sql -> sql.toLowerCase().contains(" idx_")),
        () -> "V1 lacks an index the entities declare: " + String.join(";\n", statements));
  }

  private static boolean addsTablesOrColumns(String statement) {
    String sql = statement.toLowerCase();
    return sql.contains("create table") || sql.contains("add column");
  }

  private static void insertV1TableShare(
      String url,
      String user,
      String password,
      Function<UUID, Object> uuid,
      UUID shareId) {
    Timestamp now = Timestamp.from(Instant.now());
    try (Connection connection = DriverManager.getConnection(url, user, password);
        PreparedStatement share =
            connection.prepareStatement(
                "insert into os_shares (id, name, owner_id, created_at, updated_at)"
                    + " values (?, 'sales', 'owner', ?, ?)");
        PreparedStatement table =
            connection.prepareStatement(
                "insert into os_shared_data_objects (id, share_id, full_name, type,"
                    + " shared_as_schema, shared_as_table, created_at, updated_at)"
                    + " values (?, ?, 'main.sales.orders', 'TABLE', 'sales', 'orders', ?, ?)")) {
      share.setObject(1, uuid.apply(shareId));
      share.setTimestamp(2, now);
      share.setTimestamp(3, now);
      share.executeUpdate();
      table.setObject(1, uuid.apply(UUID.randomUUID()));
      table.setObject(2, uuid.apply(shareId));
      table.setTimestamp(3, now);
      table.setTimestamp(4, now);
      table.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {@code write} fails on the unique key {@code constraint}. */
  private static void assertViolates(String constraint, Executable write) {
    Throwable failure = assertThrows(RuntimeException.class, write);
    StringBuilder messages = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.append(cause.getMessage()).append('\n');
    }
    assertTrue(
        messages.toString().toLowerCase(Locale.ROOT).contains(constraint), messages.toString());
  }

  private static void persist(
      JpaTransactions transactions, UUID shareId, AssetType type, String fullName, String name) {
    transactions.inTransaction(
        false,
        em -> {
          SharedDataObjectEntity object = new SharedDataObjectEntity();
          object.setShare(em.find(ShareEntity.class, shareId));
          object.setFullName(fullName);
          object.setType(type);
          object.setSharedAsSchema("sales");
          object.setSharedAsName(name);
          em.persist(object);
          em.flush();
          return null;
        });
  }

  /** {@code id} as the 16 bytes MySQL's {@code binary(16)} ids hold. */
  static byte[] bytes(UUID id) {
    return ByteBuffer.allocate(16)
        .putLong(id.getMostSignificantBits())
        .putLong(id.getLeastSignificantBits())
        .array();
  }
}
