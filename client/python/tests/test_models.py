import copy
import pickle

import pytest
from opensharing import OpenSharingError, Page, Share


def pickle_roundtrip(value):
    return pickle.loads(pickle.dumps(value))


@pytest.mark.parametrize("empty_properties", [False, True])
def test_collections_are_ordered_immutable_snapshots(empty_properties):
    properties = {} if empty_properties else {"z": "last", "a": "first", "m": "middle"}
    expected = properties.copy()
    share = Share("first", properties=properties)
    items = [share]
    page = Page(items)
    properties["z"] = "changed"
    properties["new"] = "value"
    items.append(Share("second"))

    assert page.items == (share,)
    assert share.properties == expected
    assert list(share.properties) == list(expected)
    with pytest.raises(TypeError):
        share.properties["z"] = "changed"
    with pytest.raises(AttributeError):
        page.items.append(Share("third"))


def test_parameterized_page_can_be_constructed():
    share = Share("name")
    page = Page[Share]([share])
    assert page.items == (share,)
    assert page.next_page_token is None


def test_share_hashing_preserves_property_equality_and_distinct_keys():
    first = Share("sales", properties={"team": "research"})
    equal = Share("sales", properties={"team": "research"})
    different = Share("sales", properties={"team": "finance"})
    assert first == equal
    assert first != different
    assert hash(first) == hash(equal) == hash(different)
    assert len({first, equal, different}) == 2
    assert {first: "first", different: "second"}[equal] == "first"
    assert {first: "first", different: "second"}[different] == "second"


@pytest.mark.parametrize(
    "restore", [copy.deepcopy, pickle_roundtrip], ids=["deepcopy", "pickle"]
)
@pytest.mark.parametrize("properties", [None, {}, {"z": "last", "a": "first"}])
def test_pages_preserve_complete_share_metadata_and_immutability_when_restored(
    restore, properties
):
    share = Share("sales", "share-id", "Sales", "Shared sales data", properties)
    page = Page([share], "continuation")

    restored = restore(page)

    assert restored == page
    if properties is not None:
        assert list(restored.items[0].properties) == list(properties)
        with pytest.raises(TypeError):
            restored.items[0].properties["new"] = "value"


@pytest.mark.parametrize(
    "restore",
    [copy.copy, copy.deepcopy, pickle_roundtrip],
    ids=["copy", "deepcopy", "pickle"],
)
def test_errors_preserve_diagnostics_when_restored(restore):
    error = OpenSharingError(
        "SERVER_ERROR",
        "Access denied.",
        field="share",
        http_status=403,
        server_error_code="PERMISSION_DENIED",
    )

    restored = restore(error)

    assert type(restored) is type(error)
    assert vars(restored) == vars(error)
    assert restored.args == error.args
    assert str(restored) == str(error)
