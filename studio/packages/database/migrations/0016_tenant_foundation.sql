CREATE TABLE `platform_role_grants` (
	`id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`role` varchar(24) NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`granted_by_user_id` varchar(36),
	`reason` varchar(240) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `platform_role_grants_id` PRIMARY KEY(`id`),
	CONSTRAINT `platform_role_user` UNIQUE(`user_id`,`role`)
);
--> statement-breakpoint
CREATE TABLE `tenant_audit_events` (
	`id` varchar(36) NOT NULL,
	`tenant_id` varchar(36),
	`user_id` varchar(36) NOT NULL,
	`action` varchar(80) NOT NULL,
	`target_id` varchar(36) NOT NULL,
	`detail` json NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `tenant_audit_events_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
CREATE TABLE `tenant_memberships` (
	`id` varchar(36) NOT NULL,
	`tenant_id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`role` varchar(12) NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `tenant_memberships_id` PRIMARY KEY(`id`),
	CONSTRAINT `tenant_member_unique` UNIQUE(`tenant_id`,`user_id`)
);
--> statement-breakpoint
CREATE TABLE `tenant_provisioning_keys` (
	`id` varchar(36) NOT NULL,
	`user_id` varchar(36) NOT NULL,
	`idempotency_key` varchar(120) NOT NULL,
	`request_hash` varchar(64) NOT NULL,
	`tenant_id` varchar(36) NOT NULL,
	`workspace_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `tenant_provisioning_keys_id` PRIMARY KEY(`id`),
	CONSTRAINT `tenant_provisioning_idempotency` UNIQUE(`user_id`,`idempotency_key`)
);
--> statement-breakpoint
CREATE TABLE `tenants` (
	`id` varchar(36) NOT NULL,
	`name` varchar(120) NOT NULL,
	`enabled` boolean NOT NULL DEFAULT true,
	`revision` int NOT NULL DEFAULT 1,
	`created_by_user_id` varchar(36) NOT NULL,
	`created_at` timestamp(3) NOT NULL DEFAULT (now()),
	`updated_at` timestamp(3) NOT NULL DEFAULT (now()),
	CONSTRAINT `tenants_id` PRIMARY KEY(`id`)
);
--> statement-breakpoint
ALTER TABLE `workspaces` ADD `tenant_id` varchar(36);--> statement-breakpoint
CREATE INDEX `tenant_audit_scope_created` ON `tenant_audit_events` (`tenant_id`,`created_at`);--> statement-breakpoint
CREATE INDEX `tenant_member_user` ON `tenant_memberships` (`user_id`,`enabled`);--> statement-breakpoint
CREATE INDEX `workspace_tenant` ON `workspaces` (`tenant_id`);