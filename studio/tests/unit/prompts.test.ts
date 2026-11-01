import { describe, expect, test } from 'vitest';
import { extractPromptVariables, normalizePromptVariables, renderPrompt, promptTemplateSchema } from '../../packages/contracts/prompts';

describe('提示词模板纯文本协议',()=>{
  test('重复变量去重，非法表达式保持文本，不执行代码',()=>{expect(extractPromptVariables('{{language}} {{language}} {{_tone2}} {{user.name}} {{constructor()}}')).toEqual(['language','_tone2']);});
  test('自动生成变量定义并保留已设置默认值',()=>{const definitions=normalizePromptVariables('{{a}} {{b}}',[{name:'a',displayName:'语言',description:'',required:false,defaultValue:'中文'}]);expect(definitions[0].defaultValue).toBe('中文');expect(definitions[1].required).toBe(true);});
  test('缺少必填值拒绝；默认值有效；变量值不递归执行或替换',()=>{const definitions=normalizePromptVariables('{{a}}',[]);expect(()=>renderPrompt('{{a}}',definitions,{})).toThrow('请填写变量');expect(renderPrompt('{{a}}',definitions,{a:'$& {{b}} <script>alert(1)</script>'}).text).toBe('$& {{b}} <script>alert(1)</script>');});
  test('prototype 名称不会继承对象属性或污染原型',()=>{const content='{{__proto__}} {{constructor}}';expect(renderPrompt(content,normalizePromptVariables(content,[]),JSON.parse('{"__proto__":"纯文本","constructor":"安全"}')).text).toBe('纯文本 安全');expect(()=>renderPrompt('{{constructor}}',normalizePromptVariables('{{constructor}}',[]),{})).toThrow();});
  test('拒绝多余变量、重复定义和过大渲染结果',()=>{const definitions=normalizePromptVariables('{{a}}',[]);expect(()=>renderPrompt('{{a}}',definitions,{a:'内容',b:'隐藏值'})).toThrow('未定义');expect(()=>normalizePromptVariables('{{a}}',[definitions[0],definitions[0]])).toThrow('重复');expect(()=>renderPrompt('{{a}}',definitions,{a:'中'.repeat(90000)})).toThrow('过长');});
  test('按 UTF-8 字节限制内容，不把 50KB 当作字符数',()=>{const base={name:'测试',supportedOperations:['chat'],content:'中'.repeat(17066)};expect(promptTemplateSchema.safeParse(base).success).toBe(true);expect(promptTemplateSchema.safeParse({...base,content:'中'.repeat(17067)}).success).toBe(false);expect(promptTemplateSchema.safeParse({...base,name:'x'.repeat(121)}).success).toBe(false);});
});
