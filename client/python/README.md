# OpenSharing Python client

Python 3.10+. Import public types from `opensharing`.
Supports profile-based initialization, one-page share discovery, and close for issue [#253].

```python
from opensharing import OpenSharingClient, PageRequest

with OpenSharingClient.from_profile("recipient.share") as client:
    page = client.list_shares(PageRequest(max_results=100))
    for share in page.items:
        print(share.name)
```

To continue pagination, pass `page.next_page_token` in the next `PageRequest`.
Initialization reads and validates the local profile without creating an HTTP session.
The first request creates a session; later requests reuse it until close.

```sh
python -m pip install -e '.[test]'
python -m pytest
python -m pip wheel --no-deps --wheel-dir dist .
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.

Tests cover timeout validation, immutable model snapshots, constructor errors,
SDK error accessors, property iteration order, share hashing, and profile-token secrecy.

The runnable example is `python examples/list_shares.py recipient.share`.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
