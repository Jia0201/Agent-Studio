ALTER TABLE `artifacts` ADD `logical_key` varchar(64);--> statement-breakpoint
ALTER TABLE `artifacts` ADD CONSTRAINT `asset_logical_key` UNIQUE(`logical_key`);