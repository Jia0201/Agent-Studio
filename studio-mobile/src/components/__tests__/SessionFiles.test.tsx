import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import { ChannelFileNotice, ChannelFilePicker, OutgoingMessage } from '../SessionFiles';

const draft = {
  enabled: true, accessFailed: false, prepare() {}, generate() {}, scriptFiles: true, reading: false, payload: {},
  files: [new File(['photo'], 'photo.jpg')], clear() {}, async replace() {},
};

it('keeps only removable files above the composer, with upload limits on the picker', () => {
  const notice = renderToStaticMarkup(<ChannelFileNotice draft={draft} disabled={false}/>);
  expect(notice).toContain('移除附件 photo.jpg');
  expect(notice).not.toMatch(/本轮授权|闲置|当前模型|沙箱|MiB/);
  expect(renderToStaticMarkup(<ChannelFileNotice draft={{...draft, files: []}} disabled={false}/>)).toBe('');
  expect(renderToStaticMarkup(<ChannelFilePicker draft={draft} disabled={false}/>)).toContain('1 MiB');
});

it('offers file generation only as an explicit, removable choice for this turn', () => {
  const bare = {...draft, files: []};
  expect(renderToStaticMarkup(<ChannelFilePicker draft={bare} disabled={false}/>)).toContain('本轮生成文件');
  expect(renderToStaticMarkup(<ChannelFilePicker draft={{...bare, accessFailed:true}} disabled={false}/>))
    .toContain('重新加载文件选项');
  const selected = {...bare, payload: {fileAccess:true as const}};
  expect(renderToStaticMarkup(<ChannelFileNotice draft={selected} disabled={false}/>)).toContain('取消本轮生成文件');
});

it('shows the outgoing text and file as siblings immediately, with no premature download action', () => {
  const markup = renderToStaticMarkup(<OutgoingMessage input="你好" files={draft.files}/>);
  expect(markup).toContain('<div class="user-message">你好</div><div class="channel-files sent-files"');
  expect(markup).toContain('photo.jpg');
  expect(markup).not.toMatch(/下载|移除|<button/);
});
