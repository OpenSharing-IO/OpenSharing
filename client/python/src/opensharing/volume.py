from abc import ABC, abstractmethod

from .credentials import TemporaryCredentials


class VolumeClient(ABC):
    """Uses its parent OpenSharing client's transport and lifecycle."""

    @abstractmethod
    def generate_temporary_volume_credentials(self) -> TemporaryCredentials:
        """Return temporary storage access information for this volume."""
