import { describe, expect, it } from 'vitest';
import { identifyVariables, renderPrompt } from '../../apps/web/src/prompt-types';

describe('提示词前端纯文本渲染',()=>{
  it('自动识别唯一合法变量并保留字段配置',()=>{
    const configured={name:'tone',displayName:'语气',description:'回答语气',required:false,defaultValue:'简明'};
    expect(identifyVariables('{{tone}} {{tone}} {{_content}} {{9bad}} {{a.b}}',[configured])).toEqual([configured,{name:'_content',displayName:'_content',description:'',required:true,defaultValue:''}]);
  });
  it('变量内容不执行也不递归解释，不解释替换元字符',()=>{
    expect(renderPrompt('回答：{{content}}',{content:'$& {{other}} <script>alert(1)</script>'})).toBe('回答：$& {{other}} <script>alert(1)</script>');
  });
  it('未填写值预览为空，但不把默认值写为数字0',()=>{
    expect(renderPrompt('{{tone}}：{{content}}',{tone:'平实'})).toBe('平实：');
  });
});
