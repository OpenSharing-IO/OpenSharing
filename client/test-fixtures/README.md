# Client fixtures

Synthetic inputs for the [client implementation spec](../SPEC.md), supporting
[issue #253](https://github.com/OpenSharing-IO/OpenSharing/issues/253).
Tokens are test data. Read files as UTF-8; `duplicate-key.json` deliberately
contains duplicate decoded keys and must be rejected.

| File | Expected result |
| --- | --- |
| `profiles/basic.json` | Accept a version-1 profile with no optional fields. |
| `profiles/path-prefix.json` | Preserve `/Open//Sharing%2F`; remove trailing slashes from both endpoints. |
| `profiles/expiration.json` | Parse expiration as the UTC instant `2026-12-31T12:00:00.123456Z`. |
| `profiles/duplicate-key.json` | Reject duplicate decoded keys as `INVALID_JSON`, including within an unknown nested field. |
| `http/shares.json` | Preserve share order, all metadata, and the opaque continuation token; ignore unknown fields. |
| `http/empty-page.json` | Return empty items and preserve the continuation token. |
| `http/invalid-null.json` | HTTP 200: `INVALID_RESPONSE`; optional wire fields cannot be null. |
| `http/forbidden.json` | HTTP 403: SDK `SERVER_ERROR`, server `PERMISSION_DENIED`, message `Access denied`. |
| `http/unfamiliar-error.json` | HTTP 403: retain the unfamiliar error code and message; ignore extra fields. |

These examples cover the listed behaviors, not a complete acceptance suite.
Native tests own clocks, retry waits, thread scheduling, and library failures.
