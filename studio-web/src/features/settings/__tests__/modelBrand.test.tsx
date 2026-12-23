import { describe, expect, it } from 'vitest';
import { modelBrand } from '../modelBrand';

describe('模型管理卡片图标', () => {
  it.each([
    'qwen', 'deepseek', 'glm', 'xiaomi', 'openai',
    'google', 'anthropic', 'kimi', 'minimax', 'doubao',
  ])('从 %s 导入的模型优先使用接入厂商，即使用户改名或厂商托管其他模型', (catalogProviderId) => {
    expect(modelBrand({
      catalogProviderId,
      name: 'Claude 测试',
      config: { model: 'deepseek-v4-pro' },
    })).toBe(catalogProviderId);
  });

  it.each([
    ['通义千问', 'qwen'],
    ['千文', 'qwen'],
    ['  QwEn3.6-Flash  ', 'qwen'],
    ['DeepSeek-V4', 'deepseek'],
    ['智谱', 'glm'],
    ['小米 MiMo', 'xiaomi'],
    ['GPT-4.1-mini', 'openai'],
    ['Gemini 3', 'google'],
    ['claude-sonnet', 'anthropic'],
    ['月之暗面', 'kimi'],
    ['MiniMax-M3', 'minimax'],
    ['豆包', 'doubao'],
  ])('手动添加的名称「%s」匹配 %s', (name, expected) => {
    expect(modelBrand({ name, config: { model: 'custom' } })).toBe(expected);
  });

  it('手动添加时优先匹配显示名称，名称无法识别时改用模型 ID', () => {
    const config = { model: 'deepseek-flash' };
    expect(modelBrand({ catalogProviderId: null, name: '通义千问', config })).toBe('qwen');
    expect(modelBrand({ catalogProviderId: null, name: '客服助手', config })).toBe('deepseek');
  });

  it.each([
    ['自建模型', 'internal-v1'],
    ['skimming', 'notgpt'],
    ['myqwenish', 'geminized'],
    ['', ''],
  ])('名称「%s」和模型 ID「%s」无有效匹配时显示默认图标', (name, model) => {
    expect(modelBrand({ name, config: { model } })).toBe('generic');
  });

  it('厂商标识不能指向任意文件或外部图标', () => {
    for (const catalogProviderId of ['../../custom.svg', 'https://example.invalid/logo.svg', 'constructor', '__proto__']) {
      expect(modelBrand({ catalogProviderId, name: '内部模型', config: { model: 'internal' } })).toBe('generic');
    }
  });
});
