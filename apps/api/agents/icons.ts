import { randomUUID } from 'node:crypto';
import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import type { Redis } from 'ioredis';
import { businessSessions, type Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import type { AssetStore } from '../../../packages/domain/assets';
import { AppError } from '../../../packages/domain/security';
import { processAvatar } from '../me';

export function registerAgentIcons(app: FastifyInstance, db: Database, redis: Redis, env: Env, store: AssetStore) {
  app.post('/api/agent-icons', async request => {
    const actor = request.actor!;
    const count = await redis.eval("local n=redis.call('INCR',KEYS[1]);if n==1 then redis.call('EXPIRE',KEYS[1],60) end;return n", 1, `${env.REDIS_KEY_PREFIX}:agent-icons:${actor.userId}`);
    if (Number(count) > 10) throw new AppError(429, '上传过于频繁，请稍后重试');
    const file = await request.file({ limits: { fileSize: 5 * 1024 * 1024, files: 1, fields: 0 } });
    if (!file) throw new AppError(400, '请选择图标文件');
    const bytes = await processAvatar(await file.toBuffer(), file.mimetype);
    if (file.file.truncated) throw new AppError(413, '图标不能超过 5MB');
    const sessionId = randomUUID();
    await db.insert(businessSessions).values({ id: sessionId, workspaceId: actor.workspaceId, accountId: actor.userId, kind: 'profile' });
    const owner = { accountId: actor.userId, workspaceId: actor.workspaceId, sessionId };
    const record = await store.prepare(owner, 'image/webp', 'webp', 'agent-icon.webp', 'avatars');
    const ready = await store.put(owner, bytes, 'image/webp', 'agent-icon.webp', record.id);
    return { kind: 'upload', assetId: ready.id };
  });
  app.get('/api/agent-icons/:id', async (request, reply) => {
    const { id } = z.object({ id: z.uuid() }).parse(request.params), actor = request.actor!;
    const opened = await store.open({ accountId: actor.userId, workspaceId: actor.workspaceId }, id);
    if (opened.row.mime !== 'image/webp') throw new AppError(404, '图标不存在');
    return reply.type('image/webp').header('X-Content-Type-Options', 'nosniff').send(opened.body);
  });
}
