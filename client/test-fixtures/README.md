# Client fixtures

Synthetic inputs for the client working spec, revision `0.36-draft`, supporting
[issue #253](https://github.com/OpenSharing-IO/OpenSharing/issues/253).
Tokens are test data. Read files as UTF-8; `duplicate-key.json` deliberately
contains duplicate decoded keys and must be rejected.

| File | Cases | Expected result |
| --- | --- | --- |
| `profiles/basic.json` | C01 | Version 1; no optional fields. |
| `profiles/path-prefix.json` | C23, C24 | Preserve `/Open//Sharing%2F`; remove trailing slashes from both endpoints. |
| `profiles/expiration.json` | C25, C26 | Expiration instant `2026-12-31T12:00:00.123456Z`. |
| `profiles/duplicate-key.json` | C35 | `INVALID_JSON`, including within an unknown nested field. |
| `http/shares.json` | S01, S04, S06, S08 | Preserve share order, all metadata, and the opaque continuation token; ignore unknown fields. |
| `http/empty-page.json` | S05 | Empty items with a continuation token. |
| `http/invalid-null.json` | S13 | HTTP 200: `INVALID_RESPONSE`; optional wire fields cannot be null. |
| `http/forbidden.json` | EA02, E01 | HTTP 403: SDK `SERVER_ERROR`, server `PERMISSION_DENIED`, message `Access denied`. |
| `http/unfamiliar-error.json` | E10, E11 | HTTP 403: retain the unfamiliar error code and message; ignore extra fields. |

These are examples within the named cases, not a complete acceptance suite.
Native tests own clocks, retry waits, thread scheduling, and library failures.
