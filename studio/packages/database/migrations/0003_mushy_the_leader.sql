CREATE TABLE `business_sessions` (
	`id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`account_id` varchar(36) NOT NULL,
	`kind` varchar(16) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `business_sessions_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
ALTER TABLE `artifacts` ADD `account_id` varchar(36);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `session_id` varchar(36);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `run_id` varchar(36);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `environment` varchar(8);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `bucket` varchar(63);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `object_key` varchar(512);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `storage_date` varchar(10);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `category` varchar(20);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `checksum_algorithm` varchar(16) DEFAULT 'sha256' NOT NULL;--> statement-breakpoint
ALTER TABLE `artifacts` ADD `etag` varchar(160);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `source` varchar(20);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `parent_asset_id` varchar(36);--> statement-breakpoint
ALTER TABLE `artifacts` ADD `storage_backend` varchar(16) DEFAULT 'legacy_local' NOT NULL;--> statement-breakpoint
ALTER TABLE `artifacts` ADD `updated_at` timestamp(3) DEFAULT (now()) NOT NULL;--> statement-breakpoint
ALTER TABLE `artifacts` ADD `deleted_at` timestamp(3);--> statement-breakpoint
ALTER TABLE `artifacts` ADD CONSTRAINT `asset_object_key` UNIQUE(`bucket`,`object_key`);--> statement-breakpoint
CREATE INDEX `business_session_owner` ON `business_sessions` (`account_id`,`workspace_id`);--> statement-breakpoint
CREATE INDEX `asset_owner_session_date` ON `artifacts` (`account_id`,`session_id`,`storage_date`);--> statement-breakpoint
CREATE INDEX `asset_attempt` ON `artifacts` (`attempt_id`);
