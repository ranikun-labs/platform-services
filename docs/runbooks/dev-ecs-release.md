# Platform services DEV release

The **Platform services DEV release** workflow runs on every push to `dev`.
Each push tests and releases both Gateway and Core, so no change is skipped by
path detection. (The earlier path-based selection was removed: a skipped push
could leave a changed service undeployed when pushes followed each other.)

Manual runs (`workflow_dispatch`) must be started from `dev` and select Gateway
or Core. Their deploy option defaults to false, so the default action is
publish only. Each selected service runs its Gradle tests at the release SHA,
then calls the shared DEV release workflow with `deploy_ref: dev`, so a
superseded run skips its ECS write.

Pushes queue per service. While one release runs, a newer push waits; if another
push arrives while it waits, the waiting run is replaced by the latest push. This
is safe because every push releases both services from the newest commit.

Rollback: revert the bad commit through a PR into `dev` and let the push release
it. Do not roll back by hand-editing ECS as the normal path.

Skip rule (RPL-249): a push skips a service only when every file changed since
that service's last recorded deploy is unrelated to it. Each service has a
`Record ... DEV deploy` job that runs only after a real deploy (`deploy_mode`
live, dormant or woken); a skipped, blocked or superseded run is never a
baseline. Gateway skips for `platform-core/`, `docs/` and markdown. Core skips
for `docs/`, `gateway-app/` and markdown outside `platform-core/`. Shared build
files, `.github/`, `scripts/` and any unknown path always deploy both services. One exception, for Gateway only: the document-hub and dev_ai files and `dev-ecs-release-pr-ci.yml` listed in `GATEWAY_NOT_FORCED_*` in `scripts/dev_release_plan.py` (RPL-647). Core still deploys for them. A manual
rollback outside this workflow leaves no record, so the baseline can stop
matching the running revision; Gateway has the same limit.
The skip rule sees only this repository. After Terraform changes a service's baseline task definition (environment,
secret references, CPU, memory), run this workflow manually for that service with `deploy: true`; a docs-only push does
not roll it out.

Core carries a database migration gate (`migration_path_regex` covers
`platform-core/identity/src/main/resources/db/migration/`). It is fed by the
repository variable `DB_APPLIED_SHA_CORE`. While that variable is empty, a Core
deploy is skipped and publish still runs. An operator sets the variable only
after the migrations up to that SHA are applied. Gateway has no database and
passes no migration input.

The caller is pinned to `ee4c93c21a3df7d63517c1cb931fd3b917f106f0` in
`ranikun-labs/platform-infra`. Configure and verify the service-specific GitHub
environments, AWS OIDC trust, ECR repositories, and deploy roles described by
the shared workflow before relying on it. No production deployment is provided
here. A successful static check does not establish that GitHub, AWS, deployment,
or runtime smoke tests work.

## Redis TLS configuration

For a TLS-enabled managed Valkey endpoint, set
`PLATFORM_GATEWAY_REDIS_TLS_ENABLED=true` on Gateway and
`PLATFORM_IDENTITY_REDIS_TLS_ENABLED=true` on Core Identity, alongside their
existing host and port settings. Both switches default to `false` for existing
installations. TLS uses the clients' standard certificate and hostname
verification; the endpoint must present a certificate trusted by the JVM and
matching its configured host. Managed AWS Valkey connectivity, trust chain,
and application behavior remain to be validated in DEV.

## Redis Cluster configuration

For a Redis Cluster deployment, set `PLATFORM_GATEWAY_REDIS_CLUSTER_NODES` and
`PLATFORM_IDENTITY_REDIS_CLUSTER_NODES` to comma-separated bootstrap addresses,
for example `node-a:6379,node-b:6379`. Set both TLS switches above for an
encrypted cluster. The existing host and port settings remain required for
configuration compatibility. Without cluster nodes each service keeps its
standalone connection path. Every advertised cluster node must be reachable
from the service and present a JVM-trusted certificate matching its advertised
hostname. Test discovery, redirects, GETDEL, blacklist, and rate limiting
against the actual managed cluster before enabling this configuration.

Gateway and Identity must use the same logical cluster for the shared token
blacklist. For password or ACL authentication, inject the Identity secret as
`PLATFORM_IDENTITY_REDIS_PASSWORD` and optionally the ACL username as
`PLATFORM_IDENTITY_REDIS_USERNAME`. Inject the Gateway credentials as Spring
Boot's `SPRING_DATA_REDIS_PASSWORD` and optional `SPRING_DATA_REDIS_USERNAME`.
Use ECS secret references, never literal credentials in task definitions, logs,
or source control. A username requires a nonblank password; an explicitly
blank Identity credential fails startup. A password without a username uses the
default user. When both Identity values are absent, the existing unauthenticated
path is preserved. IAM authentication and automatic token rotation are not
supported by Identity. Credential changes require a controlled task restart.

The cache's eviction and failover behavior is a separate security requirement:
a missing blacklist key can allow an unexpired revoked token through Gateway.
Validate the approved durability and eviction policy for the workload.

The opt-in TLS cluster integration tests use `REDIS_CLUSTER_TLS_TEST_NODES`
and the JVM trust store. For an ACL-protected fixture, also set
`REDIS_CLUSTER_TLS_TEST_USERNAME` and `REDIS_CLUSTER_TLS_TEST_PASSWORD` for
Core, and `SPRING_DATA_REDIS_USERNAME` and `SPRING_DATA_REDIS_PASSWORD` for
Gateway. Use disposable test credentials only. Run `:platform-core:identity:test --tests
'*IdentityRedisConfigurationTest'` and `:gateway-app:test --tests
'*GatewayRedisClusterBootTest'` with a disposable, trusted cluster; without the
variable their network-dependent cases are skipped.
