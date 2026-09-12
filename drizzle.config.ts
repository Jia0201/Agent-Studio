import { defineConfig } from 'drizzle-kit';
export default defineConfig({ dialect: 'mysql', schema: './packages/database/schema.ts', out: './packages/database/migrations' });
