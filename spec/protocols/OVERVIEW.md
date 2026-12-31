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
| expirationTime          | The bearer token's expiration time. If omitted, clients treat the token as non-expiring. See [Profile expiration](#profile-expiration) for its format and client compatibility rules. | [optional] |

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

### Profile expiration

Providers supplying `expirationTime` must use an [RFC 3339 `date-time`](https://www.rfc-editor.org/rfc/rfc3339.html#section-5.6)
string with uppercase `T` and `Z`. Clients must accept fractional seconds beyond
their supported precision and may truncate excess digits for local expiration checks.

For compatibility, clients must accept profiles with missing, null, or
unrecognized string `expirationTime` values and skip local expiration checks for
those values. This includes legacy forms and valid RFC 3339 timestamps that the
client cannot parse, such as unsupported leap seconds. The server remains
responsible for validating the bearer token.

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
