ALTER TABLE `attempts` MODIFY COLUMN `text` mediumtext NOT NULL;--> statement-breakpoint
ALTER TABLE `experiments` ADD `frozen` json;--> statement-breakpoint
CREATE INDEX `attempt_run` ON `attempts` (`run_id`);--> statement-breakpoint
CREATE INDEX `attempt_recovery` ON `attempts` (`status`,`lease_until`);