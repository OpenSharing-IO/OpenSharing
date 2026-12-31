# Client fixtures

Shared UTF-8 profile, HTTP, and transport inputs for Java and Python tests.
Credentials are test data. Tests load these files from the checkout; they are
not SDK package data. Ordinary discovery and pagination use reference-server tests.

| File | Purpose |
| --- | --- |
| `profiles/basic.json` | Minimal profile for test-client setup. |
| `profiles/endpoints.json` | Endpoint syntax and authority boundaries. |
| `profiles/path-prefix.json` | Encoded/repeated separators and ignored Iceberg metadata. |
| `profiles/expiration.json` | Fractional precision and numeric timezone offset. |
| `profiles/expiration-fallback.json` | Null, legacy, unrecognized, and unsupported expiration values. |
| `profiles/duplicate-key.json` | Duplicate decoded keys, including nested unknown fields. |
| `http/shares.json` | Unknown fields, optional metadata, property order, and opaque pagination. |
| `http/optional-nulls.json` | Null optional share fields and continuation token. |
| `http/invalid-share-responses.json` | Malformed response shapes and field types. |
| `http/forbidden.json` | Structured 403 permission-denied response. |
| `http/unfamiliar-error.json` | Unknown provider error code and extra fields. |
| `transport/path-segments.json` | Exact UTF-8 path encoding and literal percent sequences. |
