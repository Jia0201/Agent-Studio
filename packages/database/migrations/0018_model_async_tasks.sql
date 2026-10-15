CREATE TABLE `model_task_profiles` (
	`id` varchar(36) NOT NULL,
	`public_model_version_id` varchar(36) NOT NULL,
	`revision` varchar(80) NOT NULL,
	`definition` json NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `model_task_profiles_id` PRIMARY KEY(`id`),
	CONSTRAINT `model_task_profile_version` UNIQUE(`public_model_version_id`,`revision`)
);
--> statement-breakpoint
CREATE TABLE `model_tasks` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`queue_namespace` varchar(100) NOT NULL,
	`deployment_id` varchar(36) NOT NULL,
	`profile_id` varchar(36) NOT NULL,
	`idempotency_key` varchar(36) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`snapshot` json NOT NULL,
	`state` varchar(24) NOT NULL,
	`epoch` int NOT NULL DEFAULT 0,
	`lease_until` timestamp(3),
	`next_poll_at` timestamp(3) NOT NULL,
	`upstream_id` varchar(200),
	`input_file_id` varchar(200),
	`upstream` json,
	`cancel_requested` boolean NOT NULL DEFAULT false,
	`error` text,
	`result_status` varchar(16) NOT NULL DEFAULT 'none',
	`result_asset_id` varchar(36),
	`result_error` text,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `model_tasks_id` PRIMARY KEY(`id`),
	CONSTRAINT `model_task_idempotency` UNIQUE(`workspace_id`,`owner_user_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE INDEX `model_task_owner` ON `model_tasks` (`workspace_id`,`owner_user_id`);--> statement-breakpoint
CREATE INDEX `model_task_poll` ON `model_tasks` (`queue_namespace`,`next_poll_at`);