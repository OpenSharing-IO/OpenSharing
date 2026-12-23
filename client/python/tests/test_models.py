from dataclasses import FrozenInstanceError

import pytest

from opensharing import OpenSharingError, Page, PageRequest, Share


def test_page_request_preserves_opaque_values_and_zero():
    assert PageRequest().max_results is None
    assert PageRequest().page_token is None
    request = PageRequest(max_results=0, page_token="a+b /?&=")
    assert request.max_results == 0
    assert request.page_token == "a+b /?&="


def test_share_retains_all_metadata_and_absence():
    share = Share("name", "opaque-id", "Display Δ", "comment", {"team": "research"})
    assert (share.name, share.id, share.display_name, share.comment) == (
        "name",
        "opaque-id",
        "Display Δ",
        "comment",
    )
    assert share.properties == {"team": "research"}
    minimal = Share("minimal")
    assert (minimal.id, minimal.display_name, minimal.comment, minimal.properties) == (
        None,
        None,
        None,
        None,
    )
    assert Share("empty", properties={}).properties == {}
    assert Share("empty", properties={}).properties is not None


def test_collections_are_immutable_snapshots():
    properties = {"team": "research"}
    share = Share("first", properties=properties)
    items = [share]
    page = Page(items, next_page_token="a+b /?&=")
    properties["team"] = "changed"
    properties["new"] = "value"
    items.append(Share("second"))

    assert page.items == (share,)
    assert page.next_page_token == "a+b /?&="
    assert share.properties == {"team": "research"}
    with pytest.raises(TypeError):
        share.properties["team"] = "changed"
    with pytest.raises(AttributeError):
        page.items.append(Share("third"))


def test_empty_page_keeps_continuation_token():
    page = Page([], next_page_token="next")
    assert page.items == ()
    assert page.next_page_token == "next"
    assert Page(()).next_page_token is None


def test_parameterized_page_can_be_constructed():
    share = Share("name")
    page = Page[Share]([share])
    assert page.items == (share,)
    assert page.next_page_token is None


def test_empty_properties_are_an_immutable_snapshot():
    properties = {}
    share = Share("empty", properties=properties)
    properties["new"] = "value"
    assert share.properties == {}
    with pytest.raises(TypeError):
        share.properties["new"] = "value"


@pytest.mark.parametrize(
    ("value", "attribute", "replacement"),
    [
        (PageRequest(), "max_results", 10),
        (Share("name"), "name", "changed"),
        (Page(()), "next_page_token", "changed"),
    ],
)
def test_model_fields_are_immutable(value, attribute, replacement):
    with pytest.raises(FrozenInstanceError):
        setattr(value, attribute, replacement)


@pytest.mark.parametrize("items", [None, [None], [Share("valid"), None]])
def test_invalid_page_items_use_structured_argument_errors(items):
    with pytest.raises(OpenSharingError) as caught:
        Page(items)
    error = caught.value
    assert (error.code, error.field, error.message) == (
        "INVALID_ARGUMENT",
        "items",
        "items must be non-null and contain no null elements.",
    )
    assert error.http_status is None
    assert error.server_error_code is None


@pytest.mark.parametrize("properties", [{None: "value"}, {"key": None}])
def test_null_property_entries_use_structured_argument_errors(properties):
    with pytest.raises(OpenSharingError) as caught:
        Share("name", properties=properties)
    error = caught.value
    assert (error.code, error.field, error.message) == (
        "INVALID_ARGUMENT",
        "properties",
        "properties must not contain null keys or values.",
    )
    assert error.http_status is None
    assert error.server_error_code is None


def test_property_snapshot_retains_input_iteration_order():
    properties = {
        "z": "last alphabetically",
        "a": "first alphabetically",
        "m": "middle",
    }
    share = Share("name", properties=properties)
    properties.clear()
    assert list(share.properties) == ["z", "a", "m"]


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
