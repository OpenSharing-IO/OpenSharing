# Apache Polaris catalog connector

With `catalog.type=polaris`, the standalone OpenSharing server shares the Iceberg tables of an
[Apache Polaris](https://polaris.apache.org) server. Providers sign in to the provider API with
their Polaris tokens and share the tables Polaris lets them read. Recipients read those tables
through the share's Iceberg REST catalog, or with temporary table credentials, with no Polaris
account of their own.

> **Status:** new. Its unit tests run against a fake Polaris. `PolarisContainerTest` also runs it
> against Apache Polaris 1.10.0 in a container, with [floci](https://github.com/floci-io/floci)
> standing in for S3, STS and IAM; it needs Docker, and is skipped without it. That test makes the
> Polaris calls in steps 2 to 4 below, runs the OpenSharing server on that Polaris, makes step 6's
> provider calls, and reads the shared table as the recipient through the share's Iceberg REST
> catalog and temporary table credentials. Step 7's Spark client hasn't been run against it.

- [How it works](#how-it-works)
- [Run OpenSharing with Polaris](#run-opensharing-with-polaris)
- [Settings](#settings)
- [Limitations](#limitations)
- [Troubleshooting](#troubleshooting)

## How it works

### Tables

A table's full name in OpenSharing is `catalog.namespace.table`, such as
`sales.marketing.campaigns`: the Polaris catalog, the levels of the table's namespace, then the
table. Polaris allows dots in names, so a part that has one is quoted in backticks:
`` sales.eu.`marketing.campaigns` `` is the table `marketing.campaigns` in the namespace `eu`,
while `sales.eu.marketing.campaigns` is the table `campaigns` in the namespace `eu.marketing`.
Polaris doesn't allow backticks in names, so quoting is never ambiguous. A share names a table by
the last two parts of its full name, split at every dot, unless you give it a `sharedAs`: add a
table whose name is quoted with one, such as `"sharedAs": "eu.marketing_campaigns"`.

Only Iceberg tables are shared. A shared table's `accessModes` is `["dir"]`: recipients read its
files themselves, with credentials the server vends, through the share's Iceberg REST catalog or
Generate Temporary Table Credential. The share records the table's Iceberg `table-uuid`, so a
table dropped and created again under the same name isn't served in its place.

### Who each call runs as

| Request | OpenSharing checks | Polaris call, and whose token it carries |
|---|---|---|
| Every provider request | That the token's scope is `PRINCIPAL_ROLE:ALL` or includes the provider role | Authenticates the provider: the provider's |
| Create a share or recipient; read or grant one the provider doesn't own | — | Checks the privilege's principal role: the provider's |
| Transfer the ownership of a share or recipient | That the transfer is the request's only change | Checks the admin role: the provider's |
| Change or delete a share or recipient | That the provider owns it | — |
| Add a table to a share | That the provider owns the share | Loads the table with vended credentials: the provider's. Loads it again: the server's |
| Every recipient request | The recipient's token and grant, in its own database | Loads the table: the server's |

Polaris never sees a recipient or their token. Polaris has no way for one principal to act as
another, so every call made for a recipient runs as the server's own principal, whose client
credentials the server is configured with.

Polaris checks the provider's access to a table when they add it: it vends credentials only to a
caller with `TABLE_READ_DATA` on the table. The server drops those credentials, since they may
allow writes, and loads the table again as its own principal; both loads must find the same table.
After that, Polaris checks the server's access on every read: revoking the provider's access in
Polaris doesn't stop the share. Remove the table from the share, or the server's access to it, for
that. Recipients don't see a table the server's principal may no longer read, and the server logs
a warning that names it.

### Sharing privileges

Polaris has no share or recipient privileges, so OpenSharing's four sharing privileges have no
Polaris counterpart:

| Privilege | Lets a provider |
|---|---|
| `CREATE_SHARE` | create shares |
| `CREATE_RECIPIENT` | create recipients |
| `USE_SHARE` | list and read every share, not only their own |
| `USE_RECIPIENT` | list and read every recipient, and grant their shares to recipients they don't own |

Each maps to membership in a Polaris principal role you name in `catalog.polaris.roles.*`. The
roles need no grants: only membership is checked. A privilege with no role is held by no one, so
with none set, no provider can create a share or recipient. Members of the admin role,
`catalog.polaris.roles.admin`, which is `service_admin` by default, are admins of the catalog, who
may transfer the ownership of any share or recipient. The admin role grants no sharing privilege:
an admin who shares needs the roles as any provider does, which a service admin can assign
themselves. `ALL` can't be one of these roles: `PRINCIPAL_ROLE:ALL` means every role a principal
holds.

A principal can't list its own roles in Polaris, but Polaris accepts a token scoped to a role only
when its principal holds the role. So to check a role, the server exchanges the provider's token at
Polaris's token endpoint for one scoped to `PRINCIPAL_ROLE:<role>`, and tries it. This works
whichever authorizer Polaris runs, its own or OPA. Polaris exchanges a token only for a scope it
already covers, so a provider's token must cover each role it's checked for.

### Providers' tokens

A provider's token must be issued with `scope=PRINCIPAL_ROLE:ALL`, or with a scope that includes
the provider role, `catalog.polaris.roles.provider`. Any other token is refused with a 403, even
one Polaris accepts. What a provider does to the shares and recipients they own checks no role, so
a token narrowed to other roles, such as one handed to a job, would otherwise act as its owner in
full: it could, for example, rotate a recipient's token and read the share through the new one.

- **`PRINCIPAL_ROLE:ALL`** works whichever privileges the provider uses, and can share any table
  the provider can read through any of their roles.
- **A token naming the provider role**, such as `scope=PRINCIPAL_ROLE:opensharing_provider`, works
  only for a principal who holds that role: Polaris rejects a token naming a role its principal
  doesn't hold. Such a token can use only the roles it names, so it must also name the role of each
  privilege it uses, and can share only the tables those roles can read. Naming one role for both,
  as the walkthrough below does with `opensharing_provider`, keeps it to one.

With `catalog.polaris.roles.provider` unset, only `PRINCIPAL_ROLE:ALL` tokens are accepted.

Nothing Polaris says about a provider's token is reused: each provider request asks Polaris again.
So a role granted or revoked in Polaris, or a principal Polaris no longer accepts, takes effect on
the provider's next request. A request costs one call to Polaris to check the token, and two more
when it checks a role, one to exchange the token and one to try it: the privilege's role, or the
admin role when the provider transfers ownership. A privilege with no role costs one more call, to
check the token again, before it's refused.

A provider is known by their Polaris principal's id, the `principalId` in the tokens Polaris
issues, so a principal dropped and created again under the same name doesn't own the old one's
shares. Transferring a share's ownership takes that id.

### Credentials

Recipients' credentials are only ever vended to the server's token, never to a provider's.
Polaris vends credentials that can write to a token whose roles may write, and the server can't
see its role's grants, so the server's principal must hold a role that can only read, and
`catalog.polaris.scope` must name that one role. Polaris sets how long the credentials last, and
recipients refresh them through the share's Iceberg REST catalog.

The connector takes the S3, S3-compatible, ADLS and GCS credentials Polaris vends under the
property names of Iceberg's file IO. For an S3-compatible store, they carry the endpoint and the
addressing style Polaris names, and the region `us-east-1` unless the catalog's storage
configuration in Polaris names one; set it there for a store that checks the region. AWS S3
itself, which Polaris names no endpoint for, is always read with virtual-hosted addressing.

A table that keeps files outside its location, through `write.data.path` or
`write.metadata.path`, can't be read with credentials for that location, so it isn't shared.

## Run OpenSharing with Polaris

You need:

- a Polaris 1.10 server, the release the tests run against, whose realm issues its own tokens:
  `polaris.authentication.type` is `internal`, the default, or `mixed`;
- a Polaris catalog whose storage Polaris can vend credentials for, such as S3 through an IAM role;
  this guide calls it `sales`, with a table `marketing.campaigns`;
- Java 17 and Maven, to build the server, and `curl` and `jq` for the commands below.

The commands use these variables. Add `-H "Polaris-Realm: <realm>"` to every Polaris call if your
realm isn't Polaris's default one.

```bash
POLARIS=https://polaris.example.com   # Polaris's address
SHARING=https://sharing.example.com   # where recipients reach the OpenSharing server
```

### 1. Get a Polaris service admin token

```bash
ADMIN_TOKEN=$(curl -s "$POLARIS/api/catalog/v1/oauth/tokens" \
  -d grant_type=client_credentials -d client_id=<root client id> \
  -d client_secret=<root client secret> -d scope=PRINCIPAL_ROLE:ALL | jq -r .access_token)
POLARIS_ADMIN=(-H "Authorization: Bearer $ADMIN_TOKEN" -H "Content-Type: application/json")
```

### 2. Create the server's principal

The OpenSharing server reads shared tables for recipients as this principal. Keep the `clientId`
and `clientSecret` the call returns: Polaris shows the secret only once.

```bash
curl -s "$POLARIS/api/management/v1/principals" "${POLARIS_ADMIN[@]}" \
  -d '{"principal": {"name": "opensharing"}}' | jq .credentials
```

### 3. Let it read what may be shared, and nothing else

Give the principal one principal role, `opensharing_reader`, that holds `TABLE_READ_DATA` through a
catalog role in `sales`. Don't give it `TABLE_WRITE_DATA`, `CATALOG_MANAGE_CONTENT` or any role
that holds them: Polaris would vend it credentials that can write, and those reach recipients.

```bash
curl -s "$POLARIS/api/management/v1/principal-roles" "${POLARIS_ADMIN[@]}" \
  -d '{"principalRole": {"name": "opensharing_reader"}}'
curl -s -X PUT "$POLARIS/api/management/v1/principals/opensharing/principal-roles" \
  "${POLARIS_ADMIN[@]}" -d '{"principalRole": {"name": "opensharing_reader"}}'
curl -s "$POLARIS/api/management/v1/catalogs/sales/catalog-roles" "${POLARIS_ADMIN[@]}" \
  -d '{"catalogRole": {"name": "opensharing_reader"}}'
curl -s -X PUT \
  "$POLARIS/api/management/v1/catalogs/sales/catalog-roles/opensharing_reader/grants" \
  "${POLARIS_ADMIN[@]}" -d '{"grant": {"type": "catalog", "privilege": "TABLE_READ_DATA"}}'
curl -s -X PUT \
  "$POLARIS/api/management/v1/principal-roles/opensharing_reader/catalog-roles/sales" \
  "${POLARIS_ADMIN[@]}" -d '{"catalogRole": {"name": "opensharing_reader"}}'
```

To share only some of the catalog, grant `TABLE_READ_DATA` on a namespace instead, such as
`{"grant": {"type": "namespace", "namespace": ["marketing"], "privilege": "TABLE_READ_DATA"}}`.

### 4. Let providers share

Create a principal role for the sharing privileges, or reuse one you have, and assign it to each
provider, here the principal `alice`. One role can grant several privileges.

```bash
curl -s "$POLARIS/api/management/v1/principal-roles" "${POLARIS_ADMIN[@]}" \
  -d '{"principalRole": {"name": "opensharing_provider"}}'
curl -s -X PUT "$POLARIS/api/management/v1/principals/alice/principal-roles" \
  "${POLARIS_ADMIN[@]}" -d '{"principalRole": {"name": "opensharing_provider"}}'
```

A provider also needs `TABLE_READ_DATA` on every table they share, through any of their principal
roles. If they don't have it yet, grant it, here on the `marketing` namespace through the same
role:

```bash
curl -s "$POLARIS/api/management/v1/catalogs/sales/catalog-roles" "${POLARIS_ADMIN[@]}" \
  -d '{"catalogRole": {"name": "marketing_reader"}}'
curl -s -X PUT \
  "$POLARIS/api/management/v1/catalogs/sales/catalog-roles/marketing_reader/grants" \
  "${POLARIS_ADMIN[@]}" -d '{"grant": {"type": "namespace", "namespace": ["marketing"],
                             "privilege": "TABLE_READ_DATA"}}'
curl -s -X PUT \
  "$POLARIS/api/management/v1/principal-roles/opensharing_provider/catalog-roles/sales" \
  "${POLARIS_ADMIN[@]}" -d '{"catalogRole": {"name": "marketing_reader"}}'
```

### 5. Start the OpenSharing server

Build the server, then start it with the Polaris settings, as environment variables or
`-D` options:

```bash
mvn -f server/pom.xml -pl opensharing-server -am clean package -DskipTests

export SERVER_PUBLIC_URL=$SHARING
export CATALOG_TYPE=polaris
export CATALOG_POLARIS_URI=$POLARIS
# export CATALOG_POLARIS_REALM=<realm>   # if your realm isn't Polaris's default one
export CATALOG_POLARIS_CLIENT_ID=<the opensharing principal's clientId>
export CATALOG_POLARIS_CLIENT_SECRET=<its clientSecret>
export CATALOG_POLARIS_SCOPE=PRINCIPAL_ROLE:opensharing_reader
export CATALOG_POLARIS_ROLES_PROVIDER=opensharing_provider
export CATALOG_POLARIS_ROLES_CREATE_SHARE=opensharing_provider
export CATALOG_POLARIS_ROLES_CREATE_RECIPIENT=opensharing_provider
java -jar server/opensharing-server/target/opensharing-server-*-exec.jar
```

The server fetches its token from Polaris as it starts, and tries it, so Polaris must be reachable
then. It fails to start if:

- Polaris refuses its credentials;
- Polaris rejects the token because the principal doesn't hold the role `catalog.polaris.scope`
  names: Polaris issues a token for any role, and rejects one the principal doesn't hold only
  when it's used;
- that role can manage Polaris, as `service_admin` can: Polaris would vend it credentials that
  can write;
- Polaris accepts the server's token scoped to `PRINCIPAL_ROLE:service_admin`. Either the
  server's principal is a service admin, which it mustn't be, or Polaris accepts a token of a role
  its principal doesn't hold, and the connector couldn't check providers' roles: every provider
  would hold every role.

By default the server keeps shares and recipients in an in-memory H2 database, which is lost when
it stops; see `hibernate.properties` to keep them in PostgreSQL or MySQL.

### 6. Share a table

As `alice`, get a Polaris token and use it with the provider API: create a share, add the table,
create a recipient, and grant them the share.

```bash
ALICE_TOKEN=$(curl -s "$POLARIS/api/catalog/v1/oauth/tokens" \
  -d grant_type=client_credentials -d client_id=<alice's client id> \
  -d client_secret=<alice's client secret> -d scope=PRINCIPAL_ROLE:ALL | jq -r .access_token)
PROVIDER="$SHARING/api/1.0/opensharing/provider"
AS_ALICE=(-H "Authorization: Bearer $ALICE_TOKEN" -H "Content-Type: application/json")

curl -s "$PROVIDER/shares" "${AS_ALICE[@]}" -d '{"name": "q1_marketing"}'
curl -s -X PATCH "$PROVIDER/shares/q1_marketing" "${AS_ALICE[@]}" -d '{"updates": [
  {"action": "ADD", "dataObject": {"name": "sales.marketing.campaigns", "type": "TABLE",
                                   "sharedAs": "marketing.campaigns"}}]}'
curl -s "$PROVIDER/recipients" "${AS_ALICE[@]}" \
  -d '{"name": "beta_corp", "authenticationType": "TOKEN", "tokenExpirationDays": 30}' \
  | jq -r .activationUrl
curl -s -X PATCH "$PROVIDER/shares/q1_marketing/permissions" "${AS_ALICE[@]}" \
  -d '{"changes": [{"recipientName": "beta_corp", "add": ["SELECT"]}]}'
```

Send the activation URL to the recipient over a channel you trust. It can be redeemed once.

### 7. Read the table as the recipient

The recipient opens the activation URL, which downloads their profile file, `config.share`. Its
`icebergEndpoint` is the share's Iceberg REST catalog, and its `bearerToken` authenticates them:

```bash
curl -s -o config.share "<activation URL>"
```

With Spark and Iceberg's Spark runtime, for example:

```properties
spark.sql.catalog.shared=org.apache.iceberg.spark.SparkCatalog
spark.sql.catalog.shared.type=rest
spark.sql.catalog.shared.uri=<icebergEndpoint>
spark.sql.catalog.shared.warehouse=q1_marketing
spark.sql.catalog.shared.token=<bearerToken>
spark.sql.catalog.shared.header.X-Iceberg-Access-Delegation=vended-credentials
```

```sql
SELECT * FROM shared.marketing.campaigns;
```

Any client with an Iceberg REST catalog reads it the same way. A client that reads Iceberg
metadata itself can instead get the table's `location` from List Tables and credentials for it
from `temporary-table-credentials`.

## Settings

In `server.properties`, as a `-D` option, or as an environment variable in upper snake case, such
as `CATALOG_POLARIS_CLIENT_SECRET` for `catalog.polaris.client-secret`.

| Setting | |
|---|---|
| `catalog.type` | `polaris` |
| `catalog.polaris.uri` | Polaris's address, such as `https://polaris.example.com`: https, or http for a loopback address only, such as `http://127.0.0.1:8181`, since the server sends Polaris its client secret and providers' tokens. The server calls both Polaris's catalog API, `/api/catalog/v1`, and its management API, `/api/management/v1`, where it checks tokens, so both must be reachable at this address. Required |
| `catalog.polaris.client-id` | The client id of the server's own Polaris principal. Required |
| `catalog.polaris.client-secret` | That principal's client secret. Required; prefer the environment variable to the file |
| `catalog.polaris.scope` | The one principal role the server's tokens carry, such as `PRINCIPAL_ROLE:opensharing_reader`; not `PRINCIPAL_ROLE:ALL`. Required |
| `catalog.polaris.realm` | The realm, sent in the `Polaris-Realm` header. Optional |
| `catalog.polaris.roles.provider` | The principal role a provider's token may name instead of `PRINCIPAL_ROLE:ALL`, by its name alone, such as `opensharing_provider`; see [Providers' tokens](#providers-tokens). Optional: unset, only `PRINCIPAL_ROLE:ALL` tokens are accepted |
| `catalog.polaris.roles.create-share` | The principal role that grants `CREATE_SHARE`, by its name alone, such as `opensharing_provider`. Optional |
| `catalog.polaris.roles.create-recipient` | The principal role that grants `CREATE_RECIPIENT`. Optional |
| `catalog.polaris.roles.use-share` | The principal role that grants `USE_SHARE`. Optional |
| `catalog.polaris.roles.use-recipient` | The principal role that grants `USE_RECIPIENT`. Optional |
| `catalog.polaris.roles.admin` | The principal role whose members are admins of the catalog, who may transfer ownership; it grants no sharing privilege. `service_admin` by default |

## Limitations

- **Iceberg tables only.** Polaris's tables have no Delta log, so Delta Sharing clients can list a
  shared table but not query it. Polaris can register a Delta table as a generic table, but Polaris
  1.10 doesn't vend credentials for those.
- **No volumes**, which Polaris 1.10 has nothing to map to: its directories API is still in
  development.
- **Provider tokens Polaris issues only.** A realm that authenticates only through an external
  identity provider has no token endpoint for the server's token or the role check, and its tokens
  carry no `principalId`.
- **Read-only server role, by configuration.** The server can't see its role's grants, so nothing
  stops a role that can write; give it read grants only.
- **A renamed table** is a dropped one to its shares: they record its name.

## Troubleshooting

| What you see | What to check |
|---|---|
| The server doesn't start: `Polaris answered POST /api/catalog/v1/oauth/tokens with 401` | `catalog.polaris.client-id` and `client-secret` |
| The server doesn't start: `Polaris rejected the OpenSharing server's token` | That the server's principal holds the principal role `catalog.polaris.scope` names |
| The server doesn't start: `the principal role in catalog.polaris.scope can manage Polaris` | Give the server's principal a role that only reads the tables it shares, as in step 3, not `service_admin` |
| The server doesn't start: `Polaris accepted the OpenSharing server's token scoped to PRINCIPAL_ROLE:service_admin` | That the server's principal doesn't hold `service_admin`. If it doesn't, this Polaris accepts tokens of roles a principal doesn't hold, and the connector can't check providers' roles with it |
| The server doesn't start: `failed to call Polaris` | That `catalog.polaris.uri` is right and Polaris is reachable from the server |
| A provider request is 401 | The provider's token expired or isn't one Polaris issued, or its principal was deleted or its credentials rotated |
| Right after Polaris is upgraded from 1.9 to 1.10, a provider's requests that check a role, such as creating or listing shares, are 401 | Tokens Polaris 1.9 issued carry no realm, which Polaris 1.10 needs to exchange a token, though it still accepts them otherwise. The provider gets a new token |
| 403: `user '<name>' must use a token issued with scope PRINCIPAL_ROLE:ALL` | The provider's token was issued for other roles. Request it with `scope=PRINCIPAL_ROLE:ALL`, or with the role in `catalog.polaris.roles.provider`; see [Providers' tokens](#providers-tokens) |
| 403: `user '<name>' does not hold CREATE_SHARE` | That `catalog.polaris.roles.create-share` is set and the provider holds that role, admins too, and that their token was issued with `PRINCIPAL_ROLE:ALL` or that role |
| Adding a table is 403: `may not share TABLE` | The provider holds `TABLE_READ_DATA` on the table; if they do, the server's log says whether its own principal lacks it |
| Adding a table is 404 | The name is `catalog.namespace.table`, with the catalog's name first, and a part with a dot in it is quoted in backticks |
| Adding a table is 400: `keeps files outside its location` | The table's `write.data.path` and `write.metadata.path` |
| A recipient no longer sees a table | The server's log: a warning names a table its principal may no longer read |
| A recipient gets 502 `CATALOG_ERROR` | The server's log, which has Polaris's answer |
