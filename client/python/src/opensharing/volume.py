from abc import ABC, abstractmethod

from .credentials import TemporaryCredentials


class VolumeClient(ABC):
    """Uses its parent OpenSharing client's transport and lifecycle."""

    @abstractmethod
    def generate_temporary_volume_credentials(self) -> TemporaryCredentials:
        """Request fresh credentials with a bodyless POST using the parent's retries.

        Requires an open parent; no caching. A lost response may cause duplicate issuance.
        """
