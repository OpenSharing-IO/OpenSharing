import pytest

from opensharing import Page, Share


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
