CREATE TABLE `agent_api_keys` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`owner_user_id` varchar(36) NOT NULL,
	`name` varchar(80) NOT NULL,
	`secret_hash` varchar(64) NOT NULL,
	`mask` varchar(32) NOT NULL,
	`application_ids` json NOT NULL,
	`expires_at` timestamp(3) NOT NULL,
	`revoked_at` timestamp(3),
	`last_used_at` timestamp(3),
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `agent_api_keys_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE INDEX `agent_api_keys_owner` ON `agent_api_keys` (`workspace_id`,`owner_user_id`,`created_at`);