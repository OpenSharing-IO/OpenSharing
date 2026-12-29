package io.opensharing.client.volume;

import io.opensharing.client.TemporaryCredentials;

/** Uses its parent OpenSharing client's transport and lifecycle. */
@FunctionalInterface
public interface VolumeClient {
  TemporaryCredentials generateTemporaryVolumeCredentials();
}
