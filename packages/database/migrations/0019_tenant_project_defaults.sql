ALTER TABLE `tenants` ADD `system_key` varchar(32);--> statement-breakpoint
ALTER TABLE `tenants` ADD `default_workspace_id` varchar(36);--> statement-breakpoint
ALTER TABLE `tenants` ADD CONSTRAINT `tenant_system_key` UNIQUE(`system_key`);