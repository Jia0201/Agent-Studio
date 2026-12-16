import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { parameterDefinitionSchema, type ParameterSettings } from '@agent-studio/contracts/legacy';
import { ParameterControls } from '@/features/playground/ParameterControls';

const definitions = [
  parameterDefinitionSchema.parse({ key: 'temperature', label: '温度', support: 'supported', type: 'number', min: 0, max: 2, step: .1, definitionVersion: 1 }),
  parameterDefinitionSchema.parse({ key: 'thinking_mode', label: '思考模式', support: 'supported', type: 'enum', options: ['enabled', 'disabled'], definitionVersion: 1 }),
];
const render = (defaultMode?: 'inherit' | 'custom', value: ParameterSettings = {}) => {
  const change = vi.fn();
  const html = renderToStaticMarkup(createElement(ParameterControls, { definitions, personal: {}, value, defaultMode, change, onSave: vi.fn() }));
  return { html, change };
};

describe('成员参数自定义编辑初态', () => {
  it('默认自定义可直接编辑，但空数值不伪造 0，枚举不伪选第一项，也不自动改写草稿', () => {
    const { html, change } = render('custom');
    expect(html.match(/>自定义<\/span>/g)).toHaveLength(2);
    expect(html).toMatch(/aria-label="温度数值"[^>]*value=""/);
    expect(html).toContain('选择值');
    expect(html).not.toContain('未填写的自定义项');
    expect(change).not.toHaveBeenCalled();
  });
  it('旧来源统一显示默认且不会被改写，已保存的合法 0 保留', () => {
    const inherited = render('custom', { temperature: { mode: 'inherit' }, thinking_mode: { mode: 'provider-default' } }).html;
    expect(inherited.match(/>默认<\/span>/g)).toHaveLength(2);
    expect(inherited).not.toContain('>厂商默认</span>');
    expect(render('custom', { temperature: { mode: 'custom', value: 0 } }).html).toMatch(/aria-label="温度数值"[^>]*value="0"/);
  });
  it('其他参数面板仍显示默认', () => {
    expect(render().html.match(/>默认<\/span>/g)).toHaveLength(2);
  });
});
