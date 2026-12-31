# Client fixtures

Synthetic profile, HTTP, and transport inputs for client tests, supporting
[issue #253](https://github.com/OpenSharing-IO/OpenSharing/issues/253).
Tokens are test data. Read files as UTF-8; `duplicate-key.json` deliberately
contains duplicate decoded keys and must be rejected.

Java and Python tests load these files from the repository checkout, including
when testing an installed Python wheel. The files are not SDK package data.

| File | Expected result |
| --- | --- |
| `profiles/basic.json` | Accept a version-1 profile with no optional fields. |
| `profiles/endpoints.json` | Accept underscore hosts and IPv6 authorities; preserve paths and port boundaries. Reject user information, queries, fragments, missing hosts, and invalid ports. |
| `profiles/path-prefix.json` | Preserve `/Open//Sharing%2F`; remove the endpoint's trailing slashes; ignore `icebergEndpoint`. |
| `profiles/expiration.json` | Preserve the original expiration text and parse the UTC instant `2026-12-31T12:00:00.123456Z`. |
| `profiles/expiration-fallback.json` | Accept null, legacy/unrecognized strings, and valid RFC 3339 leap seconds unsupported by native parsing, without a local expiry check; preserve strings unchanged. |
| `profiles/duplicate-key.json` | Reject duplicate decoded keys as `INVALID_PROFILE`, including within an unknown nested field. |
| `http/shares.json` | Preserve share order, all metadata, and the opaque continuation token; ignore unknown fields. |
| `http/empty-page.json` | Return empty items and preserve the continuation token. |
| `http/optional-nulls.json` | Return the share; optional null metadata and continuation token are absent. |
| `http/get-share.json` | Unwrap `share`; preserve all known metadata and properties, ignoring unknown fields. |
| `http/schemas.json` | Preserve schema order, exact `name`/`share` strings, and the continuation token; ignore unknown fields. |
| `http/tables.json` | Preserve optional table metadata, unknown format/access values, and absent versus empty arrays. |
| `http/volumes.json` | Preserve required volume storage locations and optional identifiers. |
| `http/credentials.json` | Unwrapped AWS, S3-compatible, Azure, GCP, and R2 credentials; retain every field and exact epoch-millisecond boundaries. |
| `http/invalid-credential-responses.json` | Reject missing/ambiguous providers, malformed blocks, wrong scalar types, invalid Int64 expiration, and incomplete S3-compatible configuration without leaking secrets. |
| `http/invalid-asset-responses.json` | Reject each type's malformed asset, whether returned directly or as a list item. |
| `http/invalid-navigation-responses.json` | Each operation's HTTP 200 bodies must fail with `INVALID_RESPONSE`: missing envelopes/fields, null required values, and wrong types. |
| `http/invalid-share-responses.json` | Each entry is an HTTP 200 body that must fail with `INVALID_RESPONSE`: malformed shapes, required nulls, and wrong types without coercion. |
| `http/forbidden.json` | HTTP 403: SDK `SERVER_ERROR`, server `PERMISSION_DENIED`, message `Access denied`. |
| `http/unfamiliar-error.json` | HTTP 403: retain the unfamiliar error code and message; ignore extra fields. |
| `transport/path-segments.json` | Append raw segments using UTF-8 percent encoding; only RFC 3986 unreserved characters stay literal. Preserve literal percent sequences as data. |
| `integration/assets.json` | Shared provider setup and expected catalog metadata for typed discovery, same-name assets, cross-schema pages, and Iceberg tables. |

These examples cover the listed behaviors, not a complete acceptance suite.
