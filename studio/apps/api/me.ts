import { randomUUID } from 'node:crypto';
import { hash, verify } from '@node-rs/argon2';
import { and, eq } from 'drizzle-orm';
import { fileTypeFromBuffer } from 'file-type';
import sharp from 'sharp';
import { z } from 'zod';
import type { FastifyInstance } from 'fastify';
import type { Redis } from 'ioredis';
import { artifacts, businessSessions, sessions, users, workspaces, type Database } from '../../packages/database/index';
import type { Env } from '../../packages/domain/env';
import type { AssetStore } from '../../packages/domain/assets';
import { AppError, hmac, token } from '../../packages/domain/security';
import { passwordOptions, type Actor } from './auth';

const avatarLimit = 5 * 1024 * 1024;
export const passwordChangeSchema = z.object({
  currentPassword: z.string().min(1).max(128),
  newPassword: z.string().min(12).max(128),
  confirmPassword: z.string().min(12).max(128),
}).strict().refine(v => v.newPassword === v.confirmPassword, { message: '两次新密码不一致', path: ['confirmPassword'] })
  .refine(v => v.newPassword !== v.currentPassword, { message: '新密码不能与当前密码相同', path: ['newPassword'] });

export async function processAvatar(bytes: Buffer, declaredMime: string) {
  if (bytes.length > avatarLimit) throw new AppError(413, '头像不能超过 5MB');
  const type = await fileTypeFromBuffer(bytes);
  if (!type || !['image/png', 'image/jpeg', 'image/webp'].includes(type.mime) || type.mime !== declaredMime) {
    throw new AppError(400, '头像实际类型必须为 PNG、JPEG 或 WebP，并与文件声明一致');
  }
  try {
    // 不保留 metadata；限制解码像素，避免压缩炸弹。
    return await sharp(bytes, { limitInputPixels: 40_000_000, animated: false })
      .rotate().resize(256, 256, { fit: 'cover' }).webp({ quality: 85 }).toBuffer();
  } catch { throw new AppError(400, '头像内容损坏或像素数量超限'); }
}

export async function registerMe(app: FastifyInstance, db: Database, redis: Redis, env: Env, store: AssetStore) {
  const cookie = { path: '/', httpOnly: true, sameSite: 'strict' as const, secure: env.APP_ENV === 'production' };
  const rate = async (actor: Actor, action: string, limit: number) => {
    const key = `${env.REDIS_KEY_PREFIX}:account:${action}:${actor.userId}`;
    const count = await redis.eval("local n=redis.call('INCR',KEYS[1]);if n==1 then redis.call('EXPIRE',KEYS[1],60) end;return n", 1, key);
    if (Number(count) > limit) throw new AppError(429, '请求过于频繁，请稍后重试');
  };
  const profile = async (actor: Actor) => {
    const [user] = await db.select().from(users).where(eq(users.id, actor.userId));
    const [workspace] = await db.select().from(workspaces).where(eq(workspaces.id, actor.workspaceId));
    return {
      id: user.id, displayName: user.displayName ?? '用户 ' + user.phone.slice(-4), phone: user.phone,
      avatar: user.avatarAssetId ? { id: user.avatarAssetId, url: '/api/me/avatar?v=' + user.avatarAssetId } : null,
      role: actor.role, workspace: { id: actor.workspaceId, name: workspace?.name ?? '工作空间' },
    };
  };
  app.get('/api/me', request => profile(request.actor!));
  app.patch('/api/me/profile', async request => {
    const a = request.actor!;
    const body = z.object({ displayName: z.string().trim().min(1).max(120) }).strict().parse(request.body);
    await rate(a, 'profile', 20);
    await db.update(users).set({ displayName: body.displayName, updatedAt: new Date() }).where(eq(users.id, a.userId));
    return profile(a);
  });
  app.get('/api/me/avatar', async (request, reply) => {
    const a = request.actor!;
    const [user] = await db.select().from(users).where(eq(users.id, a.userId));
    if (!user.avatarAssetId) throw new AppError(404, '头像不存在');
    const [asset] = await db.select().from(artifacts).where(and(eq(artifacts.id, user.avatarAssetId), eq(artifacts.accountId, a.userId)));
    if (!asset) throw new AppError(404, '头像不存在');
    const opened = await store.open({ accountId: a.userId, workspaceId: asset.workspaceId }, asset.id);
    reply.type('image/webp').header('Content-Length', opened.size).header('X-Content-Type-Options', 'nosniff');
    return reply.send(opened.body);
  });
  app.post('/api/me/avatar', async request => {
    const a = request.actor!;
    await rate(a, 'avatar', 10);
    const file = await request.file({ limits: { fileSize: avatarLimit, files: 1, fields: 0 } });
    if (!file) throw new AppError(400, '请选择头像文件');
    const chunks: Buffer[] = []; let length = 0;
    for await (const chunk of file.file) {
      length += chunk.length;
      if (length > avatarLimit) throw new AppError(413, '头像不能超过 5MB');
      chunks.push(chunk);
    }
    if (file.file.truncated) throw new AppError(413, '头像不能超过 5MB');
    const bytes = await processAvatar(Buffer.concat(chunks), file.mimetype);
    const session = await db.transaction(async tx => {
      const [user] = await tx.select().from(users).where(eq(users.id, a.userId)).for('update');
      if (user.profileSessionId) {
        const [existing] = await tx.select().from(businessSessions).where(and(eq(businessSessions.id, user.profileSessionId), eq(businessSessions.accountId, a.userId)));
        if (!existing) throw new AppError(409, '资料业务会话需要核对');
        return existing;
      }
      const id = randomUUID();
      await tx.insert(businessSessions).values({ id, accountId: a.userId, workspaceId: a.workspaceId, kind: 'profile' });
      await tx.update(users).set({ profileSessionId: id }).where(eq(users.id, a.userId));
      return { id, workspaceId: a.workspaceId };
    });
    const owner = { accountId: a.userId, workspaceId: session.workspaceId, sessionId: session.id };
    const record = await store.prepare(owner, 'image/webp', 'webp', 'avatar.webp', 'avatars');
    // 先完成存储校验，最后才切换引用。失败记录保留供受控核对，不覆盖旧头像。
    const ready = await store.put(owner, bytes, 'image/webp', 'avatar.webp', record.id);
    await db.update(users).set({ avatarAssetId: ready.id, updatedAt: new Date() }).where(eq(users.id, a.userId));
    return profile(a);
  });
  app.delete('/api/me/avatar', async request => {
    const a = request.actor!;
    await rate(a, 'avatar', 10);
    // 取消资料引用；旧私有资产不擅自物理删除，仍由已有受控资产删除与核对流程管理。
    await db.update(users).set({ avatarAssetId: null, updatedAt: new Date() }).where(eq(users.id, a.userId));
    return profile(a);
  });
  app.post('/api/me/password', async (request, reply) => {
    const a = request.actor!;
    await rate(a, 'password', 5);
    const body = passwordChangeSchema.parse(request.body);
    const [user] = await db.select().from(users).where(eq(users.id, a.userId));
    if (!await verify(user.passwordHash, body.currentPassword)) throw new AppError(400, '当前密码不正确');
    const passwordHash = await hash(body.newPassword, passwordOptions), next = token(), now = new Date();
    await db.transaction(async tx => {
      const [current] = await tx.select().from(users).where(eq(users.id, a.userId)).for('update');
      if (current.passwordHash !== user.passwordHash) throw new AppError(409, '密码已被其他操作修改，请重新登录');
      const [session] = await tx.select().from(sessions).where(and(eq(sessions.id, a.sessionId), eq(sessions.revoked, false))).for('update');
      if (!session || session.expiresAt <= now) throw new AppError(401, '登录会话已失效');
      await tx.update(users).set({ passwordHash, passwordChangedAt: now, updatedAt: now }).where(eq(users.id, a.userId));
      await tx.update(sessions).set({ revoked: true }).where(eq(sessions.userId, a.userId));
      await tx.insert(sessions).values({ id: randomUUID(), tokenHash: hmac(env.SESSION_TOKEN_PEPPER, next), userId: a.userId,
        workspaceId: a.workspaceId, lastSeenAt: now, expiresAt: new Date(Date.now() + 86400000) });
    });
    reply.setCookie('studio_session', next, { ...cookie, maxAge: 86400 });
    return { ok: true, message: '密码已更新，其他设备已退出登录' };
  });
}
