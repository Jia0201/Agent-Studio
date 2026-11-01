CREATE TABLE `user_model_parameter_defaults` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`deployment_id` varchar(36) NOT NULL,
	`settings` json NOT NULL,
	`parameter_definition_version` int NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `user_model_parameter_defaults_id` PRIMARY KEY(`id`),
	CONSTRAINT `user_model_parameter_default_unique` UNIQUE(`workspace_id`,`user_id`,`deployment_id`)
);
--> statement-breakpoint
CREATE INDEX `user_model_parameter_default_deployment` ON `user_model_parameter_defaults` (`deployment_id`);