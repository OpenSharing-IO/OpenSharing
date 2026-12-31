package io.opensharing.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class UserContextTest {

  @Test
  void toStringHidesBearerToken() {
    UserContext user = new UserContext("alice-id", "secret-token", "alice");

    assertEquals(
        "UserContext[userId=alice-id, userAuthToken=***, userName=alice, admin=false]",
        user.toString());
    assertEquals(
        "AuthContext[serverId=null, user=UserContext[userId=alice-id, userAuthToken=***,"
            + " userName=alice, admin=false]]",
        AuthContext.of(user).toString());
  }

  @Test
  void usersAreNotAdminsUnlessTheCatalogSaysSo() {
    assertFalse(new UserContext("alice-id", null, "alice").admin());
    assertFalse(UserContext.fromUserIdAndName("alice-id", "alice").admin());
    assertTrue(new UserContext("alice-id", null, "alice", true).admin());
  }

  @Test
  void checksWhetherAUserIsAnAdminOnlyOnceItIsRead() {
    AtomicInteger checks = new AtomicInteger();
    UserContext user =
        UserContext.withAdminCheck(
            "alice-id",
            "secret-token",
            "alice",
            () -> {
              checks.incrementAndGet();
              return true;
            });

    assertEquals(
        "UserContext[userId=alice-id, userAuthToken=***, userName=alice, admin=unchecked]",
        user.toString());
    assertEquals(0, checks.get());
    assertTrue(user.admin());
    assertTrue(user.admin());
    assertEquals(1, checks.get());
    assertEquals(
        "UserContext[userId=alice-id, userAuthToken=***, userName=alice, admin=true]",
        user.toString());
  }

  @Test
  void runsTheCheckOnceWhenReadsRace() throws InterruptedException {
    AtomicInteger checks = new AtomicInteger();
    CountDownLatch checking = new CountDownLatch(1);
    CountDownLatch answer = new CountDownLatch(1);
    UserContext user =
        UserContext.withAdminCheck(
            "alice-id",
            null,
            "alice",
            () -> {
              checks.incrementAndGet();
              checking.countDown();
              try {
                answer.await();
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
              return true;
            });
    AtomicBoolean firstRead = new AtomicBoolean();
    AtomicBoolean secondRead = new AtomicBoolean();
    Thread first = new Thread(() -> firstRead.set(user.admin()));
    Thread second = new Thread(() -> secondRead.set(user.admin()));

    try {
      first.start();
      assertTrue(checking.await(5, TimeUnit.SECONDS));
      second.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (second.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertEquals(Thread.State.BLOCKED, second.getState());
    } finally {
      answer.countDown();
      first.join(5_000);
      second.join(5_000);
    }

    assertFalse(first.isAlive());
    assertFalse(second.isAlive());
    assertTrue(firstRead.get());
    assertTrue(secondRead.get());
    assertEquals(1, checks.get());
  }

  @Test
  void checksAgainAfterACheckFails() {
    AtomicInteger checks = new AtomicInteger();
    UserContext user =
        UserContext.withAdminCheck(
            "alice-id",
            null,
            "alice",
            () -> {
              if (checks.incrementAndGet() == 1) {
                throw new IllegalStateException("the catalog is down");
              }
              return false;
            });

    assertThrows(IllegalStateException.class, user::admin);
    assertFalse(user.admin());
    assertEquals(2, checks.get());
  }

  @Test
  void usersAreEqualWithTheSameFieldsAndTheSameAdminFlagOrCheck() {
    BooleanSupplier check = () -> true;

    assertEquals(
        new UserContext("alice-id", "t", "alice", true),
        new UserContext("alice-id", "t", "alice", true));
    assertEquals(
        new UserContext("alice-id", "t", "alice", true).hashCode(),
        new UserContext("alice-id", "t", "alice", true).hashCode());
    assertNotEquals(
        new UserContext("alice-id", "t", "alice", true),
        new UserContext("alice-id", "t", "alice", false));
    assertEquals(
        UserContext.withAdminCheck("alice-id", "t", "alice", check),
        UserContext.withAdminCheck("alice-id", "t", "alice", check));
    assertNotEquals(
        UserContext.withAdminCheck("alice-id", "t", "alice", check),
        UserContext.withAdminCheck("alice-id", "t", "alice", () -> true));
    assertNotEquals(
        UserContext.withAdminCheck("alice-id", "t", "alice", check),
        new UserContext("alice-id", "t", "alice", true));
  }
}
