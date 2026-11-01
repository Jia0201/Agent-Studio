import { describe, expect, test } from 'vitest';
import sharp from 'sharp';
import { passwordChangeSchema, processAvatar } from '../../apps/api/me';

describe('账户输入和头像安全', () => {
  test('新密码必须确认、12–128位且不能复用旧密码', () => {
    expect(passwordChangeSchema.safeParse({ currentPassword: 'original-password', newPassword: 'replacement-password', confirmPassword: 'replacement-password' }).success).toBe(true);
    for (const newPassword of ['short', 'x'.repeat(129), 'original-password']) {
      expect(passwordChangeSchema.safeParse({ currentPassword: 'original-password', newPassword, confirmPassword: newPassword }).success).toBe(false);
    }
    expect(passwordChangeSchema.safeParse({ currentPassword: 'original-password', newPassword: 'replacement-password', confirmPassword: 'different-password' }).success).toBe(false);
  });
  test('头像解码裁剪256WebP并清除元数据', async () => {
    const input = await sharp({ create: { width: 500, height: 200, channels: 3, background: '#bbb' } }).withMetadata({ orientation: 6 }).jpeg().toBuffer();
    const result = await processAvatar(input, 'image/jpeg'), metadata = await sharp(result).metadata();
    expect(metadata).toMatchObject({ format: 'webp', width: 256, height: 256 });
    expect(metadata.exif).toBeUndefined(); expect(metadata.orientation).toBeUndefined();
  });
  test('拒绝伪造MIME、脚本及超大文件', async () => {
    const png = await sharp({ create: { width: 4, height: 4, channels: 3, background: '#fff' } }).png().toBuffer();
    await expect(processAvatar(png, 'image/jpeg')).rejects.toThrow('实际类型');
    await expect(processAvatar(Buffer.from('<svg onload="alert(1)"/>'), 'image/png')).rejects.toThrow('实际类型');
    await expect(processAvatar(Buffer.alloc(5 * 1024 * 1024 + 1), 'image/png')).rejects.toThrow('5MB');
  });
});
