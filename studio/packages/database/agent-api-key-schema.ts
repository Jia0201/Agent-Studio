import { index, json, mysqlTable, timestamp, varchar } from 'drizzle-orm/mysql-core';

export const agentApiKeys = mysqlTable('agent_api_keys', {
  id: varchar('id', { length: 36 }).primaryKey(),
  workspaceId: varchar('workspace_id', { length: 36 }).notNull(),
  ownerUserId: varchar('owner_user_id', { length: 36 }).notNull(),
  name: varchar('name', { length: 80 }).notNull(),
  secretHash: varchar('secret_hash', { length: 64 }).notNull(),
  mask: varchar('mask', { length: 32 }).notNull(),
  applicationIds: json('application_ids').$type<string[]>().notNull(),
  expiresAt: timestamp('expires_at', { fsp: 3 }).notNull(),
  revokedAt: timestamp('revoked_at', { fsp: 3 }),
  lastUsedAt: timestamp('last_used_at', { fsp: 3 }),
  createdAt: timestamp('created_at', { fsp: 3 }).defaultNow().notNull(),
}, table => [index('agent_api_keys_owner').on(table.workspaceId, table.ownerUserId, table.createdAt)]);
