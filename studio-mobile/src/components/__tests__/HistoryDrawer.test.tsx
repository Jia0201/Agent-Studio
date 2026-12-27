import {renderToStaticMarkup} from 'react-dom/server';
import {expect, it} from 'vitest';
import {HistoryDrawer} from '../HistoryDrawer';

it.each([true, false])('connects the history button to a labelled native dialog without hover hints (open=%s)', open => {
  const html = renderToStaticMarkup(
    <HistoryDrawer open={open} onOpenChange={() => {}}>
      <p>还没有会话记录</p>
    </HistoryDrawer>
  );
  const dialogId = html.match(/aria-controls="([^"]+)"/)?.[1];
  expect(dialogId).toBeTruthy();
  expect(html).toContain('aria-label="历史会话"');
  expect(html).toContain('aria-haspopup="dialog"');
  expect(html).toContain(`aria-expanded="${open}"`);
  expect(html).toContain(`<dialog id="${dialogId}"`);
  expect(html).toContain(`aria-labelledby="${dialogId}-heading"`);
  expect(html).toContain(`id="${dialogId}-heading">历史会话`);
  expect(html).toContain('aria-label="关闭历史"');
  expect(html).not.toContain('title=');
});
