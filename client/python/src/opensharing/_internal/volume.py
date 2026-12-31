from collections.abc import Callable

from ..credentials import TemporaryCredentials
from ..volume import VolumeClient


class _RestVolumeClient(VolumeClient):
    def __init__(self, generate: Callable[[], TemporaryCredentials]) -> None:
        self._generate = generate

    def generate_temporary_volume_credentials(self) -> TemporaryCredentials:
        return self._generate()
