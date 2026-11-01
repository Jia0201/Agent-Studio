CREATE TABLE `agent_application_drafts` (
	`application_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`revision` int NOT NULL,
	`schema_version` varchar(40) NOT NULL,
	`definition_json` mediumtext NOT NULL,
	`definition_hash` varchar(64) NOT NULL,
	`updated_by_user_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_application_drafts_application_id` PRIMARY KEY(`application_id`),
	CONSTRAINT `agent_draft_app_revision` UNIQUE(`application_id`,`revision`)
);
--> statement-breakpoint
CREATE TABLE `agent_application_versions` (
	`id` varchar(36) NOT NULL,
	`application_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`version` int NOT NULL,
	`source_draft_revision` int NOT NULL,
	`schema_version` varchar(40) NOT NULL,
	`definition_json` mediumtext NOT NULL,
	`content_hash` varchar(64) NOT NULL,
	`compiler_version` varchar(40) NOT NULL,
	`created_by_user_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_application_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_app_version_number` UNIQUE(`application_id`,`version`),
	CONSTRAINT `agent_app_version_hash` UNIQUE(`application_id`,`content_hash`,`compiler_version`)
);
--> statement-breakpoint
CREATE TABLE `agent_applications` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`name` varchar(120) NOT NULL,
	`source` varchar(24) NOT NULL,
	`goal` text NOT NULL,
	`current_draft_revision` int NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	`archived_at` timestamp(3),
	CONSTRAINT `agent_applications_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `agent_artifact_intents` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`scope_type` varchar(24) NOT NULL,
	`scope_key` varchar(48) NOT NULL,
	`run_id` varchar(36),
	`resource_version_id` varchar(36),
	`producer_operation_id` varchar(160) NOT NULL,
	`output_key` varchar(160) NOT NULL,
	`purpose` varchar(48) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`content_hash` varchar(64),
	`asset_id` varchar(36),
	`status` varchar(24) NOT NULL,
	`last_error` text,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_artifact_intents_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_artifact_identity` UNIQUE(`workspace_id`,`owner_user_id`,`scope_type`,`scope_key`,`producer_operation_id`,`output_key`)
);
--> statement-breakpoint
CREATE TABLE `agent_asset_links` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`asset_id` varchar(36) NOT NULL,
	`owner_type` varchar(32) NOT NULL,
	`owner_id` varchar(36) NOT NULL,
	`purpose` varchar(48) NOT NULL,
	`retention_until` timestamp(3),
	`released_at` timestamp(3),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_asset_links_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_asset_link_identity` UNIQUE(`asset_id`,`owner_type`,`owner_id`,`purpose`)
);
--> statement-breakpoint
CREATE TABLE `agent_events` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`schema_version` varchar(40) NOT NULL,
	`event_type` varchar(80) NOT NULL,
	`event_sequence` bigint unsigned NOT NULL,
	`source_id` varchar(120) NOT NULL,
	`source_event_id` varchar(160) NOT NULL,
	`source_sequence` bigint unsigned NOT NULL,
	`instance_id` varchar(36),
	`span_id` varchar(36),
	`payload_json` json NOT NULL,
	`payload_hash` varchar(64) NOT NULL,
	`payload_asset_id` varchar(36),
	`completeness` varchar(20) NOT NULL,
	`occurred_at` timestamp(3) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_events_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_event_sequence` UNIQUE(`run_id`,`event_sequence`),
	CONSTRAINT `agent_event_source` UNIQUE(`source_id`,`run_id`,`source_event_id`)
);
--> statement-breakpoint
CREATE TABLE `agent_execution_identities` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`application_version_id` varchar(36) NOT NULL,
	`kind` varchar(24) NOT NULL,
	`status` varchar(20) NOT NULL,
	`grant_revision` int NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`revoked_at` timestamp(3),
	CONSTRAINT `agent_execution_identities_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `agent_member_versions` (
	`id` varchar(36) NOT NULL,
	`application_version_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`member_key` varchar(80) NOT NULL,
	`role` varchar(80) NOT NULL,
	`system_prompt` mediumtext,
	`context_policy_json` json NOT NULL,
	`memory_policy_json` json NOT NULL,
	`execution_policy_json` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_member_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_member_version_key` UNIQUE(`application_version_id`,`member_key`)
);
--> statement-breakpoint
CREATE TABLE `agent_model_bindings` (
	`id` varchar(36) NOT NULL,
	`application_version_id` varchar(36) NOT NULL,
	`member_version_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`role` varchar(48) NOT NULL,
	`model_deployment_id` varchar(36) NOT NULL,
	`model_deployment_version` int NOT NULL,
	`parameter_definition_version` int NOT NULL,
	`settings_json` json NOT NULL,
	`resolved_parameters_json` json NOT NULL,
	`endpoint_contract_hash` varchar(64) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_model_bindings_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_binding_member_role` UNIQUE(`member_version_id`,`role`)
);
--> statement-breakpoint
CREATE TABLE `agent_operation_ledger` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`span_id` varchar(36),
	`operation_id` varchar(160) NOT NULL,
	`operation_type` varchar(48) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`upstream_idempotency_key` varchar(200),
	`upstream_request_id` varchar(200),
	`status` varchar(20) NOT NULL,
	`result_ref` varchar(512),
	`last_error_code` varchar(80),
	`last_error` text,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_operation_ledger_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_operation_identity` UNIQUE(`run_id`,`operation_id`)
);
--> statement-breakpoint
CREATE TABLE `agent_outbox` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`kind` varchar(40) NOT NULL,
	`payload_json` json NOT NULL,
	`available_at` timestamp(3) NOT NULL,
	`delivered_at` timestamp(3),
	`retry_count` int NOT NULL,
	`last_error` text,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_outbox_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `agent_resource_versions` (
	`id` varchar(36) NOT NULL,
	`resource_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`revision` int NOT NULL,
	`schema_version` varchar(40) NOT NULL,
	`content_hash` varchar(64) NOT NULL,
	`manifest_json` json NOT NULL,
	`content_asset_id` varchar(36),
	`created_by_user_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_resource_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_resource_revision` UNIQUE(`resource_id`,`revision`),
	CONSTRAINT `agent_resource_hash` UNIQUE(`resource_id`,`content_hash`)
);
--> statement-breakpoint
CREATE TABLE `agent_resources` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`type` varchar(32) NOT NULL,
	`name` varchar(120) NOT NULL,
	`current_revision` int NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	`archived_at` timestamp(3),
	CONSTRAINT `agent_resources_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `agent_runs` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`session_id` varchar(36) NOT NULL,
	`application_version_id` varchar(36),
	`source_draft_revision` int,
	`release_id` varchar(36),
	`deployment_id` varchar(36),
	`execution_identity_id` varchar(36) NOT NULL,
	`trigger_type` varchar(24) NOT NULL,
	`caller_user_id` varchar(36),
	`caller_token_id` varchar(36),
	`snapshot_json` mediumtext NOT NULL,
	`snapshot_hash` varchar(64) NOT NULL,
	`schema_version` varchar(40) NOT NULL,
	`idempotency_key` varchar(120) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`status` varchar(32) NOT NULL,
	`next_event_sequence` bigint unsigned NOT NULL,
	`dispatch_revision` int NOT NULL,
	`lease_epoch` bigint unsigned NOT NULL,
	`lease_holder` varchar(120),
	`lease_until` timestamp(3),
	`expected_runtime_digest` varchar(80) NOT NULL,
	`actual_runtime_digest` varchar(80),
	`error_code` varchar(80),
	`error_stage` varchar(64),
	`error_detail` text,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	`started_at` timestamp(3),
	`completed_at` timestamp(3),
	CONSTRAINT `agent_runs_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_run_idempotency` UNIQUE(`workspace_id`,`owner_user_id`,`session_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE TABLE `agent_runtime_executions` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`dispatch_revision` int NOT NULL,
	`runtime_execution_key` varchar(180) NOT NULL,
	`lease_epoch` bigint unsigned NOT NULL,
	`runtime_id` varchar(120) NOT NULL,
	`status` varchar(24) NOT NULL,
	`started_at` timestamp(3),
	`heartbeat_at` timestamp(3),
	`ended_at` timestamp(3),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_runtime_executions_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_runtime_run_dispatch` UNIQUE(`run_id`,`dispatch_revision`),
	CONSTRAINT `agent_runtime_execution_key` UNIQUE(`runtime_execution_key`)
);
--> statement-breakpoint
CREATE TABLE `agent_sessions` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`application_id` varchar(36) NOT NULL,
	`business_session_id` varchar(36) NOT NULL,
	`active_run_id` varchar(36),
	`revision` int NOT NULL,
	`status` varchar(20) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_sessions_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_session_business` UNIQUE(`workspace_id`,`owner_user_id`,`business_session_id`)
);
--> statement-breakpoint
CREATE INDEX `agent_draft_owner` ON `agent_application_drafts` (`workspace_id`,`owner_user_id`);--> statement-breakpoint
CREATE INDEX `agent_app_version_owner` ON `agent_application_versions` (`workspace_id`,`owner_user_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_app_owner_updated` ON `agent_applications` (`workspace_id`,`owner_user_id`,`updated_at`);--> statement-breakpoint
CREATE INDEX `agent_artifact_recovery` ON `agent_artifact_intents` (`status`,`updated_at`);--> statement-breakpoint
CREATE INDEX `agent_artifact_asset` ON `agent_artifact_intents` (`asset_id`);--> statement-breakpoint
CREATE INDEX `agent_asset_link_owner` ON `agent_asset_links` (`workspace_id`,`owner_user_id`,`owner_type`,`owner_id`);--> statement-breakpoint
CREATE INDEX `agent_asset_link_active` ON `agent_asset_links` (`asset_id`,`released_at`,`retention_until`);--> statement-breakpoint
CREATE INDEX `agent_event_owner_received` ON `agent_events` (`workspace_id`,`owner_user_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_exec_identity_owner` ON `agent_execution_identities` (`workspace_id`,`owner_user_id`,`status`);--> statement-breakpoint
CREATE INDEX `agent_member_owner` ON `agent_member_versions` (`workspace_id`,`owner_user_id`);--> statement-breakpoint
CREATE INDEX `agent_binding_version_member` ON `agent_model_bindings` (`application_version_id`,`member_version_id`);--> statement-breakpoint
CREATE INDEX `agent_binding_owner` ON `agent_model_bindings` (`workspace_id`,`owner_user_id`);--> statement-breakpoint
CREATE INDEX `agent_operation_reconcile` ON `agent_operation_ledger` (`status`,`updated_at`);--> statement-breakpoint
CREATE INDEX `agent_operation_owner` ON `agent_operation_ledger` (`workspace_id`,`owner_user_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_outbox_pending` ON `agent_outbox` (`delivered_at`,`available_at`);--> statement-breakpoint
CREATE INDEX `agent_outbox_run` ON `agent_outbox` (`run_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_resource_version_owner` ON `agent_resource_versions` (`workspace_id`,`owner_user_id`);--> statement-breakpoint
CREATE INDEX `agent_resource_owner_type` ON `agent_resources` (`workspace_id`,`owner_user_id`,`type`,`updated_at`);--> statement-breakpoint
CREATE INDEX `agent_run_session_created` ON `agent_runs` (`session_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_run_dispatch` ON `agent_runs` (`status`,`lease_until`,`updated_at`);--> statement-breakpoint
CREATE INDEX `agent_run_owner_status` ON `agent_runs` (`workspace_id`,`owner_user_id`,`status`,`created_at`);--> statement-breakpoint
CREATE INDEX `agent_runtime_owner_status` ON `agent_runtime_executions` (`workspace_id`,`owner_user_id`,`status`);--> statement-breakpoint
CREATE INDEX `agent_session_application` ON `agent_sessions` (`application_id`,`updated_at`);