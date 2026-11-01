CREATE TABLE `public_model_upgrade_records` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`deployment_id` varchar(36) NOT NULL,
	`from_public_model_version_id` varchar(36) NOT NULL,
	`to_public_model_version_id` varchar(36) NOT NULL,
	`from_deployment_version` int NOT NULL,
	`to_deployment_version` int NOT NULL,
	`before_config` json NOT NULL,
	`after_config` json NOT NULL,
	`personal_defaults_before` json NOT NULL,
	`personal_defaults_after` json NOT NULL,
	`status` varchar(16) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`rolled_back_at` timestamp(3),
	CONSTRAINT `public_model_upgrade_records_id` PRIMARY KEY(`id`),
	CONSTRAINT `public_model_upgrade_once` UNIQUE(`deployment_id`,`to_public_model_version_id`)
);
--> statement-breakpoint
CREATE INDEX `public_model_upgrade_workspace` ON `public_model_upgrade_records` (`workspace_id`,`created_at`);