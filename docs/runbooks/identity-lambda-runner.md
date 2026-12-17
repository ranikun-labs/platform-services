# Platform Core on AWS Lambda (Draft)

Status: Draft. This only builds the Lambda artifact and handler. Nothing is deployed or enabled here, and no
Terraform, Secret, or IAM resource is changed by this document.

## Target

Java 21, Spring Boot (lambda profile), SnapStart, 1024 MB, Non-VPC, API Gateway proxy events.

- Handler: `com.ranikunlabs.platform.core.lambda.StreamLambdaHandler::handleRequest`
- Artifact: `./gradlew -p platform-core :app:lambdaZip` creates
  `platform-core/app/build/distributions/platform-core-app-lambda-<version>.zip` (classes at the root, jars in `lib/`).
- `bootJar` and the container image are unchanged. The Lambda-only libraries live in a separate `lambda` source set.

## Compatibility evidence (Spring Boot 4.1.1)

| Item | Evidence |
|---|---|
| Container module | `com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.6` is the latest release on Maven Central (`maven-metadata.xml`, lastUpdated 2026-12-04). |
| Built against | Its POM pins Spring Boot 4.0.8, Spring Framework 7.0.9, and `spring-cloud-function-serverless-web` 5.0.4. |
| This repo | Spring Boot 4.1.1. No release built for 4.1 exists, so this is a minor-version gap. |
| Verification | The handler compiles on 4.1.1 and `StreamLambdaHandlerTest` boots the real context with the lambda profile and gets 200 for `/actuator/info` and 404 for an unknown path through an API Gateway proxy event. |
| Not verified | Behavior on a real Lambda runtime, SnapStart restore, and authenticated flows. Release notes could not be read (GitHub API was not reachable), so the evidence is the Maven Central POM and the passing test. |

Re-check this table on every Spring Boot minor upgrade.

## SnapStart cautions

- Do not keep secrets, `SecureRandom` or other seeds, nonces, or open connections created during init. Snapshot
  copies share them. Create them per request or after restore.
- The DynamoDB client is created lazily. Treat any SDK connection as stale after restore.
- Env values read during init are fixed in the snapshot. Changing them needs a new function version.
- No CRaC hook is registered. Add one only when a concrete init-phase secret, seed, or connection appears.
- The lambda profile sets `server.port: 0` and an empty `management.server.port`, so actuator shares the one servlet
  context (the management child context cannot start under the container).

## Environment variables (names only)

| Name | Required | Purpose |
|---|---|---|
| `PLATFORM_IDENTITY_ACCOUNT_STATUS_REGION` | yes | AWS region of the tables |
| `PLATFORM_IDENTITY_ACCOUNT_STATUS_TABLE` | yes | Account status table name |
| `PLATFORM_IDENTITY_HANDOFF_TABLE` | yes | Handoff table name |
| `PLATFORM_IDENTITY_ACCOUNT_STATUS_CLOCK_SKEW_SECONDS` | yes (no default, startup fails if unset) | Clock skew allowance |
| `PLATFORM_IDENTITY_ACCOUNT_STATUS_ENDPOINT_OVERRIDE` | no (leave unset in AWS) | Local or test DynamoDB endpoint |
| `PLATFORM_ENVIRONMENT` | no | Environment label |
| `PLATFORM_IDENTITY_JWT_SECRET_KEY` | only if auth is enabled | JWT signing key (inject from Secrets Manager) |
| `PLATFORM_IDENTITY_JWT_ACCESS_TOKEN_VALIDITY`, `PLATFORM_IDENTITY_JWT_REFRESH_TOKEN_VALIDITY` | only if auth is enabled | Token lifetimes |
| `PLATFORM_IDENTITY_AUTH_ENABLED` | no | Opt-in auth runtime (Slice 1 does not wire it for the DynamoDB store) |

The Slice 1 lambda profile needs only the first four. Redis, Postgres, Kakao, and product-claims variables belong
to the relational runtime and are not used by the lambda profile today.

## Minimum IAM (function execution role, requirements only)

| Permission | Resource | Why |
|---|---|---|
| `dynamodb:GetItem`, `PutItem`, `UpdateItem`, `Query` | the account status table and the handoff table (no index queries exist in the code today) | The two DynamoDB adapters call exactly these four operations |
| `logs:CreateLogGroup`, `CreateLogStream`, `PutLogEvents` | the function log group | Standard Lambda logging |
| `secretsmanager:GetSecretValue` | only the specific secret ARNs | Only when a secret is read at runtime. The current code reads secrets from env values |
| `ses:SendEmail` | none today | The identity module has no SES caller yet. Add only with the feature that needs it |

Do not grant `dynamodb:Scan` or wildcard resources. This document is a requirement list, not an applied policy.
