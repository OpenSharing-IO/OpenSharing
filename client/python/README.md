# OpenSharing Python client

Python 3.10+. Import public types from `opensharing`.
Provides value types, options, errors, and internal profile loading for issue [#253].
The public client and server operations follow in separate changes.

```sh
python -m pip install -e '.[test]'
python -m pytest
python -m pip wheel --no-deps --wheel-dir dist .
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.

Tests cover timeout validation, immutable model snapshots, constructor errors,
SDK error accessors, property iteration order, share hashing, and profile-token secrecy.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
