CREATE TABLE `prompt_template_versions` (
	`id` varchar(36) NOT NULL,
	`template_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`version` int NOT NULL,
	`name` varchar(120) NOT NULL,
	`description` varchar(500) NOT NULL,
	`content` mediumtext NOT NULL,
	`category` varchar(50) NOT NULL,
	`supported_operations` json NOT NULL,
	`variables` json NOT NULL,
	`tags` json NOT NULL,
	`created_by_user_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `prompt_template_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `prompt_template_version` UNIQUE(`template_id`,`version`)
);
--> statement-breakpoint
CREATE TABLE `prompt_templates` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`created_by_user_id` varchar(36) NOT NULL,
	`name` varchar(120) NOT NULL,
	`description` varchar(500) NOT NULL,
	`content` mediumtext NOT NULL,
	`category` varchar(50) NOT NULL,
	`supported_operations` json NOT NULL,
	`variables` json NOT NULL,
	`tags` json NOT NULL,
	`current_version` int NOT NULL DEFAULT 1,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	`deleted_at` timestamp(3),
	CONSTRAINT `prompt_templates_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
ALTER TABLE `users` ADD `display_name` varchar(120);--> statement-breakpoint
ALTER TABLE `users` ADD `avatar_asset_id` varchar(36);--> statement-breakpoint
ALTER TABLE `users` ADD `profile_session_id` varchar(36);--> statement-breakpoint
ALTER TABLE `users` ADD `password_changed_at` timestamp(3);--> statement-breakpoint
ALTER TABLE `users` ADD `updated_at` timestamp(3) DEFAULT (now()) NOT NULL;--> statement-breakpoint
CREATE INDEX `prompt_version_workspace` ON `prompt_template_versions` (`workspace_id`,`template_id`);--> statement-breakpoint
CREATE INDEX `prompt_ws_deleted` ON `prompt_templates` (`workspace_id`,`deleted_at`);--> statement-breakpoint
CREATE INDEX `prompt_ws_category` ON `prompt_templates` (`workspace_id`,`category`);--> statement-breakpoint
CREATE INDEX `prompt_ws_updated` ON `prompt_templates` (`workspace_id`,`updated_at`);--> statement-breakpoint
CREATE INDEX `prompt_creator` ON `prompt_templates` (`created_by_user_id`);