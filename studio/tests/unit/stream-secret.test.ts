import { describe, expect, it } from 'vitest';
import { createSecretStreamFilter } from '../../packages/domain/security';

describe('KEY-02 DEBUG-03 跨流分片秘密过滤',()=>{
  const secret='fixture-sensitive-key-123';
  it('秘密前缀绝不提前输出，完整命中时才发出占位符',()=>{
    const filter=createSecretStreamFilter([secret]);expect(filter.write(secret.slice(0,13))).toBe('');expect(filter.write(secret.slice(13))).toBe('[已脱敏]');expect(filter.end()).toBe('');
  });
  it('任意切分位置均保留中文emoji且秘密不回流',()=>{
    const input=`开始🌍 ${secret} 中间你好 ${secret} 结束🧪`;
    for(let cut=0;cut<=input.length;cut++){
      const filter=createSecretStreamFilter([secret]);const chunks=[filter.write(input.slice(0,cut)),filter.write(input.slice(cut)),filter.end()];
      expect(chunks.join('')).toBe('开始🌍 [已脱敏] 中间你好 [已脱敏] 结束🧪');expect(chunks.join('')).not.toContain(secret);
      for(const chunk of chunks){if(!chunk)continue;expect(chunk.charCodeAt(0)>=0xdc00&&chunk.charCodeAt(0)<=0xdfff).toBe(false);expect(chunk.charCodeAt(chunk.length-1)>=0xd800&&chunk.charCodeAt(chunk.length-1)<=0xdbff).toBe(false);}
    }
  });
  it('逐UTF16码元到达时也完整输出Unicode，多个秘密和重叠前缀均处理',()=>{
    const filter=createSecretStreamFilter(['abc','abcdef',secret]);const input=`🌍abcdef-${secret}-abc🧪`;let output='';for(let i=0;i<input.length;i++)output+=filter.write(input[i]);output+=filter.end();expect(output).toBe('🌍[已脱敏]-[已脱敏]-[已脱敏]🧪');
  });
  it('仅保留有限尾部，不缓存完整长正文',()=>{
    const filter=createSecretStreamFilter([secret]);const input='中文'.repeat(50000);const first=filter.write(input);expect(first.length).toBeGreaterThanOrEqual(input.length-secret.length);expect(first+filter.end()).toBe(input);
  });
  it('最终flush处理末尾较短秘密，非秘密的同前缀正文不丢失',()=>{
    const filter=createSecretStreamFilter(['abc','abcdef']);expect(filter.write('abc')).toBe('');expect(filter.end()).toBe('[已脱敏]');expect(filter.end()).toBe('');expect(()=>filter.write('后续')).toThrow('结束');
    const ordinary=createSecretStreamFilter([secret]);expect(ordinary.write('fixture-sensitive-abc')+ordinary.end()).toBe('fixture-sensitive-abc');
  });
  it('空秘密列表与空分片不改变正文',()=>{const filter=createSecretStreamFilter(['']);expect(filter.write('')+filter.write('你好🌍')+filter.end()).toBe('你好🌍');});
});
