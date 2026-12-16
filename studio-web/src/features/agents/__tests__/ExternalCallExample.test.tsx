import { readFileSync } from 'node:fs';
import { expect, it } from 'vitest';
import { ApiError } from '@/shared/api/client';
import { chatExample } from '../components/PublishedApiGuide';
import { executionErrorText, parameterIssue } from '../creation/executionErrors';

const endpoint = 'https://example.test/agent/chat_stream/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const fixture = JSON.parse(readFileSync('../studio-contracts/fixtures/external-agent-v1.json','utf-8'));
const order = fixture.request.valid.find((request: {attachments?: {name: string}[]}) =>
  request.attachments?.[0]?.name === 'orders.csv');

it.each([true,false])('复制的 cURL 使用真实合同的文件、鉴权和响应类型，stream=%s',stream=>{
  for(const withFile of [false,true]){
    const example = chatExample(endpoint, stream, withFile);
    expect(example).toContain(endpoint);
    expect(example).toContain('Authorization: Bearer ${AGENT_API_KEY:?}');
    expect(example).toContain('Idempotency-Key: ${REQUEST_ID:?}');
    expect(example).toContain(stream ? 'Accept: text/event-stream' : 'Accept: application/json');
    const body = JSON.parse(example.split("--data-binary '")[1].slice(0,-1));
    expect(body).toEqual(withFile ? {...order, stream} : {input:'你好',stream});
  }
});

it('模型参数报错指明成员与修复方向，旧接口错误码也能阅读',()=>{
  const detailed = new ApiError('参数不可用',400,'PARAMETER_UNSUPPORTED',{memberIndex:1,parameterLabel:'温度'});
  expect(parameterIssue(detailed)).toMatchObject({memberIndex:1,label:'温度'});
  expect(executionErrorText(detailed)).toContain('温度');
  expect(executionErrorText(new ApiError('PARAMETER_UNSUPPORTED',400))).toContain('切换模型');
  expect(executionErrorText(new ApiError('失败',400,'AGENT_PARAMETER_NOT_MIGRATED_REASONING_EFFORT'))).toContain('思考强度');
  expect(executionErrorText(new ApiError('错误',400,'PARAMETER_RANGE',{parameterLabel:'意外字段'}))).not.toContain('意外字段');
  expect(parameterIssue(new ApiError('资源不存在',404,'RESOURCE_NOT_FOUND'))).toBeUndefined();
});
