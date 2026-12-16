> 历史记录。旧库脚本已退役。当前安装和运行请使用[正式库说明](../../studio-deploy/TEST-DATABASES.md)。

# V004 model playground migration

V004 adds six `studio_v2_model_*` tables only. Java Platform is their single writer. They are unrelated to native Agent execution, whose authority remains official AgentScope Service. No legacy table is read or modified and no Python checkpoint is imported.

## Before applying

Stop only the new Java platform. Confirm the target schema is the authorized isolated `agent_studio_v2_test` MySQL database. Use a protected client option file; never put credentials in command arguments or reports. Back up that schema using `mysqldump --defaults-extra-file=/secure/path/test.cnf --single-transaction --routines --triggers agent_studio_v2_test > /secure/backup/pre-v004.sql`. Verify the dump is nonempty and restorable in a disposable schema. Check that none of the six V004 table names already exists. Apply `src/main/resources/db/V004__model_playground.sql` only once through the migration runner; do not source the old deployment script.

## Verification and rollback

Verify six table definitions, scope indexes and composite event/idempotency keys. Start a single Java platform process; its startup `models.recover()` fences requests from an earlier process as `submitting_unknown`, never transparently replaying provider calls. Multiple concurrent Java platform processes are not supported by this increment: do not run recovery against an active second instance. Stop-before-restart is mandatory.

Rollback by disabling the Java model routes and stopping the new platform. Retain all six tables and event evidence; no DROP is needed. Existing legacy platform data is untouched and the legacy service remains stopped unless explicitly requested. Restoring a backup over live data requires separate authorization.

## Routes and behavior

`ModelApi(Resources, Accounts)` owns ordinary `/api/runs`, `/api/conversations`, `/api/experiments` and attachment-session metadata routes. `ModelApi.events` handles `/api/runs/{id}/events`; attach it outside the JSON response handler after authentication/CSRF. Call `models.recover()` once after migration and before accepting traffic; close on shutdown.

OpenAI chat/completions, OpenAI responses and Anthropic SSE adapters issue real HTTP requests. Private addresses are refused except explicitly configured controlled test endpoints. Credentials are decrypted only for the request and never stored in run snapshots, requests or events. Configuration, provider and credential revision references plus resolved parameters are fixed at submission. 0 values remain explicit. A/B branches execute independently and only prior successful turns from the same branch enter context. User, tenant and workspace scope apply to submissions, history, events and experiments.

No retry on provider network failure or ambiguous stream termination. Missing terminal marker becomes `submitting_unknown`, retaining partial text. Cancellation stops local waiting, fences late updates and records that remote cancellation is not confirmed. SSE publishes persisted events with monotonic per-run cursors; reconnect replays only events after the cursor. Notifications are in-process and idle SSE uses a 15-second heartbeat, not a database polling worker. No background database polling is introduced.

Current explicit gaps: media adapters and attachments, Gemini/Cohere are not migrated. They return explicit errors rather than fabricated output. Versioned prompt rendering, frozen experiment replay, explicit completed/failed/cancelled rerun with attempt history, and reading conversations are available. Unknown outcomes cannot be retried; submit a new turn after checking the previous request. No live vendor testing is implied by controlled HTTP tests.

## Verified increment — 2026-11-01

The real independent workbench was exercised at 1440×900, device scale 1, through Java Platform and the isolated remote MySQL database, with the explicitly controlled HTTP model on port 18107. The old platform was not started. This is controlled service integration, not live vendor or deployment acceptance.

Browser command (run from `project/studio-web`, with the already-created private test-account browser state):

```sh
node tests/model-java-live.mjs
```

The script creates labelled controlled provider/model configurations for the existing test account, not new accounts. It does not print or modify authentication credentials. It records script/JAR SHA-256 and timestamps. Successful evidence:

- `studio-web/output/model-java/2026-11-01T12-49-19.234Z/report.json`
- `studio-web/output/model-java/2026-11-01T12-49-19.234Z/controlled-events.json`
- `studio-web/output/model-java/2026-11-01T12-49-19.234Z/single-chat-1440.png`
- `studio-web/output/model-java/2026-11-01T12-49-19.234Z/dual-chat-1440.png`
- `studio-web/output/model-java/2026-11-01T12-49-19.234Z/dual-debug-1440.png`

Verified existing UI single/dual sends, real controlled streaming output, 0 temperature/top-p, immutable deployment and credential revisions, reported usage, idempotency and body-conflict 409, persisted SSE terminal event and cursor resume without duplicate events, anonymous 401, and request/parameter Debug display. Screenshots were visually inspected. The initial test-selector failure remains at `studio-web/output/model-java/2026-11-01T12-46-54.983Z/`; it was not discarded or relabelled as success.

Unit/integration test command (run from `project/studio-platform-java`, using the repository's locked toolchain):

```sh
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
../.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
-s ../.local/toolchains/mcp-java/settings.xml \
-Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
-Dtest=ModelConversationsTest test
```

`ModelConversationsTest` covers controlled HTTP execution, A/B context separation, 0 values, scope denial, idempotency, explicit retries preserving attempts, incomplete-stream unknown results, cancellation races, late old-attempt fences, restart fence, frozen prompt/resource/experiment versions, and Anthropic/Responses terminal decoding. The root integration runner owns final Maven build evidence; do not infer that a browser artifact's JAR includes later source changes merely from its creation time. The browser report records the exact tested JAR hash.

Read-only browser traffic observation (restores the already-completed conversation and consumes its real SSE, then watches 10 seconds of traffic; creates no model or run):

```sh
cd ../studio-web
node tests/model-idle-live.mjs output/model-java/2026-11-01T12-49-19.234Z/report.json
```

The idle probe measures `/api/runs` browser requests. It does not claim to measure all database queries or background activity in other services. Model SSE notifications are scoped to a run, with subscriber cleanup and at most one identity recheck per 15 seconds. Output events store only the new delta and its offset; UI snapshots expose the complete accumulated response.

Actual idle probe result: `studio-web/output/model-idle/2026-11-01T12-52-00.374Z/report.json` passed. After the real persisted SSE reached `succeeded` and closed, the restored model conversation was observed for **10,009 ms**: **0 `/api/runs` requests**, and **0 total `/api/` requests**. Evidence includes `completed-idle-1440.png`. This was a read-only probe and did not submit another inference request.
