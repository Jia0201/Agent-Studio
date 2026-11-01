import { Component, createRef, memo } from 'react';
import Markdown, { defaultUrlTransform, type Components } from 'react-markdown';
import remarkGfm from 'remark-gfm';
import remarkBreaks from 'remark-breaks';
import './markdown.css';

// 只允许明确的网页链接和页内锚点，模型图片不发起网络请求。
export function safeMarkdownUrl(url: string, key: string): string | undefined {
  if (key !== 'href' || Array.from(url).some(char => char.charCodeAt(0) <= 32 || char.charCodeAt(0) === 127)) return undefined;
  const safe = defaultUrlTransform(url);
  return /^(https?:\/\/|#[\w-])/i.test(safe) ? safe : undefined;
}
const components: Components = {
  a: ({ href, children }) => href ? <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> : <span>{children}</span>,
  img: ({ alt }) => <span className="markdown-image-note">[图片：{alt || '请通过会话资产查看'}]</span>,
  table: ({ children }) => <div className="markdown-table"><table>{children}</table></div>,
};
const plugins = [remarkGfm, remarkBreaks];
type SelectionSnapshot = { anchor: number; focus: number } | null;

class MarkdownContent extends Component<{ text: string }> {
  private root = createRef<HTMLDivElement>();

  // React 更新文本节点前保存用户选区；追加 Token 后浏览器不会丢掉已有选择。
  getSnapshotBeforeUpdate(): SelectionSnapshot {
    const root = this.root.current, selection = root?.ownerDocument.getSelection();
    if (!root || !selection || selection.isCollapsed || !root.contains(selection.anchorNode) || !root.contains(selection.focusNode)) return null;
    const offset = (node: Node, end: number) => {
      const range = root.ownerDocument.createRange();
      range.selectNodeContents(root); range.setEnd(node, end);
      return range.toString().length;
    };
    return { anchor: offset(selection.anchorNode!, selection.anchorOffset), focus: offset(selection.focusNode!, selection.focusOffset) };
  }

  componentDidUpdate(_previous: Readonly<{ text: string }>, _state: unknown, snapshot: SelectionSnapshot) {
    const root = this.root.current;
    if (!root || !snapshot) return;
    const point = (offset: number): [Node, number] => {
      const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_TEXT);
      let node: Node | null;
      while ((node = walker.nextNode())) {
        const length = node.textContent?.length ?? 0;
        if (offset <= length) return [node, offset];
        offset -= length;
      }
      return [root, root.childNodes.length];
    };
    const [anchor, anchorOffset] = point(snapshot.anchor), [focus, focusOffset] = point(snapshot.focus);
    root.ownerDocument.getSelection()?.setBaseAndExtent(anchor, anchorOffset, focus, focusOffset);
  }

  render() {
    // 不启用原始 HTML 解析；HTML 作为文本显示，复制和导出保留原文。
    return <div ref={this.root} className="message-text markdown-message"><Markdown remarkPlugins={plugins} urlTransform={safeMarkdownUrl} components={components}>{this.props.text}</Markdown></div>;
  }
}
export const MarkdownMessage = memo(MarkdownContent);
