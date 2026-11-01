CREATE TABLE `agent_application_creation_keys` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`idempotency_key` varchar(120) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`application_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_application_creation_keys_id` PRIMARY KEY(`id`),
	CONSTRAINT `agent_app_create_owner_key` UNIQUE(`workspace_id`,`owner_user_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE INDEX `agent_app_create_application` ON `agent_application_creation_keys` (`application_id`);