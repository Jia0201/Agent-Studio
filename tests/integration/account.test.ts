import { afterAll, beforeAll, describe, expect, test, vi } from 'vitest';
import { randomUUID } from 'node:crypto';
import { and, eq } from 'drizzle-orm';
import type { FastifyInstance } from 'fastify';
import sharp from 'sharp';
import { createApp } from '../../apps/api/server';
import { initializeAdmin } from '../../apps/api/auth';
import { loadEnvironment, testPassword, testPhone } from '../../scripts/cli';
import { artifacts, migrateDatabase, sessions, users } from '../../packages/database/index';
import { AssetStore } from '../../packages/domain/assets';
import { MinioStorage } from '../../packages/domain/storage';
import { AppError, normalizePhone } from '../../packages/domain/security';

class Client {
  cookies: Record<string, string> = {};
  constructor(private app: FastifyInstance, private origin: string) {}
  async request(method: 'GET' | 'POST' | 'PATCH' | 'DELETE', url: string, payload?: unknown, contentType?: string) {
    const response = await this.app.inject({ method, url, payload: payload as Buffer | Record<string, unknown> | undefined,
      headers: { origin: this.origin, 'x-studio-request': '1', cookie: Object.entries(this.cookies).map(([k, v]) => k + '=' + v).join('; '),
        ...(contentType ? { 'content-type': contentType } : {}) } });
    for (const cookie of response.cookies) this.cookies[cookie.name] = cookie.value;
    return response;
  }
  async login(phone: string, password: string) {
    const challenge = (await this.request('GET', '/api/auth/captcha')).json();
    expect((await this.request('POST', '/api/auth/login/password', { phone, password, challengeId: challenge.challengeId, captcha: 'T3ST' })).statusCode).toBe(200);
  }
  async upload(bytes: Buffer, mime = 'image/png') {
    const boundary = 'studio-avatar-' + randomUUID();
    return this.request('POST', '/api/me/avatar', Buffer.concat([
      Buffer.from('--' + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="avatar.png"\r\nContent-Type: ' + mime + '\r\n\r\n'),
      bytes, Buffer.from('\r\n--' + boundary + '--\r\n'),
    ]), 'multipart/form-data; boundary=' + boundary);
  }
}

describe('账户真实MySQL / Redis / MinIO接口', () => {
  const env = loadEnvironment(true), phone = testPhone(), password = testPassword(), otherPhone = testPhone(), otherPassword = testPassword();
  let system: Awaited<ReturnType<typeof createApp>>, a: Client, b: Client, second: Client;
  let account: { userId: string; workspaceId: string }, store: AssetStore;
  const createdAssets: string[] = [];
  beforeAll(async () => {
    await migrateDatabase(env); system = await createApp(env);
    account = await initializeAdmin(system.db, phone, password, '账户测试 ' + randomUUID());
    await initializeAdmin(system.db, otherPhone, otherPassword, '账户隔离 ' + randomUUID());
    a = new Client(system.app, env.WEB_ORIGIN); b = new Client(system.app, env.WEB_ORIGIN); second = new Client(system.app, env.WEB_ORIGIN);
    await a.login(phone, password); await second.login(phone, password); await b.login(otherPhone, otherPassword);
    store = new AssetStore(system.db, env);
  });
  afterAll(async () => {
    // 只清理此文件明确创建的对象；不扫描或删除其他测试账号数据。
    if (store) {
      for (const id of createdAssets) await store.delete({ accountId: account.userId, workspaceId: account.workspaceId }, id);
      store.storage.close();
    }
    await system?.app.close();
  });
  test('资料可修改、手机号只读且未登录拒绝', async () => {
    expect((await system.app.inject({ url: '/api/me' })).statusCode).toBe(401);
    const before = await a.request('GET', '/api/me');
    expect(before.json()).toMatchObject({ id: account.userId, phone: normalizePhone(phone), role: 'admin', avatar: null, workspace: { id: account.workspaceId } });
    expect(before.body).not.toContain('passwordHash');
    expect((await a.request('PATCH', '/api/me/profile', { displayName: '账户测试名称' })).json().displayName).toBe('账户测试名称');
    expect((await a.request('PATCH', '/api/me/profile', { phone: otherPhone })).statusCode).toBe(400);
    expect((await a.request('GET', '/api/me')).json().phone).toBe(normalizePhone(phone));
  });
  test('真实头像存储、私有读取、替换失败保旧、删除恢复文字头像', async () => {
    const bytes = await sharp({ create: { width: 400, height: 200, channels: 3, background: '#ddd' } }).png().toBuffer();
    const first = await a.upload(bytes);
    expect(first.statusCode).toBe(200);
    const avatar = first.json().avatar; createdAssets.push(avatar.id);
    const [row] = await system.db.select().from(artifacts).where(eq(artifacts.id, avatar.id));
    expect(row.status).toBe('ready'); expect(row.category).toBe('avatars'); expect(row.bucket).toBe('studio');
    expect(row.objectKey).toBe('test/accounts/' + account.userId + '/sessions/' + row.sessionId + '/' + row.storageDate!.replaceAll('-', '/') + '/avatars/' + avatar.id + '.webp');
    const read = await a.request('GET', avatar.url);
    expect(read.statusCode).toBe(200);
    expect(await sharp(read.rawPayload).metadata()).toMatchObject({ width: 256, height: 256, format: 'webp' });
    expect((await b.request('GET', '/api/artifacts/' + avatar.id)).statusCode).toBe(404);
    expect((await b.request('GET', avatar.url)).statusCode).toBe(404);
    expect((await b.request('DELETE', '/api/artifacts/' + avatar.id)).statusCode).toBe(404);
    expect((await b.request('GET', '/api/asset-sessions/' + row.sessionId + '/assets')).statusCode).toBe(404);
    expect((await a.upload(bytes, 'image/jpeg')).statusCode).toBe(400);
    expect((await a.upload(Buffer.alloc(5 * 1024 * 1024 + 1))).statusCode).toBe(413);
    expect((await a.request('GET', '/api/me')).json().avatar.id).toBe(avatar.id);
    const failure = vi.spyOn(MinioStorage.prototype, 'put').mockRejectedValueOnce(new AppError(503, '测试模拟 MinIO 断连'));
    try { expect((await a.upload(bytes)).statusCode).toBe(503); } finally { failure.mockRestore(); }
    expect((await a.request('GET', '/api/me')).json().avatar.id).toBe(avatar.id);
    const failed = await system.db.select().from(artifacts).where(and(eq(artifacts.accountId, account.userId), eq(artifacts.status, 'upload_failed')));
    expect(failed).toHaveLength(1); createdAssets.push(failed[0].id);
    const next = await a.upload(bytes); expect(next.statusCode).toBe(200); createdAssets.push(next.json().avatar.id);
    expect(next.json().avatar.id).not.toBe(avatar.id);
    const [newAsset] = await system.db.select().from(artifacts).where(eq(artifacts.id, next.json().avatar.id));
    expect(newAsset.sessionId).toBe(row.sessionId);
    expect((await a.request('DELETE', '/api/me/avatar')).json().avatar).toBeNull();
    expect((await a.request('GET', '/api/me/avatar')).statusCode).toBe(404);
  });
  test('旧密码错误不退出、成功轮换当前token并撤销其他会话、logout真实撤销', async () => {
    const newPassword = testPassword(), oldToken = a.cookies.studio_session;
    expect((await a.request('POST', '/api/me/password', { currentPassword: 'incorrect-password', newPassword, confirmPassword: newPassword })).statusCode).toBe(400);
    expect((await a.request('GET', '/api/me')).statusCode).toBe(200);
    expect((await a.request('POST', '/api/me/password', { currentPassword: password, newPassword: 'short', confirmPassword: 'short' })).statusCode).toBe(400);
    expect((await a.request('POST', '/api/me/password', { currentPassword: password, newPassword, confirmPassword: newPassword })).statusCode).toBe(200);
    expect(a.cookies.studio_session).not.toBe(oldToken);
    expect((await a.request('GET', '/api/me')).statusCode).toBe(200);
    expect((await second.request('GET', '/api/me')).statusCode).toBe(401);
    const active = await system.db.select().from(sessions).where(and(eq(sessions.userId, account.userId), eq(sessions.revoked, false)));
    expect(active).toHaveLength(1);
    const [user] = await system.db.select().from(users).where(eq(users.id, account.userId));
    expect(user.passwordChangedAt).not.toBeNull(); expect(user.passwordHash).toContain('$argon2id$');
    expect((await a.request('POST', '/api/auth/logout')).statusCode).toBe(200);
    expect((await a.request('GET', '/api/me')).statusCode).toBe(401);
  });
});
