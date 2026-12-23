<!-- START doctoc generated TOC please keep comment here to allow auto update -->
<!-- DON'T EDIT THIS SECTION, INSTEAD RE-RUN doctoc TO UPDATE -->
# OpenSharing Protocol

<!-- END doctoc generated TOC please keep comment here to allow auto update -->

This document describes the OpenSharing Protocol's general concepts, including the profile file format and naming requirements.

## Profile File Format

A profile file is a JSON file that contains the information for a recipient to access shared data on a OpenSharing server. There are a few fields in this file as listed below.

| Field Name              | Description                                                                                                                                                                                                                                                                                                                  | Note       |
| ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------- |
| shareCredentialsVersion | The file format version of the profile file. This version will be increased whenever non-forward-compatible changes are made to the profile format. When a client is running an unsupported profile file format version, it should show an error message instructing the user to upgrade to a newer version of their client. | [required] |
| endpoint                | The url of the sharing server.                                                                                                                                                                                                                                                                                               | [required] |
| icebergEndpoint         | The url of the sharing server's Iceberg REST catalog endpoint. If provided, it must be `{endpoint}/iceberg`.                                                                                                                                                                                                                 | [optional] |
| bearerToken             | The [bearer token](https://tools.ietf.org/html/rfc6750) to access the server.                                                                                                                                                                                                                                                | [required] |
| expirationTime          | The expiration time of the bearer token in [ISO 8601 format](https://www.w3.org/TR/NOTE-datetime). This field is optional and if it is not provided, the bearer token can be seen as never expire.                                                                                                                           | [optional] |

Example:

```json
{
  "shareCredentialsVersion": 1,
  "endpoint": "https://sharing.opensharing.io/open-sharing",
  "icebergEndpoint": "https://sharing.opensharing.io/open-sharing/iceberg",
  "bearerToken": "<token>",
  "expirationTime": "2021-11-12T00:12:29.0Z"
}
```

or

```json
{
  "shareCredentialsVersion": 1,
  "endpoint": "https://sharing.opensharing.io/open-sharing",
  "bearerToken": "<token>"
}
```

OpenSharing servers that share tables in Iceberg format may optionally provide an `icebergEndpoint` in the profile file. If provided, it must be `{endpoint}/iceberg`. Clients must not assume `icebergEndpoint` is present and should handle its absence gracefully.

When supplied, `expirationTime` must be a complete date and time in the following
form from the referenced [W3C date/time profile](https://www.w3.org/TR/NOTE-datetime):

```text
YYYY-MM-DDTHH:MM:SS[.fraction](Z|+HH:MM|-HH:MM)
```

Seconds and a timezone are required. The calendar date, clock time, and numeric
offset must be valid under that profile; `T` and `Z` are literal uppercase
characters. A fraction is optional. If present, it consists of a decimal point
followed by one or more decimal digits, with no maximum number of digits.

The timezone offset determines the UTC instant, and every fractional digit
contributes to its exact value. Different representations of the same instant
are equivalent.

| Example | Meaning |
| --- | --- |
| `2026-12-31T12:00:00Z` | UTC, without a fractional second. |
| `2026-12-31T14:00:00+02:00` | The same instant as the preceding example. |
| `2026-12-31T12:00:00.123456789123Z` | Valid, with twelve fractional digits. |
| `2026-12-31T12:00:00` | Invalid: timezone missing. |
| `2026-12-31T14:00:00+0200` | Invalid: numeric offsets require a colon. |
| `2026-12-31` | Invalid: time missing. |

## Names

Share, Schema, and shared objects are identifiable by names. To ensure compatibility and avoid issues across different sharing servers, the following limitations apply for object names:

- Object names cannot exceed 255 characters.
- The following special characters are not allowed for all object names:
  - Space (` `)
  - Forward slash (`/`)
  - All ASCII control characters (`00-1F` hex)
  - The DELETE character (`7f` hex)
- Schema and shared object names additionally do not allow special character Period (`.`)
- Object names are case-insensitive
