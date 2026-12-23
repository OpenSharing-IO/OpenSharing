from dataclasses import FrozenInstanceError
from datetime import datetime, timezone

import pytest

from opensharing._internal.profile import Profile
from opensharing._internal.expiration import ExpirationTime


def test_profile_retains_configuration_without_rendering_token():
    expiration = ExpirationTime.from_datetime(
        datetime(2026, 12, 31, tzinfo=timezone.utc)
    )
    profile = Profile(
        1,
        "https://provider.example/open-sharing",
        "TEST_ONLY_TOKEN",
        expiration,
        "https://provider.example/open-sharing/iceberg",
    )
    assert profile.share_credentials_version == 1
    assert profile.endpoint == "https://provider.example/open-sharing"
    assert profile.bearer_token == "TEST_ONLY_TOKEN"
    assert profile.expiration_time == expiration
    assert profile.iceberg_endpoint == profile.endpoint + "/iceberg"
    assert "TEST_ONLY_TOKEN" not in repr(profile)
    assert "TEST_ONLY_TOKEN" not in str(profile)
    with pytest.raises(FrozenInstanceError):
        profile.bearer_token = "replacement"


def test_profiles_retain_independent_state():
    first = Profile(1, "https://first.example", "FIRST_TOKEN")
    second = Profile(1, "https://second.example", "SECOND_TOKEN")
    assert (first.endpoint, first.bearer_token) == (
        "https://first.example",
        "FIRST_TOKEN",
    )
    assert (second.endpoint, second.bearer_token) == (
        "https://second.example",
        "SECOND_TOKEN",
    )
    assert first.expiration_time is None
    assert first.iceberg_endpoint is None
