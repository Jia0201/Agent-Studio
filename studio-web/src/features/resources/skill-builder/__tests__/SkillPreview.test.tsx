// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { SkillDocument } from '@agent-studio/contracts/skill-workspace';
import { textFile } from '../../lib/skillFiles';
import { SkillPreview } from '../SkillPreview';

const original: SkillDocument = {
  name: '订单说明',
  description: '订单规则',
  files: [textFile('examples/example.json', '{}'), textFile('SKILL.md', '校验\n查询\n总结')],
};

describe('SkillPreview', () => {
  let root: Root;
  let host: HTMLDivElement;

  beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
  });

  afterEach(() => {
    act(() => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  });

  function filePicker() {
    return host.querySelector<HTMLButtonElement>('button[aria-label="预览文件"]')!;
  }

  async function choose(label: string) {
    await act(async () => filePicker().click());
    const options = document.querySelectorAll<HTMLButtonElement>('[role="option"]');
    await act(async () => [...options].find(item => item.textContent === label)!.click());
    expect(filePicker().textContent).toBe(label);
  }

  it('opens SKILL.md first, lets users inspect other files and renders model input as text', async () => {
    const file = textFile('example.html', '<img src="x">');
    act(() => root.render(<SkillPreview document={{ ...original, files: [...original.files, file] }} />));
    expect(filePicker().textContent).toBe('SKILL.md');
    expect(host.querySelector('pre')?.textContent).toContain('校验');
    await choose('example.html');
    expect(host.querySelector('pre')?.textContent).toBe('<img src="x">');
    expect(host.querySelector('img')).toBeNull();
  });

  it('compares metadata, aligns changed lines, and allows reading the final file', async () => {
    const candidate: SkillDocument = {
      ...original, name: '订单核对', description: '核对订单',
      files: [original.files[0], textFile('SKILL.md', '校验\n核对\n总结'), textFile('scripts/main.py', 'pass')],
    };
    act(() => root.render(<SkillPreview document={candidate} baseline={original} />));
    expect(filePicker().textContent).toBe('修改 · SKILL.md');
    expect(host.querySelector('dl')?.textContent).not.toContain('scripts/main.py');
    expect(host.querySelector('dl del')?.textContent).toBe('订单说明');
    expect(host.querySelector('dl ins')?.textContent).toBe('订单核对');
    expect(host.querySelector('pre del')?.textContent).toBe('查询');
    expect(host.querySelector('pre ins')?.textContent).toBe('核对');
    expect(host.querySelectorAll('pre ins')).toHaveLength(1);
    const result = [...host.querySelectorAll('button')].find(button => button.textContent === '结果')!;
    act(() => result.click());
    expect(host.querySelector('pre')?.textContent).toBe('校验\n核对\n总结');
    await choose('新增 · scripts/main.py');
    expect(host.querySelector('pre')?.textContent).toBe('pass');
  });

  it('retains removed files for review and never renders binary or undecodable bytes', async () => {
    const candidate: SkillDocument = {
      ...original, files: [original.files[1], { path: 'logo.png', contentBase64: 'YWJj' },
        { path: 'bad.txt', contentBase64: '/w==' }],
    };
    act(() => root.render(<SkillPreview document={candidate} baseline={original} />));
    await choose('删除 · examples/example.json');
    expect(host.querySelector('pre')?.textContent).toBe('{}');
    for (const file of ['logo.png', 'bad.txt']) {
      await choose('新增 · ' + file);
      expect(host.textContent).toContain('无法以文本预览');
      expect(host.querySelector('pre')).toBeNull();
      expect(host.textContent).not.toContain('YWJj');
    }
  });

  it('limits rendering for large text changes and keeps both versions available', () => {
    const candidate = { ...original, files: [textFile('SKILL.md', '内容\n'.repeat(50_000))] };
    act(() => root.render(<SkillPreview document={candidate} baseline={original} />));
    expect(host.textContent).toContain('逐行对比');
    expect(host.querySelectorAll('pre span').length).toBeLessThan(2000);
    const before = [...host.querySelectorAll('button')].find(button => button.textContent === '原文')!;
    act(() => before.click());
    expect(host.querySelector('pre')?.textContent).toBe('校验\n查询\n总结');
  });
});
