from opensharing import OpenSharingClient, Page, PageRequest, Share


class FakeClient(OpenSharingClient):
    def __init__(self) -> None:
        self.closed = False

    def list_shares(self, page_request: PageRequest) -> Page[Share]:
        return Page(items=(Share(name="shared"),))

    def close(self) -> None:
        self.closed = True


def share_names(client: OpenSharingClient) -> tuple[str, ...]:
    with client:
        return tuple(share.name for share in client.list_shares(PageRequest()).items)


def test_connector_accepts_a_fake_without_profile_or_transport() -> None:
    client = FakeClient()
    assert share_names(client) == ("shared",)
    assert client.closed
