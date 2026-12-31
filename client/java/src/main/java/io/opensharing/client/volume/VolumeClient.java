package io.opensharing.client.volume;

import io.opensharing.client.TemporaryCredentials;

/** Uses its parent OpenSharing client's transport and lifecycle. */
public interface VolumeClient {
  /**
   * Requests fresh credentials with a bodyless POST and the parent's bounded retries; no caching.
   * Requires an open parent; a lost response may cause another credential set to be issued.
   */
  TemporaryCredentials generateTemporaryVolumeCredentials();
}
