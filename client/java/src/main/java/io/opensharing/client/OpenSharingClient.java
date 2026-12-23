package io.opensharing.client;

import io.opensharing.client.internal.ProfileLoader;
import io.opensharing.client.internal.ShareResponses;
import io.opensharing.client.internal.Transport;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/** Recipient discovery client. Construct with {@link #fromProfile(Path)}. */
public final class OpenSharingClient implements AutoCloseable {
  private final Transport transport;
  private final Lock lock;
  private boolean closed;

  OpenSharingClient(Transport transport) {
    this(transport, new ReentrantLock());
  }

  OpenSharingClient(Transport transport, Lock lock) {
    this.transport = transport;
    this.lock = lock;
  }

  public static OpenSharingClient fromProfile(Path path) {
    return fromProfile(path, null);
  }

  public static OpenSharingClient fromProfile(Path path, ClientOptions options) {
    ClientOptions effective = options == null ? ClientOptions.builder().build() : options;
    return new OpenSharingClient(new Transport(ProfileLoader.load(path), effective));
  }

  public Page<Share> listShares(PageRequest pageRequest) {
    if (pageRequest == null) {
      throw new OpenSharingException(
          "INVALID_ARGUMENT",
          "pageRequest must be a non-null PageRequest instance.",
          "pageRequest",
          null,
          null);
    }
    Integer size = pageRequest.maxResults();
    if (size != null && size < 0) {
      throw new OpenSharingException(
          "INVALID_ARGUMENT",
          "maxResults must be null or an integer between 0 and 2147483647.",
          "maxResults",
          null,
          null);
    }
    Map<String, String> query = new LinkedHashMap<>();
    if (size != null) query.put("maxResults", size.toString());
    if (pageRequest.pageToken() != null && !pageRequest.pageToken().isEmpty()) {
      query.put("pageToken", pageRequest.pageToken());
    }
    lock.lock();
    try {
      if (closed) throw new OpenSharingException("CLIENT_CLOSED", "OpenSharing client is closed.");
      return transport.get(List.of("shares"), query, ShareResponses::decode);
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    lock.lock();
    try {
      closed = true;
      transport.close();
    } finally {
      lock.unlock();
    }
  }
}
