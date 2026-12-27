// @vitest-environment jsdom
import {act} from 'react';
import {createRoot} from 'react-dom/client';
import {EditorView} from '@codemirror/view';
import {undo} from '@codemirror/commands';
import {expect, it, vi} from 'vitest';
import {CodeEditor} from '../CodeEditor';

it('keeps the Skill editor viewport and clears discarded document changes from undo', () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const host = document.createElement('div');
  const root = createRoot(host);
  const saved = '# 示例\n' + '测试步骤\n'.repeat(80);
  const change = vi.fn();
  const render = (value:string, readOnly:boolean) => {
    act(()=>root.render(<CodeEditor path="SKILL.md" value={value} readOnly={readOnly}
      resetHistoryOnReplace onChange={change}/>));
  };
  try {
    render(saved, true);
    const editor = () => EditorView.findFromDOM(host.querySelector('.cm-content')!)!;
    const view = editor();
    view.scrollDOM.scrollTop = 382;
    render(saved, false);
    expect(editor()).toBe(view);
    expect(view.scrollDOM.scrollTop).toBe(382);
    act(()=>view.dispatch({changes:{from:0, insert:'临时内容'}}));
    expect(change).toHaveBeenCalledWith('临时内容'+saved);
    render('临时内容'+saved, false);
    render(saved, true);
    expect(editor()).toBe(view);
    expect(view.scrollDOM.scrollTop).toBe(382);
    render(saved, false);
    expect(undo(view)).toBe(false);
    expect(view.state.doc.toString()).toBe(saved);
    expect(change).toHaveBeenCalledTimes(1);
  } finally {
    act(()=>root.unmount());
    vi.unstubAllGlobals();
  }
});
