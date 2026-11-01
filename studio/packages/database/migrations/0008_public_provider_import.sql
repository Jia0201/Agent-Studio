ALTER TABLE `providers` ADD `origin` varchar(20) NOT NULL DEFAULT 'legacy';--> statement-breakpoint
ALTER TABLE `providers` ADD `catalog_provider_id` varchar(64);--> statement-breakpoint
ALTER TABLE `providers` ADD `catalog_revision` varchar(40);--> statement-breakpoint
ALTER TABLE `providers` ADD `profile_id` varchar(80);--> statement-breakpoint
ALTER TABLE `providers` ADD `connection_config` json;--> statement-breakpoint
ALTER TABLE `providers` ADD `enabled` boolean NOT NULL DEFAULT true;--> statement-breakpoint
ALTER TABLE `providers` ADD `revision` int NOT NULL DEFAULT 1;--> statement-breakpoint
ALTER TABLE `deployments` ADD `catalog_model_id` varchar(160);--> statement-breakpoint
ALTER TABLE `deployments` ADD `import_source` varchar(24);--> statement-breakpoint
ALTER TABLE `deployments` ADD `catalog_revision` varchar(40);--> statement-breakpoint
ALTER TABLE `deployments` ADD `purpose` varchar(40);--> statement-breakpoint
ALTER TABLE `deployments` ADD `enabled` boolean NOT NULL DEFAULT true;--> statement-breakpoint
CREATE UNIQUE INDEX `deployment_catalog_identity` ON `deployments` (`workspace_id`,`provider_id`,`credential_id`,`catalog_model_id`,`purpose`);--> statement-breakpoint
CREATE TABLE `provider_imports` (
  `id` varchar(36) NOT NULL,
  `workspace_id` varchar(36) NOT NULL,
  `idempotency_key` varchar(100) NOT NULL,
  `request_hash` varchar(64) NOT NULL,
  `status` varchar(20) NOT NULL,
  `provider_id` varchar(36),
  `credential_id` varchar(36),
  `result` json,
  `created_at` timestamp(3) NOT NULL DEFAULT (now()),
  `updated_at` timestamp(3) NOT NULL DEFAULT (now()),
  CONSTRAINT `provider_imports_id` PRIMARY KEY(`id`),
  CONSTRAINT `provider_import_idempotency` UNIQUE(`workspace_id`,`idempotency_key`)
);--> statement-breakpoint
CREATE INDEX `provider_import_workspace_created` ON `provider_imports` (`workspace_id`,`created_at`);--> statement-breakpoint
CREATE TABLE `model_validations` (
  `id` varchar(36) NOT NULL,
  `workspace_id` varchar(36) NOT NULL,
  `deployment_id` varchar(36) NOT NULL,
  `deployment_version` int NOT NULL,
  `credential_id` varchar(36) NOT NULL,
  `operation` varchar(24) NOT NULL,
  `adapter` varchar(40) NOT NULL,
  `route_fingerprint` varchar(64) NOT NULL,
  `status` varchar(20) NOT NULL,
  `error_code` varchar(80),
  `created_at` timestamp(3) NOT NULL DEFAULT (now()),
  CONSTRAINT `model_validations_id` PRIMARY KEY(`id`)
);--> statement-breakpoint
CREATE INDEX `model_validation_current` ON `model_validations` (`workspace_id`,`deployment_id`,`deployment_version`,`operation`,`created_at`);
