CREATE TABLE `artifacts` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`attempt_id` varchar(36),
	`name` varchar(160) NOT NULL,
	`mime` varchar(80) NOT NULL,
	`size` int NOT NULL,
	`sha256` varchar(64) NOT NULL,
	`status` varchar(24) NOT NULL,
	`remote_source` json,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `artifacts_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `attempts` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`status` varchar(32) NOT NULL DEFAULT 'queued',
	`text` text NOT NULL,
	`result` json,
	`error` text,
	`request` json,
	`usage` json,
	`provider_job_id` varchar(200),
	`provider_request_id` varchar(200),
	`lease_until` timestamp(3),
	`started_at` timestamp(3),
	`completed_at` timestamp(3),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `attempts_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `audit_events` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`action` varchar(80) NOT NULL,
	`target_id` varchar(36) NOT NULL,
	`detail` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `audit_events_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `conversation_branches` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`conversation_id` varchar(36) NOT NULL,
	`side` varchar(1) NOT NULL,
	`deployment_id` varchar(36) NOT NULL,
	`seed` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `conversation_branches_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `conversations` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`title` varchar(120) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `conversations_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `credentials` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`provider_id` varchar(36) NOT NULL,
	`alias` varchar(80) NOT NULL,
	`ciphertext` text NOT NULL,
	`mask` varchar(20) NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`revoked` boolean NOT NULL DEFAULT false,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `credentials_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `deployment_versions` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`deployment_id` varchar(36) NOT NULL,
	`version` int NOT NULL,
	`config` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `deployment_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `deployment_version_unique` UNIQUE(`deployment_id`,`version`)
);
--> statement-breakpoint
CREATE TABLE `deployments` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`name` varchar(80) NOT NULL,
	`provider_id` varchar(36) NOT NULL,
	`credential_id` varchar(36) NOT NULL,
	`version` int NOT NULL DEFAULT 1,
	`config` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `deployments_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `experiments` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`name` varchar(120) NOT NULL,
	`snapshot` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `experiments_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `memberships` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`role` varchar(12) NOT NULL,
	CONSTRAINT `memberships_id` PRIMARY KEY(`id`),
	CONSTRAINT `membership_unique` UNIQUE(`workspace_id`,`user_id`)
);
--> statement-breakpoint
CREATE TABLE `outbox_events` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`attempt_id` varchar(36) NOT NULL,
	`kind` varchar(20) NOT NULL,
	`available_at` timestamp(3) NOT NULL,
	`delivered_at` timestamp(3),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `outbox_events_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `providers` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`name` varchar(80) NOT NULL,
	`protocol` varchar(24) NOT NULL,
	`base_url` varchar(500) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `providers_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `run_events` (
	`id` int AUTO_INCREMENT NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`run_id` varchar(36) NOT NULL,
	`attempt_id` varchar(36) NOT NULL,
	`type` varchar(40) NOT NULL,
	`data` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `run_events_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `runs` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`conversation_id` varchar(36),
	`branch_id` varchar(36),
	`turn_id` varchar(36) NOT NULL,
	`side` varchar(1) NOT NULL,
	`status` varchar(32) NOT NULL DEFAULT 'queued',
	`snapshot` json NOT NULL,
	`attempt_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `runs_id` PRIMARY KEY(`id`),
	CONSTRAINT `run_turn_side` UNIQUE(`turn_id`,`side`)
);
--> statement-breakpoint
CREATE TABLE `sessions` (
	`id` varchar(36) NOT NULL,
	`token_hash` varchar(64) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`last_seen_at` timestamp(3) NOT NULL,
	`expires_at` timestamp(3) NOT NULL,
	`revoked` boolean NOT NULL DEFAULT false,
	CONSTRAINT `sessions_id` PRIMARY KEY(`id`),
	CONSTRAINT `sessions_token_hash_unique` UNIQUE(`token_hash`)
);
--> statement-breakpoint
CREATE TABLE `comparison_turns` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`conversation_id` varchar(36),
	`idempotency_key` varchar(36) NOT NULL,
	`payload_hash` varchar(64) NOT NULL,
	`input` text NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `comparison_turns_id` PRIMARY KEY(`id`),
	CONSTRAINT `turn_idempotency` UNIQUE(`workspace_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE TABLE `usage_events` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`attempt_id` varchar(36) NOT NULL,
	`source` varchar(40) NOT NULL,
	`event_id` varchar(100) NOT NULL,
	`revision` int NOT NULL,
	`usage` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `usage_events_id` PRIMARY KEY(`id`),
	CONSTRAINT `usage_dedupe` UNIQUE(`attempt_id`,`source`,`event_id`),
	CONSTRAINT `usage_revision` UNIQUE(`attempt_id`,`source`,`revision`)
);
--> statement-breakpoint
CREATE TABLE `users` (
	`id` varchar(36) NOT NULL,
	`phone` varchar(24) NOT NULL,
	`password_hash` text NOT NULL,
	`verified_at` timestamp,
	`disabled` boolean NOT NULL DEFAULT false,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `users_id` PRIMARY KEY(`id`),
	CONSTRAINT `users_phone_unique` UNIQUE(`phone`)
);
--> statement-breakpoint
CREATE TABLE `workspaces` (
	`id` varchar(36) NOT NULL,
	`name` varchar(80) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `workspaces_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE INDEX `events_run_id` ON `run_events` (`run_id`,`id`);--> statement-breakpoint
CREATE INDEX `runs_ws_created` ON `runs` (`workspace_id`,`created_at`);