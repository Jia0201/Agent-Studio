import type { Snapshot } from '../../packages/contracts/index';
import { operations, parametersSchema } from '../../packages/contracts/index';
import { png, wav } from './media';
export function snapshot(overrides: Partial<Snapshot> = {}): Snapshot {
  return { operation: 'chat', deploymentId: '10000000-0000-4000-8000-000000000001', deploymentVersion: 1,
    providerId: '10000000-0000-4000-8000-000000000002', credentialId: '10000000-0000-4000-8000-000000000003',
    protocol: 'mock', baseUrl: 'http://127.0.0.1:4319/v1', model: 'mock-text',
    capabilities: { operations: [...operations], vision: true, parameters: Object.keys(parametersSchema.shape) as (keyof Snapshot['parameters'])[], cancel: false },
    parameters: {}, messages: [{ role: 'user', content: '协议你好' }], input: '协议你好', attachments: [], ...overrides };
}
export async function loadAsset(id: string) { return id === 'audio' ? { bytes: wav, mime: 'audio/wav', name: '测试音频.wav' } : { bytes: png, mime: 'image/png', name: '测试图片.png' }; }
