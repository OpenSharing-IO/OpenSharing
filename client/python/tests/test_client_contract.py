from opensharing import (
    Asset,
    AssetType,
    OpenSharingClient,
    Page,
    PageRequest,
    Schema,
    Share,
    Table,
    Volume,
    VolumeClient,
    TemporaryCredentials,
    GcpOauthToken,
)


class FakeVolumeClient(VolumeClient):
    def generate_temporary_volume_credentials(self) -> TemporaryCredentials:
        return TemporaryCredentials(
            "file:///tmp/shared", 0, gcp_oauth_token=GcpOauthToken("TEST_SECRET_OAUTH")
        )


class FakeClient(OpenSharingClient):
    def __init__(self) -> None:
        self.closed = False

    def list_shares(self, page_request: PageRequest) -> Page[Share]:
        return Page(items=(Share(name="shared"),))

    def get_share(self, share: str) -> Share:
        return Share(share)

    def list_schemas(self, share: str, page_request: PageRequest) -> Page[Schema]:
        return Page((Schema("raw", share),))

    def get_asset(
        self, asset_type: AssetType, share: str, schema: str, name: str
    ) -> Asset:
        if asset_type is AssetType.TABLE:
            return Table(name, share, schema)
        return Volume(name, share, schema, "file:///tmp/shared")

    def list_assets(
        self, asset_type: AssetType, share: str, schema: str, page_request: PageRequest
    ) -> Page[Asset]:
        return Page((self.get_asset(asset_type, share, schema, "orders"),))

    def list_all_assets(
        self, asset_type: AssetType, share: str, page_request: PageRequest
    ) -> Page[Asset]:
        return self.list_assets(asset_type, share, "raw", page_request)

    def volume(self, volume: Volume) -> VolumeClient:
        return FakeVolumeClient()

    def close(self) -> None:
        self.closed = True


def share_names(client: OpenSharingClient) -> tuple[str, ...]:
    with client:
        share = client.get_share("shared")
        assert client.list_schemas(share.name, PageRequest()) == Page(
            (Schema("raw", "shared"),)
        )
        assert isinstance(
            client.get_asset(AssetType.TABLE, "shared", "raw", "orders"), Table
        )
        assert isinstance(
            client.list_assets(AssetType.VOLUME, "shared", "raw", PageRequest()).items[
                0
            ],
            Volume,
        )
        assert (
            len(client.list_all_assets(AssetType.TABLE, "shared", PageRequest()).items)
            == 1
        )
        return tuple(share.name for share in client.list_shares(PageRequest()).items)


def test_connector_accepts_a_fake_without_profile_or_transport() -> None:
    client = FakeClient()
    assert (
        client.volume(Volume("v", "s", "r", "file:///tmp/shared"))
        .generate_temporary_volume_credentials()
        .location
        == "file:///tmp/shared"
    )
    assert share_names(client) == ("shared",)
    assert client.closed
