# Shared AI synchronous OpenAI provider

Shared AI is a hosted Kotlin/JVM library. Slice A adds one synchronous OpenAI
adapter behind the existing neutral `ModelGateway`; Product and application
contracts remain provider-neutral.

The implementation follows the canonical Shared AI architecture at
[`2846082f94e3b4bc320b9ccc119433ae8cea632d`](https://github.com/ranikun-labs/shared-ai-architecture/tree/2846082f94e3b4bc320b9ccc119433ae8cea632d),
including ADR-0007's current OpenAI/GPT provider target and the bounded typed
workflow policy that treats LLM output as untrusted and keeps control in code.

## Runtime modes

The existing mode contract is preserved:

| Mode | Properties | Provider behavior |
| --- | --- | --- |
| Disabled | both `platform.shared-ai.foundation.enabled` and `platform.shared-ai.spring-ai.enabled` are false | no Shared AI runtime or provider bean |
| Foundation | `platform.shared-ai.foundation.enabled=true` | deterministic gateway; no OpenAI credentials required |
| Spring AI | `platform.shared-ai.spring-ai.enabled=true` | one manually composed OpenAI `ChatClient` and synchronous gateway |

Foundation and Spring AI modes are mutually exclusive. Spring AI mode requires
the following external configuration:

- `platform.shared-ai.openai.api-key` from `OPENAI_API_KEY`
- `platform.shared-ai.openai.model` from `SHARED_AI_OPENAI_MODEL`
- optional bounded `platform.shared-ai.openai.max-output-tokens` (default `128`)
- optional explicit `platform.shared-ai.openai.timeout` (default `18s`, a pre-measurement proposal)
- optional `platform.shared-ai.execution.total-timeout` from `SHARED_AI_EXECUTION_TOTAL_TIMEOUT` (default `21s`,
  a pre-measurement proposal). Spring AI mode fails startup unless the provider timeout is strictly shorter than
  this value; zero or negative values are rejected. The error names only the two keys and their values.

Timeout order is checked at startup only. `total-timeout` is **not enforced yet**: the runtime does not stop
an execution when it expires. Enforcement is follow-up work. The 18s and 21s values are not measured.

The exact GPT model is intentionally deferred and has no production default.
SDK retries are disabled for this first slice (`maxRetries(0)`), and the OkHttp transport is told that the request
body is one-shot so it does not resend after a failed reused connection. The contract test
`OpenAiSingleAttemptContractTest` points the real provider configuration at a local HTTP server. Within one process,
one Shared AI call sends at most one model request at the SDK and HTTP layers. It covers 200, 401, 429, 500, a
response slower than the timeout, a dropped connection, and a reused connection that drops after the full request
(sync and streaming). It makes no external call. Retransmission by network intermediaries or by the provider is out
of this scope and is not guaranteed. The library uses
the Spring AI `spring-ai-openai` model artifact, not the OpenAI starter; there
is no global `spring.ai.model.*` suppression in the host configuration.

Provider failures are classified only inside the adapter. The application sees
the existing coarse `MODEL_FAILURE` category, while model results retain only
neutral execution/scope/source/producer references and optional token usage.
Input sent to the model remains fenced as untrusted data with
`BEGIN_UNTRUSTED_INPUT` and `END_UNTRUSTED_INPUT` markers; occurrences of those
markers inside untrusted content are deterministically backslash-escaped.
Adapter-local failure reasons are observable through the existing Micrometer
telemetry seam only, and never become application or Product result fields.

Every execution result, including a failed one, also carries `modelCalls`: one `NormalizedUsage` per model call, or an
empty list when no model was called. It records whether the request was sent and answered (`NOT_SENT`, `RESPONDED`,
`UNKNOWN`) and four non-overlapping token buckets. A count that is not known is `null` with an `UNCONFIRMED`
measurement, never zero; buckets the provider did report are kept. The adapter takes this evidence at the HTTP
interceptor because SDK exceptions alone do not tell whether a request left the process. There is no price field,
`billingScopeRef` has no source yet, and the HTTP v1 response does not expose any of this.

The OpenAI SDK diagnostic log is pinned off: Spring AI mode fails startup when `OPENAI_LOG` is set to a
non-empty value other than `off`, because the SDK would otherwise write request and response bodies to stderr.

API keys are never logged or included in provider properties' diagnostic
representation. The host exposes only health/info Actuator endpoints by
default; if environment/configuration diagnostics are deliberately enabled,
their normal value-showing policy must remain non-exposing.

## Opt-in live smoke

Normal tests make no paid provider call. To run the single synchronous smoke
explicitly:

```powershell
$env:SHARED_AI_LIVE_OPENAI = 'true'
$env:OPENAI_API_KEY = 'your-api-key'
$env:SHARED_AI_OPENAI_MODEL = 'your-enabled-model'
.\gradlew.bat -p platform-core :app:test --tests '*LiveOpenAiSmokeTest'
```

The smoke uses one bounded request, 32 output tokens, an 18-second timeout, and
does not log the prompt, response, model output, or credential.

`SYNC_CANCELLATION_SEAM_DEFERRED_TO_EXISTING_CONTRACT_EVOLUTION`: the current
synchronous neutral `ModelGateway` has no cancellation operation, so Slice A
does not invent one. Streaming, cancellation terminal semantics, resource
limits, and usage aggregation across calls remain Slice B work.
