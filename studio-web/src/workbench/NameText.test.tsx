import {expect,it} from 'vitest';
import {shortName} from './NameText';
it('名称按可见字符截断并保留组合 Emoji 和完整原值',()=>{
 const name='客服👩🏽‍💻👨‍👩‍👧‍👦e\u0301ABCDEFGHIJK';
 const result=shortName(name);expect(result).toBe('客服👩🏽‍💻👨‍👩‍👧‍👦e\u0301ABCDEFG…');expect(shortName('123456789012')).toBe('123456789012');expect(name.endsWith('K')).toBe(true);
});
