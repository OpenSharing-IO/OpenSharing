# OpenSharing client contract

| Property | Value |
| --- | --- |
| Revision | `0.55-draft` |
| Updated | `2026-12-23` |
| Authority | [Issue #253](https://github.com/OpenSharing-IO/OpenSharing/issues/253) |
| Scope | Profile-based creation, one-page share listing, shared GET transport, and close |
| Initial bindings | Java and Python; new languages implement the same declared behavior |

## Scope and architecture

This is the contract for the declared client slice. Proposed entries retain their
previous unresolved status; they require a decision before the affected behavior
is implemented.

Each client retains an immutable profile, immutable options, and a lazy request
layer. Use native local I/O for the profile API; remote filesystem dependencies
are unnecessary. Profile parsing preserves OpenSharing's optional Iceberg field.

Reuse OSS Delta Sharing unless an explicit reason is recorded. Adapt the small
generic request/auth/retry portion locally because upstream helpers are internal,
some assume table-specific response headers, and unsafe response/error logging
needs adaptation. Use Requests in Python and Apache HttpClient/Jackson in Java.
Copied source retains required notices and its source revision.

Delta operations delegate to the existing Delta Sharing client and its transport;
that delegate need not be constructed during client creation. Later Delta work
adapts the retained profile to its upstream provider. Forwarding options, Delta
resource ownership, and Delta concurrency remain deferred.

The contract and conformance cases define behavior independently of the current
implementation. Short rationale accompanies rules with compatibility implications.
Wire-format decisions follow the OpenSharing protocol. The reference server
provides compatibility evidence.

## Public models

OpenSharing owns these immutable value types. Python uses frozen dataclasses; Java uses records. Collections are immutable snapshots: copy supplied collections before storing them and expose no mutable list/map reference.

| Model | Python fields | Java record components |
| --- | --- | --- |
| `PageRequest` | `max_results`, `page_token` | `maxResults`, `pageToken` |
| `Page[T]` / `Page<T>` | `items`, `next_page_token` | `items`, `nextPageToken` |
| `Share` | `name`, `id`, `display_name`, `comment`, `properties` | `name`, `id`, `displayName`, `comment`, `properties` |

| Item | Contract |
| --- | --- |
| Page request construction | Python: `PageRequest(max_results=100)`. Java: `PageRequest.builder().maxResults(100).build()`. Both fields are optional and default to absent. |
| Empty page request | Python `PageRequest()` or Java `PageRequest.builder().build()` requests the first page with server defaults. |
| Page request argument | Required `PageRequest` instance. Explicit `None`/`null` or a wrong object type produces `INVALID_ARGUMENT`, field=`pageRequest`, before transport/session allocation. |
| Page items | Immutable sequence of `T`; always present, including an empty sequence. Python exposes a tuple; Java exposes an immutable `List<T>`. |
| Optional values | Absent values are Python `None` / Java `null`, including a missing/empty response continuation token. |
| Share properties | Absent map is `None`/`null`; a supplied empty object remains a distinct immutable empty map. A supplied map retains every string entry. |
| Property iteration order | Unspecified in the portable contract. Java and Python preserve the supplied map's iteration order in their immutable snapshot. |
| Python share hashing | Exclude `properties` from the generated hash; equality still compares every field. Equal shares have equal hashes; different properties can share a hash and remain distinct set elements/dictionary keys. Hash values are language-specific. |
| Accessors | Python attributes, such as `page.items` and `share.display_name`; Java record accessors, such as `page.items()` and `share.displayName()`. |

Python pagination attributes are `max_results` and `page_token`; Java record accessors are `maxResults()` and `pageToken()`.

`PageRequest.maxResults` is an optional Int32 and `pageToken` is an optional string, following the input contract below. Share field types follow the successful-response table. Model absence represents omitted wire fields; explicit JSON null remains invalid under response validation. Page-request argument errors follow the canonical field/message contract below.

Direct `Page` and `Share` construction validates the null cases below in both languages. Report the public SDK exception with `code=INVALID_ARGUMENT`, the canonical field/message, and no HTTP status or server error code. An absent properties map remains valid. Declared field types are unchanged; these rules add no coercion or general runtime type conversion.

| Invalid constructor input | Error `field` | SDK message |
| --- | --- | --- |
| Page items collection is null, or contains a null element | `items` | `items must be non-null and contain no null elements.` |
| A supplied Share properties map contains a null key or value | `properties` | `properties must not contain null keys or values.` |

Response decoders retain the response-validation contract below: malformed server data produces `INVALID_RESPONSE`, rather than a constructor argument error.

## Client options

Both languages expose immutable `ClientOptions`. Omitted options use the defaults below; overriding one field keeps the other field's default. These settings configure the shared discovery/Volume transport independently of the provider profile. Delta transport option forwarding remains part of the Delta adapter design.

| Logical option | Python field | Java builder method | Default | Accepted value |
| --- | --- | --- | --- | --- |
| Connect timeout | `connect_timeout_seconds` | `connectTimeoutSeconds(int)` | 10 seconds | Integer in `[1, 2147483]` seconds. |
| Read inactivity timeout | `read_timeout_seconds` | `readTimeoutSeconds(int)` | 120 seconds | Integer in `[1, 2147483]` seconds. |

Python construction: `ClientOptions(connect_timeout_seconds=5)`. Java construction: `ClientOptions.builder().connectTimeoutSeconds(5).build()`. Both retain the default read timeout of 120 seconds.

Reject zero, negative values, overflow, fractions, booleans, strings, and null timeout values without coercion. Use the public base exception with `code=INVALID_ARGUMENT`; validation finishes before opening the profile or allocating HTTP/session resources. The upper bound keeps seconds-to-milliseconds conversion within Java's HTTP-library Int32 limit. Retain the effective options for the client's lifetime.

Resolve omitted or `None`/`null` options to defaults; otherwise require a `ClientOptions` instance. Validate connect timeout before read timeout. All validation completes before profile-file access. Canonical error-field strings are identical in both languages.

| Invalid input | Error `field` | SDK message |
| --- | --- | --- |
| Non-null options argument of the wrong type | `options` | `options must be null or a ClientOptions instance.` |
| Invalid connect timeout | `connectTimeoutSeconds` | `connectTimeoutSeconds must be an integer between 1 and 2147483.` |
| Invalid read timeout | `readTimeoutSeconds` | `readTimeoutSeconds must be an integer between 1 and 2147483.` |

## Errors

| Language | Public base exception |
| --- | --- |
| Python | `OpenSharingError` |
| Java | `OpenSharingException` |

Common error accessors apply to every SDK error:

| Information | Python | Java |
| --- | --- | --- |
| SDK category | `error.code` | `getCode()` |
| Invalid field | `error.field` | `getField()` |
| Message | `error.message`, equal to `str(error)` | `getMessage()` |
| HTTP status | `error.http_status` | `getHttpStatus()` |
| Server's protocol error code | `error.server_error_code` | `getServerErrorCode()` |

SDK category and message are strings. Unavailable fields are Python `None` / Java `null`; Java HTTP status uses nullable `Integer`, and nullable field/server-code accessors return `String`. The SDK category is distinct from the server's protocol code. Populate `field` where a contract specifies one; otherwise leave it absent. Retain received HTTP metadata according to the transport contracts.

Callers/tests inspect the structured fields. SDK validation messages use fixed templates; native diagnostic wording is non-normative. Public errors/logs exclude raw profile excerpts and unsafe exception causes; local file-I/O causes follow the `FILE_READ` policy below.

For `FILE_READ`, retain the original local file-I/O exception as the cause:
Java `getCause()`, Python `__cause__`. It supplies the filesystem failure reason;
the SDK code, fixed message, and absent field/HTTP metadata remain unchanged.
Native cause types and wording are language/OS-specific diagnostics. Parsing
and HTTP failures retain their existing cause-sanitization rules.

Runtime error code, field, HTTP status, and server error code form the stable cross-language contract. Runtime messages must safely describe the failure; exact phrasing is non-normative. Specified validation messages, retained server messages, and the HTTP fallback template keep their existing contracts.

| Category | Trigger | Required context |
| --- | --- | --- |
| `INVALID_ARGUMENT` | Invalid options, page-request arguments, or model-constructor collections. | Canonical field and fixed message from the applicable contract. |
| `FILE_READ` | Missing/unreadable file or read failure. | Path in the fixed SDK message; failure reason in the original local I/O cause. |
| `INVALID_JSON` | Invalid UTF-8, malformed JSON, or duplicate object keys. | Reason; position if available; omit source text. |
| `INVALID_PROFILE` | Non-object root; missing/null required field; invalid field type/value. | Field when applicable; reason; omit credential values. |
| `UNSUPPORTED_PROFILE_VERSION` | Integer version outside supported set. | Received/supported versions; upgrade guidance for newer versions. |

Profile message templates:

| Condition | Message |
| --- | --- |
| File read failure | `Cannot read profile file: {path}.` |
| Invalid encoding/JSON syntax | `Profile file is not valid UTF-8 JSON.` |
| Duplicate key | `Profile file contains duplicate JSON keys.` |
| Non-object root | `Profile must be a JSON object.` |
| Missing required field | `Missing required profile field: {field}.` |
| Null required field | `Required profile field must not be null: {field}.` |
| Wrong field type | `Invalid type for profile field: {field}.` |
| Empty required string | `Profile field must not be empty: {field}.` |
| Invalid URL | `Invalid URL for profile field: {field}.` |
| Invalid timestamp | `Invalid expirationTime timestamp.` |
| Unsupported integer version | `Unsupported profile version: {version}. Supported versions: [1].` Append ` Upgrade the client.` when version > 1. |

For profile errors, `field` is null for file-read/JSON/root-object errors; otherwise it identifies the offending profile field. Option errors use the canonical strings above. Error classification follows [creation order](#ordered-steps-proposed) and [profile validation](#profile-validation).

## CREATE_CLIENT

### API

| Language | Entry point |
| --- | --- |
| Python | `OpenSharingClient.from_profile(path)` or `OpenSharingClient.from_profile(path, options=options)` |
| Java | `OpenSharingClient.fromProfile(Path)` or `OpenSharingClient.fromProfile(Path, ClientOptions)` |

### Contract

| Creation guarantee | Rule |
| --- | --- |
| Input (Proposed) | Local profile-file path. |
| Success | Return an initialized `OpenSharingClient`. |
| Failure (Proposed) | Return no client; report a failure from the error table. |
| Network (Proposed) | Zero requests during initialization. |
| Filesystem (Proposed) | Read profile; close file on success or failure; perform no writes. |
| State (Proposed) | Retain immutable profile configuration per client. |
| Credentials (Proposed; secrecy required by #253) | Preserve token exactly; exclude it from object representations and error/log output. |

[Client options](#client-options), [profile validation](#profile-validation), and
[dispatch order](#dispatch-order) define options retention, supported versions,
URLs/timestamps, shared errors, and lazy HTTP allocation. With zero network
requests, initialization cannot determine whether the server accepts the token.

### Ordered steps (Proposed)

Execute in order. Stop at the first failure. Within step 5, validate profile fields in the order below.

| Step | Action | Failure |
| --- | --- | --- |
| 1 | Resolve default client options and validate effective timeout values. | `INVALID_ARGUMENT` |
| 2 | Open path and read bytes. | `FILE_READ` |
| 3 | Decode UTF-8; parse JSON with duplicate-key rejection. | `INVALID_JSON` |
| 4 | Require a JSON object. | `INVALID_PROFILE` |
| 5 | Apply profile validation rules. | `INVALID_PROFILE` or `UNSUPPORTED_PROFILE_VERSION` |
| 6 | Retain validated profile configuration and immutable client options. | — |
| 7 | Return client with HTTP/session creation deferred. | — |

Initialization allocates no HTTP/session object. Close the profile file on success or failure. HTTP setup failures occur on the first operation requiring a server request; their error mapping belongs to the request contract.

### Profile validation

Supported version set, URL/timestamp rules, null handling, and duplicate-key policy: `AGREED`. Remaining validation choices retain their stated proposal status.

| Order | Field | Type | Required | Rule |
| --- | --- | --- | --- | --- |
| 1 | `shareCredentialsVersion` | Integer | Yes | Supported set `[1]` is agreed. No string/boolean coercion proposed. Other integer versions: `UNSUPPORTED_PROFILE_VERSION`. |
| 2 | `endpoint` | String | Yes | Apply URL rules below; retain normalized value. |
| 3 | `bearerToken` | String | Yes | Nonempty; preserve exact value. |
| 4 | `expirationTime` | String | No | Apply timestamp rules below; retain the parsed UTC instant. |
| 5 | `icebergEndpoint` | String | No | If supplied, apply URL rules below and retain the normalized URL. Do not compare it with `endpoint`. |

### URL validation and normalization

Apply to `endpoint` and a supplied `icebergEndpoint`, in order. Failure: `INVALID_PROFILE`, identifying the field.

| Order | Rule |
| --- | --- |
| 1 | Require an absolute HTTP/HTTPS URL with a host. Optional port and path prefix are allowed. |
| 2 | Reject query and fragment components, including empty `?` or `#` suffixes. Reject embedded username/password information. |
| 3 | Remove all trailing `/` characters from the URL path. Preserve the remaining address exactly; do not decode/re-encode paths or remove internal slashes. |

The protocol requires servers to advertise `{endpoint}/iceberg`. This client
retains the optional URL without enforcing that relationship because it does
not use the field.

Examples: `https://provider.example/open-sharing///` → `https://provider.example/open-sharing`; `https://provider.example/` → `https://provider.example`. Validation performs no DNS lookup or connection attempt.

| Additional rule | Behavior |
| --- | --- |
| Missing optional field | Accept. |
| Unknown field | Accept; ignore for validation. |
| Null optional field | Treat as absent. Applies to `expirationTime` and `icebergEndpoint`. |
| Null required field | `INVALID_PROFILE`, identifying the field. |
| Duplicate JSON key | Reject during parsing as `INVALID_JSON`, even if values match. Apply at every object depth, including unknown fields; compare decoded JSON key names. |
| Missing Iceberg endpoint | Derive when needed; absence does not indicate server capability. |
| Expiration | Parse at initialization. Expiry check belongs to request dispatch. |
| Current server | Activation generates version-1 bearer profiles with the derived Iceberg endpoint. |

### Timestamp validation and normalization

Format authority: [profile timestamp clarification #296](https://github.com/OpenSharing-IO/OpenSharing/pull/296), pending protocol review.

Applies to a supplied, non-null `expirationTime`. Null is treated as absent.

| Item | Rule |
| --- | --- |
| Shape | Entire string matches `YYYY-MM-DDTHH:MM:SS[.fraction](Z|+HH:MM|-HH:MM)`; literal uppercase `T` and `Z`. |
| Fraction | Optional; if present, one or more decimal digits with no maximum. Preserve the exact value; do not truncate or round. |
| Values | Require a valid calendar date, clock time, and explicit UTC offset. |
| Normalization | Convert to an offset-aware UTC instant without losing fractional value. Textual zero-padding need not be retained. Never interpret using the machine's local timezone. |
| Missing field | Accept; no profile-declared expiration. |
| Invalid value | `INVALID_PROFILE`, field=`expirationTime`. |
| Check timing | Parse during `CREATE_CLIENT`; evaluate expiration before request dispatch. A past timestamp does not itself fail client creation. |
| Expired predicate | `now_utc >= expiration_utc`. |
| Internal value | Retain whole UTC epoch seconds and a separate exact decimal fraction: Java `BigDecimal`, Python `Decimal`. Native date/time types validate calendar components and provide clocks. |
| Exact comparison | Compare whole seconds, then fractions. Convert clock readings without floating-point arithmetic. Python decimal context precision must not affect parsing or comparison. |

Equivalent values: `2026-12-31T12:00:00Z` and `2026-12-31T14:00:00+02:00`. Use standard date/time libraries with the common shape/precision checks.

## LIST_SHARES

### API

| Language | Entry point from #253 |
| --- | --- |
| Python | `client.list_shares(page_request)` |
| Java | `client.listShares(pageRequest)` |

Return one `Page<Share>` for `GET {endpoint}/shares`, with no request body.
The caller controls subsequent pages. The shared transport attaches the profile's
bearer token. Pagination inputs and response rules follow below.

### Argument validation

Require a non-null `PageRequest` instance, then validate `maxResults` before `pageToken`. Invalid arguments fail before calling transport, allocating an HTTP/session object, or sending a request.

| Field | Value | Behavior |
| --- | --- | --- |
| `maxResults` | Unset/null | Omit query parameter; server chooses its default. |
| `maxResults` | Integer in `[0, 2147483647]` | Forward unchanged, including zero. |
| `maxResults` | Negative, overflow, string, boolean, or fractional number | `INVALID_ARGUMENT`, field=`maxResults`. |
| `pageToken` | Unset/null or empty string | Omit query parameter; first page. |
| `pageToken` | Nonempty string | Forward exactly; do not trim, decode, or validate token contents. |
| `pageToken` | Any other type | `INVALID_ARGUMENT`, field=`pageToken`. |

`maxResults=0` remains a server request. The protocol permits zero items with a continuation token. Do not replace zero with an omitted parameter or collect further pages automatically.

### Argument errors

Use the public `OpenSharingError` / `OpenSharingException` with code `INVALID_ARGUMENT`. Error-field strings are identical in both languages: `pageRequest` for the argument itself, and the wire names for its fields. Never include the supplied token in error messages.

| Field | SDK message template |
| --- | --- |
| `pageRequest` | `pageRequest must be a non-null PageRequest instance.` |
| `maxResults` | `maxResults must be null or an integer between 0 and 2147483647.` |
| `pageToken` | `pageToken must be null or a string.` |

LIST_SHARES supplies the logical request below and decodes the body into
`Page<Share>`. Shared transport owns endpoint joining, query encoding,
authentication, HTTP initialization/reuse, sending, and response release.
Query-parameter ordering has no semantic significance.

### Transport request shape

The operation supplies a logical request. The transport owns endpoint joining, URL encoding, and bearer-header attachment.

| Input | `LIST_SHARES` value |
| --- | --- |
| Method | `GET` |
| Path segments | `["shares"]`; raw, unencoded segments. |
| Query parameters | Validated, non-omitted `maxResults` and `pageToken` values. |
| Body | Absent. |

| Transport rule | Result |
| --- | --- |
| Append path segments to normalized profile endpoint | Preserve its configured path prefix; append `/shares`. |
| Encode newly appended segments once using URI-building facilities | Operation code passes raw values; preserve existing endpoint escapes, allowing equivalent hex-letter casing on dispatch. |
| Encode query parameters with the HTTP library | Serialize integer size in decimal; server-decoded token equals the original token. Never concatenate token text into a query string. |
| Add bearer authentication from retained profile | Operation code does not construct the authorization header or pass an alternate endpoint. |
| GET body absent | No JSON body and no synthesized `{}` or `null` body. |

Native HTTP libraries may change hex-letter casing within percent escapes on dispatch (`%2f` → `%2F`). Preserve encoded characters and internal `//`; do not decode or double-encode them. Stored profile normalization still preserves the original spelling.

Additional headers and POST bodies remain deferred. The shared transport sections define execution, timeouts, retries, and response handling.

### Successful response

| Response | Client result |
| --- | --- |
| HTTP `200` with a valid share-list JSON object | Return one `Page<Share>`. |
| `items` array | Convert each entry into a `Share`; preserve server order. |
| Missing `items` or an empty array | Return an empty collection. |
| Nonempty `nextPageToken` | Preserve exactly as the page's continuation token. |
| Missing or empty `nextPageToken` | Represent no continuation token. |
| Empty items with a continuation token | Preserve the token; do not infer completion from item count. |
| Page with a continuation token | Return the page without automatically fetching another. |
| Unknown fields in the page envelope or share objects | Ignore unrecognized fields; preserve all known fields and every entry in the `properties` map. |

Share fields use these wire names. Preserve supplied optional metadata; missing optional fields remain absent.

| Field | Type | Required | Meaning |
| --- | --- | --- | --- |
| `name` | String | Yes | Share name. |
| `id` | String | No | Stable share identifier. |
| `displayName` | String | No | Display label. |
| `comment` | String | No | Provider's description. |
| `properties` | Map of strings to strings | No | Provider-defined metadata. |

### Response validation

Scope: `LIST_SHARES` success responses. Validate JSON structure and declared types. Any violation produces `INVALID_RESPONSE` without retry.

| Value | Requirement |
| --- | --- |
| Response root | JSON object. |
| Supplied `items` | Array; every entry must be a share object. |
| Each share's `name` | Required string. |
| Supplied `nextPageToken` | String. |
| Supplied `id`, `displayName`, `comment` | Strings. |
| Supplied `properties` | Object; every value must be a string. |
| Explicit null for a known field | Invalid, including optional fields; missing optional fields retain the defaults above. |
| Type conversion | None; do not coerce numbers, booleans, or other JSON types into the declared type. |
| String contents | Preserve exactly; validation is limited to structure and types. |

## Transport

Send discovery and Volume protocol requests through this shared transport.
The [architecture](#scope-and-architecture) defines upstream delegation, reuse,
HTTP libraries, and lazy ownership. Operations supply method, raw path segments,
and query values; transport joins the endpoint, encodes, and attaches
`Authorization: Bearer {token}`.

**Redirects:** Retain each HTTP library's built-in redirect defaults, as Delta Sharing does. No SDK redirect policy or configuration option; defaults need not match across languages. The current server and discovery protocol require no redirects.

### Concurrency

Scope: the shared OpenSharing transport and client close. Delegated Delta concurrency is addressed with the Delta adapter.

| Item | Rule |
| --- | --- |
| Concurrent callers | Supported; serialize operations within each client instance using one instance-owned lock. |
| Operation boundary | After argument validation and logical request construction, acquire the lock and check whether the client is closed before dispatch. |
| Lock lifetime | Hold through the entire operation, including lazy session creation, retries/backoff, response reading/decoding, and cleanup. Release on success or failure. |
| Concurrent first use | Create one retained HTTP/session object; later operations reuse it. |
| Close | Acquire the same lock. Ordering follows lock acquisition; an operation that runs first completes before close, and a validated operation that runs after close fails locally with `CLIENT_CLOSED`. |
| Independent instances | Each has its own lock and lazy session. Multiple instances in one Python process/JVM may use the same or different profiles and operate in parallel. |

A slow or retrying operation makes other operations and close on that instance wait. The existing connect/read timeouts apply to HTTP attempts; no separate client-lock wait timeout is introduced. Recheck expiration under the lock through the dispatch contract below.

### Dispatch order

Applies after operation-argument validation and request construction, with the per-client lock held and the client confirmed open.

| Step | Action |
| --- | --- |
| 1 | Check profile expiration against the UTC clock. If expired, fail locally. |
| 2 | Obtain the retained HTTP/session object; create and retain it lazily if absent. |
| 3 | Attach `Authorization: Bearer {bearerToken}` to the outgoing request. |
| 4 | Recheck expiration immediately before dispatch, then send through the HTTP library. |

Operational HTTP/session creation failure: `CLIENT_ERROR` with a safe setup message and no HTTP status/server code. No automatic retry; retain no initialized session, so a later explicit operation can try setup again. Programming and process-fatal errors retain native behavior.

Operational request-construction failure, including invalid or unencodable authentication headers: `CLIENT_ERROR` with safe text and no raw native cause; no retry. Preserve the profile token in configuration; reject unrepresentable headers locally rather than altering their value. Programming errors retain native behavior.

Expired failure: public base exception, code=`PROFILE_TOKEN_EXPIRED`, field=`expirationTime`; no HTTP request. Missing/null expiration skips the comparison. The second check covers expiration during HTTP setup. A request already in flight is not cancelled by this check. Repeat pre-dispatch checks for every retry attempt under the policy below.

### Connect/read timeouts

Scope: shared OpenSharing transport for discovery and Volumes. Delegated Delta requests use the upstream client's transport; option forwarding is addressed with the Delta adapter.

| Setting | Meaning |
| --- | --- |
| Connect timeout | Limit the wait while establishing a connection. |
| Read timeout | Limit inactivity while receiving a response; applies again to subsequent reads. |

Defaults, units, bounds, and language APIs are defined in [Client options](#client-options).

Configure both settings through [Client options](#client-options), independently of the provider's profile. Apply them to each request attempt. They do not define a total operation deadline or retry budget.

Keep each HTTP library's default connection-pool settings, including acquisition-wait behavior. No SDK pool-wait timeout or option is introduced; defaults may differ across languages. Operations serialize within each client, and separate clients own separate sessions.

### Network failures

Scope: shared OpenSharing transport. Use the existing public `OpenSharingError` / `OpenSharingException` with `code=NETWORK_ERROR` when no HTTP error status is known. The body-read contract below preserves a known HTTP error status.

| Item | Rule |
| --- | --- |
| Connection timeout, read timeout, connection reset | Apply the agreed discovery retry policy; on exhaustion, expose the final failure as `NETWORK_ERROR`. |
| DNS resolution failure | Retry with the discovery policy: at most four attempts, with 1/2/4-second waits. On exhaustion, expose `NETWORK_ERROR` with a safe DNS diagnostic; HTTP status and server error code are absent. |
| Certificate validation failure | Expose `NETWORK_ERROR` immediately; no retry. |
| Connection refused | Expose `NETWORK_ERROR` immediately; one attempt and no retry wait. HTTP status and server error code are absent. |
| Other network send/read I/O failure | Expose `NETWORK_ERROR` with a safe message; no retry. Preserve any received status. A known HTTP error status retains `SERVER_ERROR` and its status-based retry policy. Programming errors, observed cancellation, and cleanup failures are outside this fallback. |
| Message | Safe SDK wording identifying the failure kind; omit unsafe raw HTTP-library exception text and causes. |
| No HTTP response received | HTTP status and server error code are absent. |

This classifies local HTTP-library failures and requires no server API. Runtime wording follows the error contract above. Cancellation follows the contract below.

### Cancellation

| Language | Behavior |
| --- | --- |
| Python | Let `KeyboardInterrupt` propagate unchanged. |
| Java | When an `InterruptedException` is observed, directly or as the cause of an HTTP exception, restore the thread's interrupt flag and throw the standard unchecked `CancellationException`. Do not attach unsafe native exception text or causes. |
| Both | Stop retrying and run response cleanup. Ordinary read timeouts retain their agreed retry behavior. No new cancellation API or SDK error code. |

This defines behavior when cancellation is observed; it does not promise immediate interruption of an in-flight HTTP request. Cleanup failures follow the response-cleanup contract.

### HTTP error responses

Scope: shared OpenSharing transport. Use the existing public `OpenSharingError` / `OpenSharingException`. Mapping delegated Delta errors is addressed with the Delta adapter.

| Logical field | Contract | Example |
| --- | --- | --- |
| SDK `code` | `SERVER_ERROR`; separate from the server's protocol code. | `SERVER_ERROR` |
| HTTP status | Preserve the response status. | `403` |
| Server error code | Preserve `errorCode` from the error JSON body. | `PERMISSION_DENIED` |
| Message | Preserve the server's recipient-facing `message`, subject to the credential-secrecy contract. | `Access denied` |

#### Error-body validation

Use a completed error body only when it is a JSON object containing both `errorCode` and `message` as strings. Preserve unfamiliar error-code strings; apply no allowlist. Ignore additional object fields.

If either field is missing, null, or the wrong type, treat the whole body as unreadable. Retain `SERVER_ERROR` and the HTTP status; leave the server error code absent and use this fixed fallback message, substituting the actual status:

```text
OpenSharing request failed with HTTP status {status}.
```

Apply the same fallback to malformed/non-object error JSON and unreadable error bodies. Preserve valid server strings subject to the credential-secrecy contract; perform no type coercion. HTTP status continues to control retries.

Apply [Discovery retries](#discovery-retries), retaining the final failure's status and error details. The following sections distinguish completed malformed bodies from interrupted reads.

### Invalid response bodies

Classify the HTTP status before parsing the response body. These rules cover completed responses; interrupted reads follow the body-read contract below.

| Situation | Public error | Retry behavior |
| --- | --- | --- |
| `LIST_SHARES` returns `200` with malformed JSON or an invalid response shape, such as `items: 123` | Public base exception with `code=INVALID_RESPONSE`. | No retry. |
| HTTP error response has an unreadable protocol error body | Public base exception with `code=SERVER_ERROR`; retain HTTP status; server error code absent; use a safe default message. | Apply the existing HTTP-status retry rules. |

An error-body parsing failure must not mask a retryable HTTP status. Do not include raw response bodies or unsafe parser diagnostics in public errors or logs. HTTP fallback wording is fixed above; other runtime messages follow the agreed safe, descriptive wording contract.

### Response body-read failures

Retain the HTTP status as soon as response headers are received, before consuming the body.

| Received status and failure | Public error | Retry behavior |
| --- | --- | --- |
| `200`, then read timeout or connection reset | `NETWORK_ERROR`; retain status `200` for diagnostics. | Agreed network retries. |
| HTTP error status, then body reading fails | `SERVER_ERROR`; retain the received status. | Retry `429`/`5xx`; no retry for other `4xx`. |

Discard the incomplete body; expose no partial page or partially decoded error fields. For an unreadable error body, the server error code is absent and the message uses the safe fallback. Each retry repeats the entire page request with the same path and query values. Release each response before retrying under the cleanup contract.

Completed bodies follow [Invalid response bodies](#invalid-response-bodies). Other interrupted reads follow [Network failures](#network-failures). Observed cancellation follows [Cancellation](#cancellation), including after an HTTP error status.

### HTTP response cleanup

Scope: each request attempt through the shared OpenSharing transport.

| Item | Rule |
| --- | --- |
| Response ownership | Transport releases each obtained HTTP response after body consumption, including HTTP errors, body-read failures, and decoding failures. |
| Release timing | Release before the operation returns or raises, and before waiting to retry. |
| Session lifetime | Keep the retained HTTP/session object for reuse across attempts and calls. |
| Returned page | Fully materialized data; callers perform no per-response cleanup. |
| Cleanup fails after another failure | Preserve the request error or cancellation and its retry policy. Use sanitized secondary cleanup diagnostics. |
| Cleanup is the only failure | Report `CLIENT_ERROR` with a safe cleanup message; no retry. |

### Discovery retries

Scope: discovery GETs through the shared OpenSharing transport. Volume credential POST retries remain deferred. Delegated Delta requests retain upstream retry handling; add no outer retry loop.

| Item | Rule |
| --- | --- |
| Retryable HTTP status | `429` and all `5xx`. |
| Retryable network failure | Connection timeout, read timeout, connection reset, or DNS resolution failure. |
| Not retryable | Other `4xx`; certificate failure; connection refused; cancellation; invalid argument/profile; `INVALID_RESPONSE` from a completed success response. An unreadable HTTP error body does not change status-based retry eligibility. |
| Retry limit | 3 retries after the initial attempt: at most 4 attempts total. |
| Default backoff | Wait 1, 2, then 4 seconds before successive retries. |
| Elapsed-time retry budget | None initially. Elapsed time alone does not prevent an otherwise eligible retry. |
| Expiration | Repeat the agreed expiration checks before each attempt. If expired, stop with `PROFILE_TOKEN_EXPIRED`; send no further request. |
| Exhaustion | Return the last failure with useful error information preserved under the HTTP/network and body-read contracts above. |
| Retry owner | Shared transport owns the retry loop; disable overlapping HTTP-library retries. |

No total operation deadline is introduced. Calls can take several minutes; a response that continues delivering data within the read inactivity timeout can take longer. The attempt limit, per-attempt timeouts, and expiration checks still apply.

`Retry-After` handling is deferred. Use the specified backoff regardless of this header.

## CLOSE_CLIENT

### API

| Language | API |
| --- | --- |
| Python | `client.close()`; context-manager support with `with OpenSharingClient.from_profile(path) as client:`. |
| Java | `client.close()`; implements `AutoCloseable` for try-with-resources, as #253 specifies. |

### Contract

| Situation | Behavior |
| --- | --- |
| Close after requests | Mark the client closed and release its retained HTTP/session object. |
| Close before the first request | Mark the client closed; allocate no HTTP/session object. |
| Repeated close | No-op after successful close. |
| HTTP/session cleanup fails | Client stays closed; report `CLIENT_ERROR` with a safe cleanup message, no HTTP status/server code, and no unsafe native cause. Do not retry automatically. |
| Explicit close after failed cleanup | Retry unfinished cleanup of the retained session. Create no session and send no request. After successful cleanup, further closes are no-ops. |
| Further server operation on the closed client | Fail locally with public base exception, `code=CLIENT_CLOSED`; allocate no session and send no request. |
| Exit a context-manager / try-with-resources block | Automatically close the client on normal return or an exception. |
| Block and automatic close both fail | Preserve the original block exception. Java uses native suppressed exceptions for the safe close error; Python prevents the cleanup error from replacing the block exception. Client stays closed; explicit close can retry unfinished cleanup. |
| Block succeeds; automatic close fails | Report cleanup's `CLIENT_ERROR`, as for explicit close. |
| Network during close | Zero requests; cleanup releases local resources. |

Concurrent callers follow [Concurrency](#concurrency). Delegated Delta resource ownership remains open. Public error accessors and runtime message requirements are defined above.

## Deferred behavior

| Topic | Boundary |
| --- | --- |
| Profile/authentication version 2 | Initial supported version set remains `[1]`. |
| Schemas, assets, Delta/Volume operations | Later caller flows follow #253. |
| Headers and POST bodies | Additional request inputs require their own contract. |
| Volume credential POST retries | Eligibility remains open; discovery GET retries do not decide it. |
| Delta adapter | Option forwarding, resource ownership, and concurrency remain open; delegated requests retain upstream retry handling with no outer retry loop. |

Unresolved profile-validation details retain their proposal status stated under
CREATE_CLIENT.

## Conformance cases

Exercise invalid inputs expressible through the language's public API; statically
unrepresentable input types require no artificial runtime construction. Case IDs
and expected results are stable. These are shared behavior cases, not a generic
test-execution language.

### Client options

| ID | Input / condition | Required result |
| --- | --- | --- |
| O01 | Override either timeout independently | Use the override and the other timeout's default. |
| O02 | Each timeout is `1` or `2147483`, separately | Accept; retain the exact seconds; millisecond conversion fits Int32. |
| O03 | Each timeout is `0`, `-1`, `2147484`, `1.5`, `true`, `"5"`, or null, separately | `INVALID_ARGUMENT`, corresponding canonical field and fixed message; no profile-file I/O, session allocation, or request. |
| O04 | Invalid timeout options and an unreadable profile path | `INVALID_ARGUMENT`; do not attempt to open the profile. |
| O05 | Two clients use different options | Each client's request attempts use its own retained settings. |
| O06 | Options omitted versus explicitly `None`/`null` | Both use default connect/read settings. |
| O07 | Wrong options-object type, where expressible | `INVALID_ARGUMENT`, field=`options`, fixed message; no profile-file I/O or HTTP allocation. |
| O08 | Both timeout fields invalid | `INVALID_ARGUMENT` identifies `connectTimeoutSeconds` first. |

### SDK error accessors

| ID | Input / condition | Required result |
| --- | --- | --- |
| EA01 | SDK argument-validation failure | Native public accessors expose the SDK category, canonical field, and fixed message; HTTP status/server code absent; Python message equals `str(error)`. |
| EA02 | `403` with a valid `PERMISSION_DENIED` protocol error body | Accessors distinguish SDK code `SERVER_ERROR` from server code `PERMISSION_DENIED`; HTTP status `403`; field absent; message retained under the secrecy contract. |

### Public models and binding behavior

| ID | Input / condition | Required result |
| --- | --- | --- |
| M01 | Decode a page with populated and omitted optional share fields | Native public accessors expose the known fields; omitted values and absent continuation token are `None`/`null`. |
| M02 | Share properties omitted versus supplied as `{}` | Distinguish absent `None`/`null` from an immutable empty map. |
| M03 | Construct Page/Share models from mutable list/map inputs, then modify the original collections | Models retain independent snapshots. |
| M04 | Attempt to mutate model fields or exposed collections | Mutation is unavailable or rejected according to the language; model values remain unchanged. |
| M05 | Construct a Page with a null items collection or a null element | `INVALID_ARGUMENT`, field=`items`, fixed constructor message, absent HTTP status/server code. |
| M06 | Construct a Share with a null key or value inside its properties map | `INVALID_ARGUMENT`, field=`properties`, fixed constructor message, absent HTTP status/server code. |
| M07 | Python Shares with matching scalar fields and equal/different properties are used as set elements and dictionary keys | Hashing succeeds; equal shares identify the same key; shares with different properties remain distinct despite matching hashes. |
| M08 | Java/Python models copy properties from an ordered map | Preserve the supplied iteration order and an immutable snapshot. This binding behavior does not require other languages to expose ordered maps. |

### Client creation (Proposed cases)

Base fixture: local UTF-8 file containing this object. Every case expects **zero HTTP requests and zero filesystem writes**.

```json
{"shareCredentialsVersion":1,"endpoint":"https://provider.example/open-sharing","bearerToken":"TEST_ONLY_TOKEN"}
```

The creation-case proposal label is retained from the working draft; accepted profile rules retain their status in CREATE_CLIENT.

| ID | Input / condition | Required result |
| --- | --- | --- |
| C01 | None | Client returned; configuration retained. |
| C02 | File missing / permission denied | `FILE_READ` with fixed SDK message and original local file-I/O cause; native cause distinguishes the failures. Field, HTTP status, and server code are absent. |
| C03 | Invalid UTF-8 / malformed JSON | `INVALID_JSON`. |
| C04 | Root replaced by `[]` | `INVALID_PROFILE`. |
| C05 | Remove each required field individually | `INVALID_PROFILE`, identifying that field. |
| C06 | Version replaced by `"1"` / `true` | `INVALID_PROFILE`, field=`shareCredentialsVersion`. |
| C07 | Version replaced by `2` / `99` | `UNSUPPORTED_PROFILE_VERSION`, supported=`[1]`. |
| C08 | Endpoint/token replaced by empty string or wrong type | `INVALID_PROFILE`, identifying that field. |
| C09 | Add `"futureField":true` | Client returned. |
| C10 | Add matching Iceberg endpoint, no trailing slash | Client returned. |
| C11 | Supply a valid Iceberg URL with different host case, an explicit default port, different percent-escape case, or a different host/path | Accept; retain its normalized URL without comparing it with `endpoint`. |
| C12 | Add `"expirationTime":"invalid"` | `INVALID_PROFILE`, field=`expirationTime`. |
| C13 | Create two clients from distinct valid profiles | Independent endpoints and tokens retained. |
| C14 | Render profile/client and capture error logs | `TEST_ONLY_TOKEN` absent. |
| C15 | Success/failure after opening the file | File closed. |
| C16 | Observe HTTP/session factory during initialization | Factory invocation count = 0. |
| C17 | Append `/` or `///` to base endpoint | Client returned; stored endpoint equals original base endpoint. |
| C18 | Endpoint = `https://provider.example/` | Stored endpoint = `https://provider.example`. |
| C19 | Endpoint = `http://localhost:8080/open-sharing` | Client returned; port and path prefix preserved. |
| C20 | Endpoint = relative path, hostless URL, or FTP URL | `INVALID_PROFILE`, field=`endpoint`. |
| C21 | Add query/fragment, including empty `?` or `#`, to either URL | `INVALID_PROFILE`, identifying that field. |
| C22 | Add embedded username/password information to either URL | `INVALID_PROFILE`, identifying that field; credentials absent from error output. |
| C23 | Add matching Iceberg endpoint with trailing `/` characters | Client returned; normalized Iceberg endpoint = normalized endpoint + `/iceberg`. |
| C24 | Endpoint path = `/Open//Sharing%2F/` | Normalized path = `/Open//Sharing%2F`; internal slashes, case, and escapes preserved. |
| C25 | Expiration = `2026-12-31T12:00:00Z`, `2026-12-31T12:00:00.1Z`, or `2026-12-31T12:00:00.123456Z` | Accept each timestamp; retain exact fractional value. |
| C26 | Expiration = `2026-12-31T12:00:00Z` versus `2026-12-31T14:00:00+02:00` | Both normalize to the same UTC instant. |
| C27 | Expiration = `2026-12-31T12:00:00` | `INVALID_PROFILE`, field=`expirationTime`; timezone missing. |
| C28 | Expiration has 7, 9, 12, or 512 fractional digits | Accept; retain the exact instant, independently of native timestamp precision and Python decimal context. |
| C29 | Expiration = `2026-02-30T12:00:00Z` | `INVALID_PROFILE`, field=`expirationTime`; invalid date. |
| C30 | Expiration = `2026-12-31T12:00:00.Z` | `INVALID_PROFILE`, field=`expirationTime`; empty fraction. |
| C31 | Expiration is valid but earlier than the test clock | Client creation succeeds; no request or expiry failure during initialization. |
| C32 | Set each optional field to null independently and together | Client returned; equivalent to both fields being absent. |
| C33 | Set each required field to null individually | `INVALID_PROFILE`, identifying that field. |
| C34 | Repeat a top-level key with equal or different values | `INVALID_JSON`. |
| C35 | Repeat a key inside an unknown nested object, including an escaped spelling of the same decoded key | `INVALID_JSON`. |
| C36 | Catch any initialization failure | Public base exception exposes the expected `code` and `field`. |
| C37 | Exercise each SDK validation failure above | SDK message matches its fixed template; native diagnostic wording is not asserted. |
| C38 | Expiration omits seconds, omits the time, or uses an offset such as `+0200` | `INVALID_PROFILE`, field=`expirationTime`; outside the protocol timestamp format. |
| C39 | A valid timestamp's offset moves its UTC value outside years 1–9999 | Accept; retain exact UTC seconds and fraction without overflow. |

### Share-list arguments

Invalid cases must invoke no HTTP/session factory and send no request. Valid cases specify values passed toward transport; URL encoding and dispatch are covered separately.

| ID | Input / condition | Required result |
| --- | --- | --- |
| L01 | Empty PageRequest, or both fields unset/null | No pagination query parameters; first page uses server defaults. |
| L02 | `maxResults` = `0`, `100`, or `2147483647` | Each integer forwarded unchanged. |
| L03 | `maxResults` = `-1`, `2147483648`, `"100"`, `true`, or `1.5` | `INVALID_ARGUMENT`, field=`maxResults`. |
| L04 | `pageToken` unset/null or `""` | Token parameter omitted. |
| L05 | `pageToken` = `"a+b /?&="` | Exact nonempty string forwarded, without trimming or decoding. |
| L06 | `pageToken` = `123` or `false` | `INVALID_ARGUMENT`, field=`pageToken`. |
| L07 | `maxResults=-1`, `pageToken=123` | First failure identifies `maxResults`. |
| L08 | `maxResults=0`, `pageToken="next"` | Both parameters retained; no local empty-page result synthesized. |
| L09 | Explicit `None`/`null` or wrongly typed PageRequest argument, where expressible | `INVALID_ARGUMENT`, field=`pageRequest`, fixed message; no transport/session factory invocation or request. |

### Request construction

Observe outgoing requests with a local HTTP fixture; compare decoded query parameters, not their ordering or equivalent encoding spellings.

| ID | Input / condition | Required result |
| --- | --- | --- |
| R01 | Base profile, `maxResults=100` | GET `/open-sharing/shares`; query `maxResults=100`; exact bearer header; empty body. |
| R02 | Both pagination fields unset | Same path; no query parameters; empty body. |
| R03 | Token = `a+b /?&=` | One `pageToken` parameter; decoded value equals the input exactly; no injected parameters or fragment. |
| R04 | `maxResults=0`, token=`next` | Both parameters present, including literal decimal `0`. |
| R05 | Token = `a%2Bb` | Server-decoded token remains literal `a%2Bb`, not `a+b`; operation code does not pre-decode or pre-encode. |

### Share-list responses

| ID | Input / condition | Required result |
| --- | --- | --- |
| S01 | `200` with multiple shares, including all optional fields | One page; exact share order and supplied metadata preserved, including every properties entry. |
| S02 | `200` with missing `items` or `items: []`, separately | Empty collection. |
| S03 | Missing `nextPageToken` or `nextPageToken: ""`, separately | No continuation token. |
| S04 | `nextPageToken: "a+b /?&="` | Exact token retained without trimming, decoding, or encoding. |
| S05 | `items: []` with a nonempty continuation token | Empty collection and token retained. |
| S06 | Share contains only `name` | Share returned; optional metadata absent. |
| S07 | Page contains a continuation token | No automatic request for the next page. |
| S08 | Valid page has unknown envelope/share fields, including null or other JSON values, alongside known share metadata | Return the page; ignore unknown fields; preserve known metadata and every `properties` entry. |
| S09 | Response root is a non-object JSON value, including null | `INVALID_RESPONSE`; no retry. |
| S10 | Supplied `items` is null or any non-array JSON type | `INVALID_RESPONSE`; no retry. |
| S11 | An `items` entry is null or any non-object JSON type | `INVALID_RESPONSE`; no retry. |
| S12 | A share's `name` is missing, null, or any non-string JSON type | `INVALID_RESPONSE`; no retry. |
| S13 | Each of `nextPageToken`, `id`, `displayName`, and `comment` is supplied as null or a non-string JSON type, separately | `INVALID_RESPONSE`; no coercion or retry. |
| S14 | Supplied `properties` is null or any non-object JSON type | `INVALID_RESPONSE`; no retry. |
| S15 | A `properties` value is null or any non-string JSON type | `INVALID_RESPONSE`; no coercion or retry. |
| S16 | Valid strings contain mixed case, Unicode, or surrounding whitespace; `id` is an opaque non-UUID string | Exact contents retained; no additional string-format validation. |

### Concurrency

Use controlled thread barriers/events and injected retry waits rather than timing-dependent sleeps.

| ID | Input / condition | Required result |
| --- | --- | --- |
| CC01 | Two concurrent first `LIST_SHARES` calls with distinct page requests | One session created; operations execute serially; each receives its own response. |
| CC02 | First operation is paused during retry backoff; second call arrives | Second operation sends no request until the first finishes, including its retry loop. |
| CC03 | Operation acquires the lock before concurrent close | Close waits; operation completes and releases its response before session cleanup. |
| CC04 | Close acquires the lock before an unused client's valid operation | Operation fails with `CLIENT_CLOSED`; zero session allocations and zero requests. |
| CC05 | Two instances with the same profile; one request is held in flight | The other instance can complete independently using its own session. |
| CC06 | First operation fails; another valid operation is waiting | Lock released on failure; the waiting operation can proceed. |
| CC07 | Two close calls overlap after session creation; cleanup succeeds | Session released once; both close calls return successfully. |
| CC08 | Profile expires while an operation waits behind another call | Waiting operation fails with `PROFILE_TOKEN_EXPIRED` after acquiring the lock; it sends no request. |

### Dispatch, timeouts, setup, and retries

Use injected clocks, sleepers, and failure outcomes; no real backoff waits. Test expiration immediately before, exactly at, and immediately after expiry. First-use HTTP creation, reuse, and setup failures are included.

| ID | Input / condition | Required result |
| --- | --- | --- |
| T01 | Already expired profile on first call | `PROFILE_TOKEN_EXPIRED`; zero session-factory calls; zero HTTP requests. |
| T02 | Two sequential calls with valid/no declared expiration | One successful session creation; same session used for both calls. |
| T03 | Clock crosses expiration during session creation | `PROFILE_TOKEN_EXPIRED`; session created but zero HTTP requests. |
| T04 | Clock equals expiration before dispatch | Expired under `now >= expiration`; zero HTTP requests. |
| T05 | No timeout overrides | HTTP attempts configured with 10-second connect and 120-second read limits. |
| T06 | Explicit connect/read overrides | Attempts use caller values, including later attempts; profile is not modified. |
| T07 | Connection established, then response stalls past configured read limit | Read inactivity timeout; apply the network/body-read contracts, preserving any received status. |
| T08 | Response data continues arriving within the read limit | Read timeout measures inactivity, not total response duration. |
| T09 | `429`, `500`, `503`, then success | 4 attempts; waits of 1, 2, and 4 seconds; return success. |
| T10 | Four retryable failures | 4 attempts; waits of 1, 2, and 4 seconds; surface the fourth failure; no fifth attempt or further wait. |
| T11 | `400`, `401`, `403`, or `404`, separately | 1 attempt; no retry wait; surface the failure. |
| T12 | Connection timeout, read timeout, or connection reset, separately, then success | 2 attempts; one 1-second wait; return success. |
| T13 | Certificate failure, cancellation, or malformed JSON in a completed `200` response, separately | No retry or backoff; preserve the failure outcome. |
| T14 | Profile expires during backoff after a retryable failure | `PROFILE_TOKEN_EXPIRED`; no subsequent HTTP dispatch. |
| T15 | Observe HTTP-library retry configuration and outgoing attempts | Automatic library retries disabled; transport's attempt count matches actual dispatches. |
| T16 | First attempt succeeds | 1 attempt; no retry wait. |
| T17 | No declared expiration; first attempt delivers data within the read inactivity limit for 10 minutes, then encounters a connection reset; second attempt succeeds | 2 attempts; one 1-second wait; elapsed time alone does not prevent the retry. |
| T18 | Operational session creation failure, then a later explicit operation | First call: `CLIENT_ERROR`, no request/backoff, session uninitialized. Second call may initialize and send normally. |
| T19 | Programming or process-fatal failure during session creation | Original native failure propagates; no request/backoff. |
| T20 | Operational request-setup failure contains credentials in native diagnostics | `CLIENT_ERROR`; no retry or unsafe native text/causes; no request sent for an invalid authentication header. |
| T21 | Clock fraction is `.123456`, expiration in the same UTC second is `.123456000000000001`, then the clock advances past expiry | First call dispatches; later call fails locally with `PROFILE_TOKEN_EXPIRED` and sends no additional request. |

### Network and body-read failures

| ID | Input / condition | Required result |
| --- | --- | --- |
| N01 | Four connection timeouts, read timeouts before response headers, or connection resets before response headers, separately | 4 attempts; waits of 1/2/4 seconds; final `NETWORK_ERROR`; no HTTP status or server error code; safe diagnostic identifies the failure kind. |
| N02 | Certificate validation fails | `NETWORK_ERROR`; 1 attempt; no retry wait; no HTTP status or server error code. |
| N03 | Four retryable failures before response headers, with a different final failure kind | Expose the fourth failure's diagnostic after the agreed retries. |
| N04 | Native HTTP-library exception text/cause contains injected credentials or a sensitive request URL | Public errors and logs exclude those values and unsafe native exception chains. |
| N05 | Four `200` responses whose bodies time out or reset, separately | 4 attempts; waits of 1/2/4 seconds; final `NETWORK_ERROR`, status `200`; no partial result. |
| N06 | `403` response whose body times out or resets, separately | `SERVER_ERROR`, status `403`, absent server error code, safe fallback message; 1 attempt; no retry wait. |
| N07 | Four `429` or four `503` responses with body-read failures, separately | 4 attempts; waits of 1/2/4 seconds; final `SERVER_ERROR` retains the received status; server error code absent. |
| N08 | First `200` body resets after partial share data; retry returns a complete valid page | Repeat the same page request; return only the complete retry result; no partial data merged. |
| N09 | Connection attempt is explicitly refused | `NETWORK_ERROR`; one attempt; no retry wait; HTTP status and server error code absent; safe message identifies connection refusal. |
| N10 | DNS resolution fails on all four attempts | Four attempts; waits of 1/2/4 seconds; final `NETWORK_ERROR` identifies DNS resolution failure without native exception text or causes; HTTP status and server error code absent. |
| N11 | DNS resolution fails, then a later attempt succeeds | Repeat the same request under the discovery retry policy; return the successful page and stop retrying. |
| N12 | Other network I/O failure before headers or while reading a `200`, separately | `NETWORK_ERROR`; one attempt, no wait; retain `200` only if received; omit unsafe native text/causes. |
| N13 | Other network I/O failure while reading an HTTP error response | `SERVER_ERROR` with known status and safe fallback message; apply status-based retries. |

### Cancellation

| ID | Input / condition | Required result |
| --- | --- | --- |
| K01 | Cancellation is observed before response headers | Native cancellation outcome above; no retry or backoff. |
| K02 | Cancellation is observed while reading a success or error response, separately | Run response cleanup; surface cancellation without partial results or retry, even after a retryable HTTP status. |
| K03 | Cancellation is observed during retry backoff | Prior response released; surface cancellation; no subsequent request. |
| K04 | Ordinary read timeout without cancellation | Preserve the agreed timeout error and retry policy; do not translate into cancellation. |

### HTTP errors and invalid bodies

| ID | Input / condition | Required result |
| --- | --- | --- |
| E01 | `403` with `errorCode: "PERMISSION_DENIED"`, `message: "Access denied"` | Public base exception with SDK code `SERVER_ERROR`, HTTP status `403`, and those server error fields; no retry. |
| E02 | `401` with a valid protocol error body | Public base exception retains status and server error fields; no retry. |
| E03 | Four `500` responses with distinct valid error messages | After 4 attempts and 1/2/4-second waits, expose `SERVER_ERROR` with the fourth response's status, server code, and message. |
| E04 | Completed `200` response contains malformed JSON or `items: 123`, separately | `INVALID_RESPONSE`; 1 attempt; no retry wait. |
| E05 | Completed `403` response contains HTML instead of protocol error JSON | `SERVER_ERROR`, HTTP status `403`, absent server error code, safe default message; 1 attempt. |
| E06 | Four completed `503` responses have unreadable error bodies | 4 attempts; waits of 1/2/4 seconds; final `SERVER_ERROR` retains status `503`; no parser exception replaces it. |
| E07 | Completed `503` has an unreadable error body, followed by a valid `200` share page | 2 attempts; one 1-second wait; return the page. |
| E08 | `403` with a non-object JSON error body | `SERVER_ERROR`, status `403`, absent server error code; message `OpenSharing request failed with HTTP status 403.`; no retry. |
| E09 | `403`; either `errorCode` or `message` is missing, null, or a non-string JSON type, separately | `SERVER_ERROR`, status `403`, absent server error code, fixed fallback message; no coercion or retry. |
| E10 | Valid error body contains unfamiliar `errorCode: "NEW_PROVIDER_ERROR"` | Preserve the code and message with the received HTTP status; apply status-based retries. |
| E11 | Valid error body contains additional fields, including null values | Ignore additional fields; preserve the two defined string fields and HTTP status. |

### Response cleanup

| ID | Input / condition | Required result |
| --- | --- | --- |
| H01 | Successful share-list call | Response released before return; page data remains accessible; session retained. |
| H02 | HTTP error, body-read failure, JSON decoding failure, or response-validation failure, separately | Each obtained response released before the attempt exits; session retained. |
| H03 | Retryable HTTP failure followed by success | Failed response released before the backoff wait and next attempt; successful response released before return. |
| H04 | Two sequential calls on one client | Responses from both calls released; retained session reused across calls. |
| H05 | Request fails or is cancelled, and response cleanup also fails | Original failure remains primary; unchanged retry eligibility; no unsafe cleanup text/causes. |
| H06 | Successful response, then response cleanup fails | `CLIENT_ERROR`; one attempt; no backoff; no unsafe cleanup text/causes. |

### Client close

| ID | Input / condition | Required result |
| --- | --- | --- |
| CL01 | Create and immediately close | Client closed; zero HTTP/session factory calls; zero requests. |
| CL02 | Make a request, then close | Retained session released; close sends no request. |
| CL03 | Successfully close twice | Second close performs no further allocation, release, or request. |
| CL04 | Close an unused client, then call `LIST_SHARES` with valid arguments | `CLIENT_CLOSED`; zero session factory calls and zero requests. |
| CL05 | Use a client, close it, then call `LIST_SHARES` with valid arguments | `CLIENT_CLOSED`; no session recreation or new request. |
| CL06 | Exit a context-manager / try-with-resources block normally or by raising, separately | Client automatically closed; block exception propagates when cleanup succeeds. |
| CL07 | Explicit close fails during session cleanup | `CLIENT_ERROR`; HTTP status/server code absent; no automatic retry; further valid operations fail with `CLIENT_CLOSED`. |
| CL08 | Failed cleanup, then a successful explicit close, then close again | Retry the retained session's cleanup once on the second call; third call is a no-op; no session allocation or HTTP request. |
| CL09 | Block raises, and automatic close fails too | Original block exception remains primary; client stays closed; unfinished cleanup remains available to explicit close. Java's suppressed close error is sanitized. |
| CL10 | Block succeeds, but automatic close fails | Public base exception with `CLIENT_ERROR`; no HTTP status/server code; client stays closed. |

## Protocol references

- [Profile protocol](https://github.com/OpenSharing-IO/OpenSharing/blob/e4a2ca0fe73b97bc023b7216209e1bc1b25d6b05/spec/protocols/OVERVIEW.md).
- [Share-list protocol](https://github.com/OpenSharing-IO/OpenSharing/blob/e4a2ca0fe73b97bc023b7216209e1bc1b25d6b05/spec/protocols/SHARES.md).

Reference-server compatibility was checked at OpenSharing `e4a2ca0`
(`0.2.1-SNAPSHOT`); upstream reuse was inspected at Delta Sharing `9561151`.
