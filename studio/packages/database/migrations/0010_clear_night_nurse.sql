CREATE TABLE `public_catalog_revisions` (
	`id` varchar(36) NOT NULL,
	`revision` varchar(40) NOT NULL,
	`status` varchar(16) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`published_at` timestamp(3),
	CONSTRAINT `public_catalog_revisions_id` PRIMARY KEY(`id`),
	CONSTRAINT `public_catalog_revision_unique` UNIQUE(`revision`)
);
--> statement-breakpoint
CREATE TABLE `public_model_versions` (
	`id` varchar(36) NOT NULL,
	`public_model_id` varchar(36) NOT NULL,
	`catalog_revision_id` varchar(36) NOT NULL,
	`version` int NOT NULL,
	`display_name` varchar(160) NOT NULL,
	`recommended` boolean NOT NULL,
	`lifecycle` varchar(20) NOT NULL,
	`route_ids` json NOT NULL,
	`parameter_contracts` json NOT NULL,
	`sources` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `public_model_versions_id` PRIMARY KEY(`id`),
	CONSTRAINT `public_model_version_unique` UNIQUE(`public_model_id`,`catalog_revision_id`)
);
--> statement-breakpoint
CREATE TABLE `public_models` (
	`id` varchar(36) NOT NULL,
	`catalog_provider_id` varchar(64) NOT NULL,
	`catalog_model_id` varchar(160) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `public_models_id` PRIMARY KEY(`id`),
	CONSTRAINT `public_model_identity` UNIQUE(`catalog_provider_id`,`catalog_model_id`)
);
--> statement-breakpoint
CREATE TABLE `public_providers` (
	`id` varchar(36) NOT NULL,
	`catalog_revision_id` varchar(36) NOT NULL,
	`catalog_provider_id` varchar(64) NOT NULL,
	`name` varchar(120) NOT NULL,
	`region` varchar(16) NOT NULL,
	`sort_order` int NOT NULL,
	`default_route_id` varchar(80) NOT NULL,
	`inputs` json NOT NULL,
	`connection_fields` json,
	`connection_profiles` json,
	`routes` json NOT NULL,
	`notes` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `public_providers_id` PRIMARY KEY(`id`),
	CONSTRAINT `public_provider_revision_unique` UNIQUE(`catalog_revision_id`,`catalog_provider_id`)
);
--> statement-breakpoint
ALTER TABLE `deployments` DROP INDEX `deployment_catalog_identity`;--> statement-breakpoint
ALTER TABLE `provider_imports` DROP INDEX `provider_import_idempotency`;--> statement-breakpoint
DROP INDEX `model_validation_current` ON `model_validations`;--> statement-breakpoint
DROP INDEX `provider_import_workspace_created` ON `provider_imports`;--> statement-breakpoint
ALTER TABLE `credentials` ADD `owner_user_id` varchar(36);--> statement-breakpoint
ALTER TABLE `deployments` ADD `owner_user_id` varchar(36);--> statement-breakpoint
ALTER TABLE `deployments` ADD `public_model_version_id` varchar(36);--> statement-breakpoint
ALTER TABLE `model_validations` ADD `owner_user_id` varchar(36);--> statement-breakpoint
ALTER TABLE `provider_imports` ADD `owner_user_id` varchar(36);--> statement-breakpoint
ALTER TABLE `providers` ADD `owner_user_id` varchar(36);--> statement-breakpoint
ALTER TABLE `deployments` ADD CONSTRAINT `deployment_catalog_identity` UNIQUE(`workspace_id`,`owner_user_id`,`provider_id`,`credential_id`,`catalog_model_id`,`purpose`);--> statement-breakpoint
ALTER TABLE `provider_imports` ADD CONSTRAINT `provider_import_idempotency` UNIQUE(`workspace_id`,`owner_user_id`,`idempotency_key`);--> statement-breakpoint
CREATE INDEX `public_catalog_status` ON `public_catalog_revisions` (`status`,`published_at`);--> statement-breakpoint
CREATE INDEX `public_model_revision` ON `public_model_versions` (`catalog_revision_id`,`recommended`);--> statement-breakpoint
CREATE INDEX `public_provider_order` ON `public_providers` (`catalog_revision_id`,`sort_order`);--> statement-breakpoint
CREATE INDEX `credential_owner_provider` ON `credentials` (`workspace_id`,`owner_user_id`,`provider_id`);--> statement-breakpoint
CREATE INDEX `deployment_owner_enabled` ON `deployments` (`workspace_id`,`owner_user_id`,`enabled`);--> statement-breakpoint
CREATE INDEX `provider_owner_created` ON `providers` (`workspace_id`,`owner_user_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `model_validation_current` ON `model_validations` (`workspace_id`,`owner_user_id`,`deployment_id`,`deployment_version`,`operation`,`created_at`);--> statement-breakpoint
CREATE INDEX `provider_import_workspace_created` ON `provider_imports` (`workspace_id`,`owner_user_id`,`created_at`);