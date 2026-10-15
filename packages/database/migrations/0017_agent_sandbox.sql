CREATE TABLE `agent_sandbox_events` (
	`id` varchar(36) NOT NULL,
	`execution_id` varchar(36) NOT NULL,
	`source_event_id` varchar(36) NOT NULL,
	`sequence` int NOT NULL,
	`payload_hash` varchar(64) NOT NULL,
	`event_json` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_sandbox_events_id` PRIMARY KEY(`id`),
	CONSTRAINT `sandbox_event_source` UNIQUE(`execution_id`,`source_event_id`),
	CONSTRAINT `sandbox_event_sequence` UNIQUE(`execution_id`,`sequence`)
);
--> statement-breakpoint
CREATE TABLE `agent_sandbox_executions` (
	`id` varchar(36) NOT NULL,
	`tenant_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`operation_id` varchar(36) NOT NULL,
	`resource_version_id` varchar(36) NOT NULL,
	`policy_version_id` varchar(36) NOT NULL,
	`member_key` varchar(80) NOT NULL,
	`run_epoch` bigint unsigned NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`spec_json` json NOT NULL,
	`status` varchar(20) NOT NULL,
	`grant_expires_at` timestamp(3) NOT NULL,
	`lease_until` timestamp(3),
	`last_sequence` int NOT NULL DEFAULT 0,
	`result_hash` varchar(64),
	`result_asset_id` varchar(36),
	`error_code` varchar(80),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`completed_at` timestamp(3),
	CONSTRAINT `agent_sandbox_executions_id` PRIMARY KEY(`id`),
	CONSTRAINT `sandbox_run_operation` UNIQUE(`run_id`,`operation_id`)
);
--> statement-breakpoint
CREATE TABLE `agent_sandbox_objects` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`execution_id` varchar(36),
	`resource_version_id` varchar(36),
	`purpose` varchar(20) NOT NULL,
	`output_key` varchar(240) NOT NULL,
	`object_key` text NOT NULL,
	`sha256` varchar(64) NOT NULL,
	`bytes` int NOT NULL,
	`status` varchar(16) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_sandbox_objects_id` PRIMARY KEY(`id`),
	CONSTRAINT `sandbox_output_key` UNIQUE(`execution_id`,`output_key`),
	CONSTRAINT `sandbox_package_object` UNIQUE(`resource_version_id`,`purpose`)
);
--> statement-breakpoint
CREATE TABLE `agent_sandbox_policies` (
	`id` varchar(36) NOT NULL,
	`name` varchar(120) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`idempotency_key` varchar(36) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`image` varchar(300) NOT NULL,
	`network` json NOT NULL,
	`timeout_seconds` int NOT NULL,
	`max_output_bytes` int NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`revoked_at` timestamp(3),
	CONSTRAINT `agent_sandbox_policies_id` PRIMARY KEY(`id`),
	CONSTRAINT `sandbox_policy_create_key` UNIQUE(`owner_user_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE TABLE `agent_skill_packages` (
	`id` varchar(36) NOT NULL,
	`tenant_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`resource_id` varchar(36) NOT NULL,
	`resource_version_id` varchar(36) NOT NULL,
	`policy_version_id` varchar(36) NOT NULL,
	`idempotency_key` varchar(36) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`package_hash` varchar(64) NOT NULL,
	`entrypoint` varchar(240) NOT NULL,
	`bundle_asset_id` varchar(36) NOT NULL,
	`file_manifest` json NOT NULL,
	`status` varchar(16) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_skill_packages_id` PRIMARY KEY(`id`),
	CONSTRAINT `skill_package_create_key` UNIQUE(`workspace_id`,`owner_user_id`,`idempotency_key`),
	CONSTRAINT `skill_package_resource_version` UNIQUE(`resource_version_id`)
);
--> statement-breakpoint
CREATE INDEX `sandbox_execution_owner` ON `agent_sandbox_executions` (`workspace_id`,`owner_user_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `sandbox_object_owner` ON `agent_sandbox_objects` (`workspace_id`,`owner_user_id`);