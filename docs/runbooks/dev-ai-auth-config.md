# Dev AI authentication API: settings, IAM, and CORS (Draft, RPL-446)

Status: Draft. The contract this depends on (appendix J of `platform-v2-auth-contract.md`, DEC-158 to DEC-167) is not in
force, so the feature stays off and must not be activated or deployed before it is. This page lists what an operator must
set. It is meant to be merged into `identity-lambda-runner.md` once that runbook (PR #107) is on the base branch; it was
not edited there because that file is not on this branch.

## Environment variables

Spring relaxed binding turns `platform.identity.dev-ai-auth.<name>` into `PLATFORM_IDENTITY_DEVAIAUTH_<NAME>` (dashes
removed, upper case). Secret values are never environment variables: the two secret settings below hold only a Secret ID
or ARN, and the value is fetched on first use (SnapStart must not freeze it).

| Name | Required | Purpose |
|---|---|---|
| `PLATFORM_IDENTITY_STORE` | yes (`dynamodb`) | Store selection. The feature works only with `dynamodb` |
| `PLATFORM_IDENTITY_DEVAIAUTH_ENABLED` | no (default off) | Turns the whole feature on. When off, no beans and no endpoints exist |
| `PLATFORM_IDENTITY_DEVAIAUTH_SIGNUPENABLED` | no (default `true`, the current behavior) | Dev AI signup-only switch (RPL-450). Set `false` to close new account creation for Dev AI. Closed paths: (a) `POST .../signup`; (b) `.../email-verification/request` (signup code send); (c) Google sign-in when it would create a new account, including taking over an unverified email lock. (a) and (b) return 503 `temporarily_unavailable` with no account-existence hint. (c) is a redirect, so it returns the general failure `general_error` (a redirect cannot carry 503). Google accounts already linked to a user still log in. Not affected by this switch: Finance, Carelog, the shared signup, and Kakao. Accounts created before the switch was turned off can still finish verification with a code that was already sent, within the code lifetime (`CODETTLSECONDS`). Since the Open Beta change (RPL-446) that verification also grants Dev AI access, so those accounts can log in. New access stops completely only after the code lifetime has passed since the switch took effect. Before general availability: set `false` explicitly (an unset value means `true`, open), turn it on only for the DEV test window, and turn it off right after the test. Then, after the code lifetime has passed, compare the list of `GRANTED` accounts with the approved test accounts and revoke any unknown account (`dev-ai-access-operator.md` §3-1). Resending the code is also closed while the switch is off (intended: resends would keep mail flowing while closed). Check after changing the value: a signup request must return 503 `temporarily_unavailable`, and the startup log line `dev-ai signup switch applied: signupEnabled=...` must show the expected value. A blank value or a misspelled name keeps the default `true`, so the check is required. Changing this value is an operations setting change (Owner confirmation). |
| `PLATFORM_IDENTITY_DEVAIAUTH_TERMS` | yes, to accept signups | Terms versions in order, `version\|yyyy-MM-dd\|reagree` or `notice`, joined with `;` (contract appendix O.5). The date is the effective date at 00:00 Korea time. `reagree` marks a change that existing users must accept again. Never remove a past version. Empty, or no version in effect yet: signup answers 503 and login is unaffected. A malformed value refuses startup. The value `catalog` switches to the legal policy file (RPL-393, see "Legal policy catalog" below); it must be set together with `PRIVACYNOTICEVERSION=catalog` |
| `PLATFORM_IDENTITY_DEVAIAUTH_PRIVACYNOTICEVERSION` | with `TERMS` | Version of the privacy notice the signup screen shows. Recorded with each consent. Set both or neither. A signup whose `privacyNoticeVersion` differs from this value gets 409 `TERMS_CHANGED` and creates nothing (RPL-673). See "Changing the notice version" below. The value `catalog` is the file form, set together with `TERMS=catalog` |
| `PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE` | when Google login is on | JWT `aud` of the disconnect-only Access. Must be exactly `devai-identity-disconnect` (contract appendix O.5 and J.8). While Google login or the disconnect route is on, any other value, or the same value as `AUDIENCE`, refuses startup. Empty is allowed while Google login is off. With both off the value is not checked |
| `PLATFORM_IDENTITY_DEVAIAUTH_ENVIRONMENT` | yes | `dev`, `local`, or `test` is the only value the DEV mailbox accepts |
| `PLATFORM_ENVIRONMENT` | yes on a DEV Lambda with `sender=dev` | Must be exactly `dev` (trim, case-insensitive) when the only profile is `lambda`. Missing or any other value refuses startup. If `PLATFORM_ENVIRONMENT`, `platform.environment`, or `platform.metrics.environment` names prod, prd, production, or live, startup is refused whatever the other values say. Pinning this value in the PROD Terraform is an item for the operations session to confirm (UNKNOWN) |
| `PLATFORM_IDENTITY_DEVAIAUTH_IDENTITYTABLE` | yes | Identity table name |
| `PLATFORM_IDENTITY_DEVAIAUTH_ISSUER` | yes | JWT `iss` (owner string confirmation before activation) |
| `PLATFORM_IDENTITY_DEVAIAUTH_AUDIENCE` | yes | JWT `aud` (owner string confirmation before activation) |
| `PLATFORM_IDENTITY_DEVAIAUTH_SIGNINGSECRETID` | yes | Secret ID or ARN of the Access signing key. ID only, never the value |
| `PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYSECRETID` | yes | Secret ID or ARN of the email index HMAC key. Must differ from the signing secret, and the values must differ too (checked on first load) |
| `PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYID` | yes | Key id used in the `EMAIL#` partition key (`[A-Za-z0-9_-]{1,32}`). Format and rotation are UNKNOWN |
| `PLATFORM_IDENTITY_DEVAIAUTH_ALLOWEDORIGINS_0` (and `_1`, ...) | yes | Exact FE origins. Used for both the Origin check and CORS. No wildcard |
| `PLATFORM_IDENTITY_DEVAIAUTH_SAMESITE` | no (default `Lax`) | Refresh cookie SameSite. `None` only when set explicitly |
| `PLATFORM_IDENTITY_DEVAIAUTH_SENDER` | yes | `dev` (in-memory mailbox, DEV only) or `ses` |
| `PLATFORM_IDENTITY_DEVAIAUTH_SESFROMADDRESS` | when sender is `ses` | Sender address (a verified SES identity) |
| `PLATFORM_IDENTITY_DEVAIAUTH_VERIFICATIONMAIL` | no (default `text`) | Format of every Dev AI mail (signup verification, password reset code, password changed, Google notice, connect code) when sender is `ses`: `text`, `html` (Korean HTML plus the same text), or `html-image` (the same; only the signup mail has the inline image). Any other value means `text`; the applied format is logged once at startup. Turning on an HTML format needs its own approval after a DEV measurement |
| `PLATFORM_IDENTITY_DEVAIAUTH_PENDINGWINDOWSECONDS` | yes | How long an unverified signup holds its email and login ID |
| `PLATFORM_IDENTITY_DEVAIAUTH_CODETTLSECONDS` | yes | Verification code lifetime |
| `PLATFORM_IDENTITY_DEVAIAUTH_MAXATTEMPTS` | yes | Cumulative attempt cap per account (reserved atomically, not reset by reissue) |
| `PLATFORM_IDENTITY_DEVAIAUTH_RESENDCOOLDOWNSECONDS` | yes (1 or more) | Minimum seconds between code reissues. 0 is refused at startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_ATTEMPTLOCKOUTSECONDS` | no (default 900) | After the attempt cap is reached no new code is sent (and no attempt count is reset) until this many seconds after the last attempt. Then a new code starts a fresh count. There is no permanent lock. Reissue cannot lift the lock |
| `PLATFORM_IDENTITY_DEVAIAUTH_TOKENCLOCKSKEWSECONDS` | no (default 10 per contract O-2, max 30) | Clock skew allowed when verifying the Access JWT on the consent and disconnect routes. Above 30 or negative refuses startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_EMAILSENDDAILYLIMIT` | no (default 10) | Mails sent to one email address per 24 hours (RPL-450): verification codes and signup notices (RPL-621) share this one count. Notices also have a smaller limit fixed in code (row `NOTICESENDS`). It is counted across accounts and source IPs. The window starts at the first send and is fixed. The slot is reserved with a conditional write before the new code is stored, so a failed send also counts. At the limit no mail is sent, a code that is still valid keeps working, and the response is the same. The row is `EMAIL#<HMAC index>` / `CODESENDS` in the identity table (no plain email). 0 or less refuses startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_SIGNUP_LIMIT`, `PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_SIGNUP_WINDOWSECONDS` | no (default 30 per 600 s) | Signups from one client address per window. 1 to 100000 requests, 1 to 86400 seconds; other values refuse startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_VERIFYREQUEST_LIMIT`, `PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_VERIFYREQUEST_WINDOWSECONDS` | no (default 30 per 600 s) | Verification mail requests from one client address per window. Same ranges. The per-email daily limit above applies as well |
| `PLATFORM_IDENTITY_DEVAIAUTH_LOGINFAILURELIMIT` | no (default 10) | Consecutive wrong passwords per account before login is locked. Each login attempt is reserved with a conditional write before bcrypt, so parallel requests cannot pass the limit. Only a login that issues a session resets the count; every other attempt counts the same way. 0 is refused at startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_LOGINLOCKOUTSECONDS` | no (default 900, max 86400) | Login lock time after the limit is reached. While locked, even the right password gets the same 401 as a wrong one (one bcrypt is still run). Time is the automatic unlock. A manual operator unlock is also available without a code change; see "Operator unlock" below. Above 86400 or 0 refuses startup |
| `PLATFORM_IDENTITY_DEVAIAUTH_VERIFICATIONMINRESPONSEMILLIS` | no (default 1500, 1 to 10000) | Minimum response time, in milliseconds, for signup, for the email verification request and confirm endpoints, and for a failed password login (401). Every signup response keeps this minimum time. For verification, every branch (unknown ID, active, pending, cooldown, send, wrong code) returns only after this floor, so processing time does not reveal whether an account exists. Above 10000 or below 1 refuses startup |

Address limits (RPL-450, RPL-557). Over the limit the answer is `429 {"error":"RATE_LIMITED"}` with `Retry-After` in seconds, and `Access-Control-Expose-Headers: Retry-After` lets an allowed origin read it. On Lambda the client address is the API Gateway `sourceIp`; forwarding headers are ignored. A missing, loopback, private, link-local, CGNAT (`100.64.0.0/10`) or ULA (`fc00::/7`) address gets `503` and is not counted. Before a proxy is placed in front of the API, review the trust boundary and how the client address is found. Password reset limits are fixed by the contract (appendix P.4).

Password login failure (RPL-627). `session/login` answers every login that cannot open a session with the same `401 {"error":"UNAUTHENTICATED"}` and the same headers, after the same minimum response time. It does not say why, and it never returns `DEV_AI_NOT_GRANTED`; refresh and consent keep that code. The log has one fixed line (`Identity login failed`) with no reason or identifier. A successful login is not delayed. 400, 403 `CSRF_INVALID`, 429 and 503 are unchanged.
- Cost: a failed login holds one Lambda execution for at least the floor (default 1.5 s). Ten failed logins per second use about 15 concurrent executions. The per-IP limit runs first. Check the account and reserved concurrency before opening signup.
- An account that used up the attempts before finishing email verification can log in only after the lock time ends.
- Attempts made during a storage outage (503) can also stay in the count, so a user may have to wait up to 15 minutes (the default lock time) after recovery.
- Release check (NOT_RUN): measure the failed-login groups in DEV with the procedure below, using designated test accounts and with public signup off.

Email verification request and confirm during a failure (RPL-627). Each well-formed request first checks the status table read, the identity table read and write, and the key, with a random ID (the write check is a conditional update of a missing row and stores nothing). If one is unavailable, every request gets the same 503 `temporarily_unavailable`, no attempt or send slot is used, and the same code works later. A failure limited to a later step gets the normal response (202, or 400 for confirm) and is only visible in the log; a code that could not be checked is never accepted. If the final write after a correct code fails, the answer is 503. The log line is `verification failure code=<CODE> error=<type> cause=<type>`, without identifiers.
- `VERIFICATION_STATUS_STORE_UNAVAILABLE`, `VERIFICATION_STORE_READ_UNAVAILABLE`, `VERIFICATION_STORE_WRITE_UNAVAILABLE`, `VERIFICATION_KEY_UNAVAILABLE`, `VERIFICATION_LOOKUP_UNAVAILABLE`, `VERIFICATION_CONFIRM_WRITE_UNAVAILABLE`: the request ended with 503.
- `VERIFICATION_REQUEST_STEP_FAILED`, `VERIFICATION_CONFIRM_STEP_FAILED`: the caller saw the normal response. Users may report a missing mail or a refused code, so watch these two. Alarm setup is not part of this change.

Login failure counter keys (RPL-446). An existing account uses the row `ACCT#<accountId>` with sort key `LOGINFAIL`. A login ID that does not exist uses the row `LOGINFAIL-ANON#<hex>`. The hex is HMAC-SHA256 of `devai-loginfail-anon` + NUL + the normalized login ID, keyed with the same email index HMAC key as `PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYSECRETID`. The prefix separates this from the email index and code hash inputs, which use `email-index` and `email-code`. No new secret is needed. All instances read the same key, so an unknown ID and an existing account race and lock the same way. The key is required at startup (email key secret must be set); a random per-process key is not used. The plaintext login ID never appears in a key or a log.
The key is read once per login attempt for every login ID, existing or not, before the password check. If the key cannot be loaded, every login returns the same storage-failure response (HTTP 503, `temporarily_unavailable`), so the key failure does not reveal whether an account exists.
Known limit (MINOR-5): during an email-key rotation, the unknown-ID counter rows change key, so counts for unknown IDs restart. Existing accounts are unaffected because they use `ACCT#<accountId>`.

Response-time floor and its limits (RPL-446, 2026-12-18 Owner instruction). The synchronous SES send in the request branch is slower than the other branches. The floor covers that gap only if the SES send finishes inside the floor. Limits:
- A send that takes longer than the floor still shows up as a time difference. The floor does not stop it, it only hides the typical case. The overrun is logged as elapsed milliseconds, with no login ID or email.
- The SES client is created on the first send (lazy), not at initialization. The first send after a cold start may be slower than the floor. The floor is not raised for it; the choice is to keep lazy creation and measure it in DEV.
- Every signup response keeps the minimum time (RPL-621).
- SES calls have a total time limit and at most one retry. A timeout is handled like any other failed send: same response, only the error type is logged.
- Signup notice limit (RPL-621): the notice slot (`NOTICESENDS`, one per address per 24 hours) is reserved before the send. A failed or timed-out send still uses it, so the address gets no second notice until the window ends.
- Signup notice time limit: 900 ms (`NOTICE_SEND_TIMEOUT_MILLIS`). While signup is enabled, startup is refused unless the minimum response time is above 1400 ms (same rule as password reset: limit below minimum minus 500 ms).
- The notice client is prepared (created) before the signup result is decided. A failure there is logged by type only and does not change the response. It is created on a request, never at init, so SnapStart does not freeze it.
- An interrupted wait returns early. This is rare and is not fixed.

DEV measurement procedure (to confirm the floor is enough; NOT_RUN until done in DEV): for each branch (unknown ID, pending account with send, cooldown, active, wrong code, and signup with a new account and with a duplicate email or login ID that sends a notice), take at least 30 requests each, record the response time, compare the medians and p95, and run a Mann-Whitney U test between the branches. If any pair differs significantly, raise the floor (within 10000 ms) or move the send out of the request path.

Operator unlock (manual, no code change). Use only for an existing account, and only after the attacking source is blocked. Record only the accountId in the ticket; never the login ID, email, or password. Steps, run by a separate operator role with only GetItem and UpdateItem on the identity table:
1. Read `LOGIN#<normalized loginId>` / `OWNER` with ConsistentRead and take the accountId.
2. Read `ACCT#<accountId>` / `LOGINFAIL` and record `failCount` and `lockedUntil` (the values seen).
3. UpdateItem `SET failCount = :zero, lockedUntil = :zero` with the condition `attribute_exists(failCount) AND failCount = :seen AND lockedUntil = :seenUntil`. Do not change `ttl`.
4. If the condition fails, re-read once and retry once. Stop after that.
Forbidden: DeleteItem, PutItem, the `LOGINFAIL-ANON#` rows, and any other sort key. CloudTrail data-event logging for this action: UNKNOWN (to be confirmed by the operations session).

Known limit (recorded, not fixed): a locked attempt does not write the counter, while an allowed attempt does. The response is the same 401 and the minimum response time (RPL-627) covers the difference, unless processing itself takes longer than the floor. Only the lock state leaks in this way, not account existence, because unknown IDs follow the same rule through their shared row.

Signup consent (RPL-557, contract appendix O.8). `POST .../signup` requires `ageConfirmed` and `termsAgreed` (boolean `true` only) and `termsVersion` (the current version). A missing confirmation is `400 SIGNUP_CONSENT_REQUIRED`, another version is `409 TERMS_CHANGED`. Both are decided before any account lookup. The consent row (`ACCT#<accountId>` / `CONSENT_TERMS#<version>`) is written in the signup transaction and has no `ttl`. Before deploying this, the account erasure tool must recognize that prefix.

Google signup confirmation (RPL-557, contract appendix O.2 to O.5). The Google callback never creates an account. A new user, or an existing user who must accept the terms again, gets a 10-minute pending row (`GSIGNUP#<sha256>` / `PENDING`, with `ttl`) and the `__Secure-devai_google_signup` cookie, and is sent to `<fe-origin>/login/google/confirm?result=signup_confirm` or `terms_confirm`. The account and the consent row are written together by `POST .../google/signup/confirm`. `GET .../google/signup` shows the screen values. `POST .../google/signup/disconnect-access` lets a user who declines new terms disconnect an AI connection; that Access works on the disconnect handoff route only. All three routes exist only while Google login is on, require `platform.identity.dev-ai.fe-origin` as the exact Origin, and use the `google-start` rate limit values in separate buckets. Startup is refused when Google login is on and `TERMS` is missing.

Before turning on Google login (each AWS change and the activation need their own approval):

- API Gateway: the DEV Dev AI API lists its routes one by one (platform-infra `environments/dev/identity-lambda/variables.tf`). A route missing there never reaches this server. Add, each with its `OPTIONS` route: `GET /api/v1/auth/dev-ai/google/signup`, `POST .../google/signup/confirm`, `POST .../google/signup/disconnect-access`, `POST .../consent/email-code/request`, `POST .../consent/email-code/confirm`. Do not add `disconnect/handoff` to that list by hand: the infra setting `disconnect_enabled` adds its `POST` and `OPTIONS` routes and turns on the server switch together. `GET .../google/start` and `GET .../google/callback` need no `OPTIONS`.
- Settings: `PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED`, `_GOOGLE_CLIENTID`, `_GOOGLE_CLIENTSECRETID` (the secret ID, not the value), `_GOOGLE_REDIRECTURI`, `_DISCONNECTAUDIENCE`, `_TERMS`, `_PRIVACYNOTICEVERSION`, `PLATFORM_IDENTITY_DEVAI_FEORIGIN`, and `PLATFORM_IDENTITY_DISCONNECT_ENABLED` (its own approval).

Signup responses do not reveal whether an account exists. Accepted input returns `201 {"status":"verification_required"}`, and any guidance the person needs is sent by mail (best effort; the DEV mailbox only records it).

Disconnect handoff (`POST /api/v1/auth/dev-ai/disconnect/handoff`, contract 10.2.b steps 2 and 3): off by default. On a Dev AI only deployment (store=dynamodb, dev-ai-auth on) set `PLATFORM_IDENTITY_DISCONNECT_ENABLED=true` and the route is mounted with the same Dev AI JWT checks as the consent routes, except the account only has to be ACTIVE: a REVOKED account or one with an open revoke marker can still disconnect (503 when the store is down). Login, refresh, and the consent routes stay closed to such accounts. CORS allows the exact `allowed-origins` match with no credentials. When `PLATFORM_IDENTITY_AUTH_ENABLED=true` the product stack serves the route and this mount stays off. The consume side is the OAuth Lambda.

Consent confirmation (G4 issue and G2 confirm) on store=dynamodb, off by default. Both switches must be on:

| Name | Required | Purpose |
|---|---|---|
| `PLATFORM_IDENTITY_DEVAI_CONSENTCONFIRM_ENABLED` | no (default off) | Registers the two consent routes, the Dev AI JWT verification chain, and CORS for them |
| `PLATFORM_IDENTITY_DEVAI_FEORIGIN` | yes when on | The one FE origin the consent routes accept (exact match, no wildcard) |
| `PLATFORM_IDENTITY_DEVAI_CONSENTCLIENTS_0_CLIENTID`, `_NAME`, `_SCOPESCAP` (and `_1_...`) | **required** when on (empty means every request gets 400) | G5 client table. Empty by default, so every request gets 400. `SCOPESCAP` must be a canonical scope string. Values are Owner-decided (UNKNOWN); none are in code. For the official directory apps see below |

Official directory apps (RPL-605, contract §4.6, proposal, not in force). The Claude and ChatGPT directory apps send their own document address as `clientId`. The code accepts exactly two addresses besides the usual format, and only when the table has a row for them. Add these rows after the existing ones (do not change the existing index numbers):

| `CLIENTID` | `NAME` | `SCOPESCAP`, document scopes off | `SCOPESCAP`, document scopes on |
|---|---|---|---|
| `https://claude.ai/oauth/mcp-oauth-client-metadata` | `Claude (claude.ai)` | `mcp:read` | `documents:create documents:read mcp:read` |
| `https://chatgpt.com/oauth/client.json` | `ChatGPT` | `mcp:read` | `documents:create documents:read mcp:read` |

- The existing `devai-chatgpt` row gets the same cap as `devai-claude` when document scopes are on (Owner decision 2026-12-29).
- Order: this server's code, then the rows, then the FE that accepts the two addresses, then `OAUTH_OFFICIAL_CLIENT_IDS=on` on the OAuth server. Until that last step the OAuth server refuses both addresses, so the rows start nothing by themselves. An older version of this server answers 400 to both addresses.
- Roll back in the reverse order: the OAuth switch first, then the FE, then this server. Existing `devai-claude` and `devai-chatgpt` connections are not affected.

Clock check on consent confirm (RPL-557, contract G2 steps 2-a and 3-a, DEC-150). The confirm route checks the server clock before and after the consent token is consumed. It refuses with `500 GENERAL_FAILURE` and writes no handoff when the wall clock goes behind the latest value this instance has seen, when wall and monotonic time differ by more than 10 seconds (O-2) within one request, when a clock cannot be read, or when more than 5 seconds have passed since the request started reading the account status (contract §5.5). After a refusal in the second check the user needs a new consent token. The baseline is taken in each request, so idle time and a SnapStart restore are not compared. The check does not prove clock synchronization. The log has one fixed event, `dev ai request refused: reason=clock_regressed`, `clock_discontinuous`, `clock_unreadable` or `status_read_too_old`, with no account, request or time value.

Login required for consent (RPL-557, contract appendix M). The server records how and when each login happened and puts it in the Access JWT (`login_method`, `login_at`, `login_interaction`, `login_ref`, `login_completed_at`). A refresh keeps the values. Consent is accepted only for the connection request the login was started for:

- Password login: within 600 seconds of the password check, and one login serves one connection request. The FE must send `interactionUid` in `session/login`.
- Google login: after the connect confirmation below, within 600 seconds of it.
- Otherwise `403 RECENT_LOGIN_REQUIRED`. When only the connect confirmation is missing the body also has `"reason":"connect_confirmation_required"`. An Access issued before this version has no login record and must log in again.

Connect confirmation (appendix M.7). `POST .../consent/email-code/request` and `.../consent/email-code/confirm` exist only when the consent routes and `PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED` are both on. They need no setting of their own: the sender, the from address, the email key, and the `CONSENT` rate limit (own buckets) are reused. The code is valid for 300 seconds. Limits: 5 attempts and 3 mails per connection request with 60 seconds between mails, 20 attempts and 10 mails per email per 24 hours. They are fixed by the contract. Rows: `ACCT#<accountId>` / `CONNECTCHECK#<sha256>`, `EMAIL#<index>` / `CONNECTSENDS` and `CONNECTATTEMPTS`, `ACCT#<accountId>` / `LOGINUSE#<time>`. All have a `ttl`.

A Google login may start a disconnect only within 600 seconds of finishing the login (`403 RECENT_LOGIN_REQUIRED`). Other logins are not affected.

Deploy order: this server before the FE that sends `interactionUid` (an older server answers 400 to it). Between the two deployments nobody can consent to a new connection; login, refresh, and existing connections keep working. Roll back the FE first.

The consent token is bound to the access token `jti` (DEC-155). The consent routes need the account-status settings below.

The consent routes cannot start together with `platform.identity.auth.enabled=true` (the product Bearer composition): startup fails with a clear message. Whether the two may ever run together is an Owner decision (UNKNOWN).

Secret values are fetched from AWS Secrets Manager on first use. Nothing is read at startup or snapshot time. Recommended format (Owner to confirm): `SecretBinary` holding 32 or more random bytes. A `SecretString` must be Base64 of 32 or more bytes. A value that is not valid Base64 or is too short fails closed. Create one without printing it:

```
openssl rand 48 > key.bin
aws secretsmanager create-secret --name <secret-id> --secret-binary fileb://key.bin
shred -u key.bin
```

The signing key and the email key must be two different values.

The account status settings from `identity-lambda-runner.md` (`PLATFORM_IDENTITY_ACCOUNT_STATUS_*`) are also required.

## Features that need no switch (RPL-673)

Email login, email signup and password reset are always provided while `PLATFORM_IDENTITY_DEVAIAUTH_ENABLED=true`. The server does not read `PLATFORM_IDENTITY_DEVAIAUTH_EMAILLOGIN_ENABLED`, `..._EMAILSIGNUP_ENABLED` or `..._PASSWORDRESET_ENABLED` any more. A leftover `true`, `false` or blank value changes nothing and does not stop startup. The old startup lines `dev-ai email login applied` and `dev-ai email signup applied` are gone, so do not check for them.

- Email login: an input with `@` in the login field is an email address, normalized with the same function as signup and password reset. A malformed address returns `400` and does not reveal whether an account exists. Only a verified owner address with a password is checked; every other case returns the same `401` as a wrong password. Failures share the account's login-failure counter with the login-ID path. Google-only accounts are never linked by an email match. Login with a login ID is unchanged.
- Email signup (contract §3.10.b): a signup without `loginId` creates the login ID on the server and returns a one-time `signupMarker`; the verification request and confirm take `email` and `signupMarker`. A signup that sends `loginId` still works. The signup notice mail points to the signup screen. Deploy the account erasure tool of the same or a later version first: an older tool stops at the new row.
- Password reset: it also needs a usable daily mail limit. See `dev-ai-password-reset.md`.

What still turns things off: `PLATFORM_IDENTITY_DEVAIAUTH_ENABLED` (everything), `PLATFORM_IDENTITY_DEVAIAUTH_SIGNUPENABLED=false` (new accounts only; login, refresh and reset go on), `PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED` (Google), and `PLATFORM_IDENTITY_DISCONNECT_ENABLED` (disconnect).

Google off: `GET .../google/start` answers `302` to `<fe-origin>/login/google/complete?error=general_error`, the value the callback already uses for a temporary failure. The address comes only from `PLATFORM_IDENTITY_DEVAI_FEORIGIN`; no request value is used and no cookie or row is created for the login. The address rate limit still applies. If the origin is blank or has a wildcard, the answer is `404`. The callback and the three confirmation routes stay `404`. No Google client setting is needed while Google is off.

### Deploy order

1. Check the privacy notice version in effect in the target environment (`PLATFORM_IDENTITY_DEVAIAUTH_PRIVACYNOTICEVERSION`). Do not deploy this server first to an environment where notice 1.1 is not in effect yet. This server always accepts an email-only signup, and there is no switch to hold it back.
2. If the version in effect is still `1.0`, a server condition that refuses email-only signup must be deployed before this change or in the same deployment. That condition is separate work and is not part of this change.
3. Check that `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_DAILYMAILLIMIT` is set, and that the API Gateway routes and the account erasure tool are ready. Password reset opens with this deployment.
4. Deploy the server. Leave the three old variables as they are.
5. Check login with a login ID, login with an email, refresh, password reset, and the Google start address if Google is off. The log must not have `PASSWORD_RESET_CLOSED`.

### Rollback

The previous server version reads the three old variables again. Do not delete or change them with this deployment: if they are missing, a rollback closes email login, email signup and password reset, and users who signed up without a login ID cannot log in. A blank value stops the previous version from starting. Before deploying, check that their values are the ones the previous version should use. Delete them only after the new version is stable and rolling back to the previous version is no longer needed.

If password reset was closed by blanking `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_DAILYMAILLIMIT`, then before rolling back either restore a valid limit or set `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_ENABLED=false`. Otherwise the previous version does not start while that switch is `true`, and login stops too.

These variable checks apply when the previous code is published again with the current settings. A Lambda version that is already published keeps the environment variables it was published with, so moving the alias back to it is not affected by later changes to the settings. Before moving the alias to a published version, check the settings of that version. If a feature that is closed now (new signup, password reset) was open in that version, do not move the alias. Publish again with the settings that close it.

To stop new accounts without a rollback, set `PLATFORM_IDENTITY_DEVAIAUTH_SIGNUPENABLED=false`. Existing users keep logging in.

## Changing the notice version (RPL-673)

Order, in this sequence only:

1. Deploy this server code with the setting still `1.0`.
2. Deploy the screens that send `privacyNoticeVersion`, and publish the 1.1 notice as an advance notice. The setting stays `1.0`. A screen sends the version that was in effect when the screen was opened, not the next one announced in advance.
3. On the effective date, change the setting to `1.1`.
4. Only after 1.1 is in effect, deploy the server version that has no email signup switch. See "Deploy order" above.

Effects to expect:

- While the setting is `1.0`, screens that send `1.0` (or send nothing) pass, and screens that send `1.1` get 409 `TERMS_CHANGED`. Screens that send `1.0` keep passing until the setting changes, so change the setting at the effective time rather than earlier.
- After the setting is `1.1`, a signup request without the field (an old screen) gets 409 `TERMS_CHANGED`, and so does a request that sends `1.0`.
- Nothing is created on these refusals: no account, pending signup, mail, or consent record.
- Rollback: a server build without this code rejects the unknown field `privacyNoticeVersion` with 400. After the new screens are published, roll back the screens first, or roll back only to a server build that includes this code. Login is not affected by either step.

## Legal policy catalog (RPL-393)

Use this only when `PLATFORM_IDENTITY_DEVAIAUTH_TERMS` and `PLATFORM_IDENTITY_DEVAIAUTH_PRIVACYNOTICEVERSION` are both exactly `catalog`. Any other value keeps the settings above. Only one of the two set to `catalog` refuses startup, and so does a catalog that has no terms or no privacy document at all.

- The file is `dev-ai-auth/legal-policy.json` in the identity module. It has one list, `documents`, in effective-time order. Each item has exactly `type` (`terms` or `privacy`), `version`, `effectiveAt` (ISO date-time with an offset, for example `2026-12-30T18:00:00+09:00`), `reagree` (`privacy` must be `false`), and `sha256` (64 lowercase hex characters, the hash of the published web document). Unknown fields, duplicate versions, and an effective time that is not later than the previous one of the same type refuse startup. Never remove a past item.
- The server decides the current version at each request from its own clock. A new version takes effect at its `effectiveAt` without a restart, for signup, Google re-agreement, and the consent record. A signup that shows an older notice gets 409 `TERMS_CHANGED` at the same instant.
- Consent rows written in this mode also carry `termsSha256` and `privacyNoticeSha256` from the file. Older rows have no hash and stay valid.
- `GET /api/v1/auth/dev-ai/legal/current` returns the versions in effect now, their hashes, the server time, and the items not yet in effect (`upcoming`). It needs no login or cookie. In the other mode it answers 404. If no terms or no notice is in effect yet, it answers 503. The route must exist in the API Gateway list (platform-infra, a separate change) before the screens use it.

Order for a new version, all steps before its `effectiveAt`:

1. Publish the web document, and compute its `sha256`.
2. Open one PR that adds the item to `legal-policy.json` (the list is never edited in place, only extended). Merge it and deploy the server.
3. Check `GET .../legal/current` in the target environment: `upcoming` must show the new version with the expected hash.
4. Deploy the screens that show the new version, before `effectiveAt`.

Rollback: go back only to a server build whose file already contains the version in effect now. A build with an older file would stop accepting that version, so check the file of the target build first. Changing the mode back to the old settings is not a rollback path for the consent rows that already carry hashes, which stay as they are.

## IAM (what the Dev AI code calls)

| Permission | Resource | Why |
|---|---|---|
| `dynamodb:GetItem`, `PutItem`, `UpdateItem`, `ConditionCheckItem` | identity table | Signup, terms consent, Google signup pending, verification (checks that no revoke is pending before the Open Beta grant), sessions, consent tokens, login use and connect confirmation |
| `dynamodb:GetItem`, `UpdateItem` (and `PutItem` for transactions) | account status table | Status and entitlement writes through `TransactWriteItems`, including the automatic Open Beta grant when an email is verified or a new Google account is created |
| `dynamodb:PutItem` | handoff table | The handoff row (now carries `scope`) |
| `secretsmanager:GetSecretValue` | the two secret ARNs only | Lazy fetch of the signing and email keys (the fetcher is still a skeleton) |
| `ses:SendEmail` | the verified sender identity ARN only | Only when sender is `ses` (platform-infra #103) |

No `dynamodb:DeleteItem` is needed: consent tokens, refresh tokens, Google signup pendings and email signup markers are consumed with a conditional `UpdateItem`.

## CORS decision

The Identity Lambda answers CORS itself, on the six Dev AI paths only: exact allowed origins, credentials on, methods
POST and OPTIONS, headers `Content-Type` and `Authorization`, `Vary: Origin`, no CORS headers for other origins. Do not
add CORS in API Gateway: both would send the headers and the browser rejects duplicates. The gateway-app
`DevAiCorsConfiguration` (credentials off) is a different path and is not changed.


Login support procedure (RPL-673). For a user who says the right password is refused. It is a support procedure, not a defense against lock-based interference, and it does not change the lock rules.
- Identity check: confirm the inquiry comes from the registered email address. The operator replies to that address and the user answers from it. A sender display name alone is not a confirmation. Never ask for a password, a verification code, or an identity document.
- If the check does not pass, do not say whether an account exists or is locked.
- Answer in this order: (1) wait a while and try again; (2) a device that is already signed in can keep using the service; (3) password reset, after telling the user that it ends web login and the Claude connection together, so they must sign in and reconnect; (4) operator check.
- Operator check: find the account with the email lookup in the access-operator runbook (section 2-3, read-only), then read `LOGINFAIL` as in "Operator unlock" above. Run the operator unlock only after the attacking source is blocked. Otherwise let the lock time end.
- Record in the ticket only the account number and the time. Never record the email address or the login ID.
- Permission status: the read permission for the email lookup (the email key secret) is UNKNOWN for deployment. Confirm it with the operations session before use.
