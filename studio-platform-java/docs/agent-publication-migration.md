> 历史记录。旧库脚本已退役。当前安装和运行请使用[正式库说明](../../studio-deploy/TEST-DATABASES.md)。

# V005 Agent publication migration

Java Platform exclusively owns business Agent configuration, immutable formal release records, and the current/previous publication pointer. Official AgentScope Service owns executable definitions, sessions and execution. Publishing registers and reads back a fixed official definition; it does not run the model or create a chat session.

## Additive schema and controlled rollout

V005 adds only `studio_v2_agent_publication`, `studio_v2_agent_deployment`, and `studio_v2_publication_request`. It does not modify V001 configuration rows or official tables. Before applying, stop only the new Java Platform, confirm the authorized isolated MySQL `agent_studio_v2_test` schema, back up with a protected client option file (`mysqldump --defaults-extra-file=/secure/test.cnf --single-transaction --routines --triggers agent_studio_v2_test > /secure/backup/pre-v005.sql`), and verify the backup is nonempty/restorable. Check the three table names do not already exist, then apply `src/main/resources/db/V005__agent_publications.sql` once through the migration runner. The legacy deployment script must not be executed. No production migration is authorized by this document.

Rollback: disable `PublicationApi` routing and stop the new platform. Retain the new tables and historical evidence; do not drop data. Configuration revisions and existing execution sessions are untouched. No legacy platform startup is needed or implied.

## Routes and transaction ordering

- `GET /api/agent-applications/{id}/versions`: formal versions only, not every saved draft.
- `GET /api/agent-applications/{id}/releases`: releases and the authoritative current/previous pointer.
- `POST /api/agent-applications/{id}/publish`: `expectedRevision`, `expectedDeploymentRevision`, `Idempotency-Key`.
- `POST /api/agent-deployments/{id}/rollback`: `releaseId`, `expectedRevision`, `Idempotency-Key`.

Wire `PublicationApi.handle` before legacy Agent compatibility routing. Decorate its application detail/list results with `PublicationApi.decorate`; it uses one scoped batch query for list publication state.

Publish checks immutable configuration and pointer revision, then calls `ExecutionLinks.prepareConfiguration` outside a database transaction. Only after official registration/read-back succeeds does a transaction lock the Agent, recheck configuration/pointer CAS, create formal `v1`, `v2`, etc and switch the pointer. Failure or a concurrent edit leaves the previous pointer intact. Official registrations that lose CAS may remain unused; they are not falsely marked published or automatically deleted. Concurrent identical publication requests can prepare the same immutable definition more than once; official preparation must be idempotent for that fixed definition.

Publishing an already-published immutable configuration reuses its existing formal version. It does not manufacture another version merely because a client clicked twice. Rollback prepares the selected fixed historical configuration, checks the pointer CAS and changes only the pointer; it never rewrites an existing Run, session, checkpoint or edited configuration. Replaying the same idempotency key returns the same committed result; reuse with a different request returns 409.

Current UI deliberately exposes no fabricated external stream URL. `channels.web/mobile/external` are false until the corresponding publication consumption routes are integrated. The mobile experience action is hidden. Existing official sessions remain pinned; automatic adoption of a newer release on the next turn is a tracked migration gap, not a completed feature or a permanent change to the requested behavior. Running requests remain unaffected.

## Verification

`AgentPublicationsTest` uses an explicitly controlled `Prepare` callback, H2 MySQL compatibility and real platform configuration code to test the publication transaction boundary. This validates publication orchestration/CAS semantics, not official network registration. Official preparation integration and browser results must be reported separately. Build and execute with the same pinned Maven toolchain as `model-playground-migration.md`, substituting `-Dtest=AgentPublicationsTest test`.
