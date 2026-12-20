# Platform Core on AWS Lambda (Draft)

Status: Draft. This only builds the Lambda artifact and handler. Nothing is deployed or enabled here, and no
Terraform, Secret, or IAM resource is changed by this document.

## Target

Java 21, Spring Boot (lambda profile), SnapStart, 1024 MB, Non-VPC, API Gateway HTTP API payload 1.0 only (2.0/Function URL: remoteAddr=127.0.0.1, rejected). Invoke via a published alias (SnapStart).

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
| Verification | The handler compiles on 4.1.1 and `StreamLambdaHandlerTest` boots the real context with the lambda profile and gets a routed `/actuator/health` and 404 for `/actuator/prometheus`, `/actuator/info`, and unknown paths through an API Gateway proxy event. |
| Not verified | Behavior on a real Lambda runtime, SnapStart restore, and authenticated flows. Release notes could not be read (GitHub API was not reachable), so the evidence is the Maven Central POM and the passing test. |

Re-check this table on every Spring Boot minor upgrade.

## SnapStart cautions

Real risks are state created during init and then shared by every restored copy:
- Do not create seeds or random sources at init and reuse them, especially non-`SecureRandom` generators
  (`java.util.Random`, `ThreadLocalRandom` seeds, `new Random(seed)`).
- Do not cache a UUID, nonce, token, or request id at init. Generate them per request.
- Do not keep secrets or open network connections created during init. The DynamoDB client is created lazily, and any
  SDK connection must be treated as stale after restore.
- Environment values read during init are fixed in the snapshot. Changing them needs a new function version.
- Whether the managed Java runtime re-seeds `SecureRandom` after restore is UNKNOWN (not verified here). Do not rely
  on it. Keep randomness per request until it is confirmed.
- No CRaC hook is registered. Add one only when a concrete init-phase secret, seed, or connection appears.

## Endpoints and metrics

The lambda profile has no management port. It shares one servlet context reachable through API Gateway, so it exposes
only `health` (`show-details: never`). `/actuator/prometheus` and `/actuator/info` return 404 there, which keeps the rule
in `docs/observability/aws-v1-prometheus-scrape.md` (no metrics on the normal port). Lambda metrics must use a separate
path such as CloudWatch (Lambda built-in metrics or EMF). That path is not implemented here.

## Running the Lambda tests

`:app:lambdaTestTask` is wired to `check`, not to `test`, so container release workflows that run `test` are unaffected.
Run it directly with `./gradlew -p platform-core :app:lambdaTestTask`.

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
| `dynamodb:GetItem`, `PutItem`, `UpdateItem` | account status table | The account status adapter calls these |
| `dynamodb:PutItem` | handoff table | The handoff adapter only writes |
| `dynamodb:UpdateItem` | identity table (`<IDENTITY_TABLE_NAME>` placeholder) | Rate-limit counters (`RL#` items, one conditional `ADD`) and Dev AI auth items. Other operations the identity adapters use are not inventoried here (UNKNOWN) |
| `secretsmanager:GetSecretValue` | email key secret (`arn:aws:secretsmanager:<region>:<account-id>:secret:<email-key-secret-name>` placeholder) | Email-address keyed hashing (`platform.identity.dev-ai-auth.email-key-secret-id`) |
| `secretsmanager:GetSecretValue` | signing key secret (`arn:aws:secretsmanager:<region>:<account-id>:secret:<signing-key-secret-name>` placeholder) | Dev AI token signing (`platform.identity.dev-ai-auth.signing-secret-id`). Must be a different secret from the email key |
| `dynamodb:UpdateItem` | identity table (`<IDENTITY_TABLE_NAME>` placeholder) | Rate-limit counters (`RL#` items, one conditional `ADD`) and Dev AI auth items. Other operations the identity adapters use are not inventoried here (UNKNOWN) |
| `secretsmanager:GetSecretValue` | email key secret (`arn:aws:secretsmanager:<region>:<account-id>:secret:<email-key-secret-name>` placeholder) | Email-address keyed hashing (`platform.identity.dev-ai-auth.email-key-secret-id`) |
| `secretsmanager:GetSecretValue` | signing key secret (`arn:aws:secretsmanager:<region>:<account-id>:secret:<signing-key-secret-name>` placeholder) | Dev AI token signing (`platform.identity.dev-ai-auth.signing-secret-id`). Must be a different secret from the email key |
| `logs:CreateLogGroup`, `CreateLogStream`, `PutLogEvents` | the function log group | Standard Lambda logging |
| `secretsmanager:GetSecretValue` | only the specific secret ARNs | Only when a secret is read at runtime. The current code reads secrets from env values |
| `ses:SendEmail` | none today | The identity module has no SES caller yet. Add only with the feature that needs it |

Do not grant `dynamodb:Scan`, `dynamodb:Query`, or wildcard resources. This document is a requirement list, not an applied policy.
