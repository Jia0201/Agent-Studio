import Fastify from 'fastify';

export type CapturedAgentRequest = {
  model: string; messages: { role: string; content?: unknown; tool_call_id?: string }[];
  temperature?: number; tools?: { function: { name: string; parameters?:{properties?:{target?:{enum?:string[]}}} } }[];
};

/** 厂商边界的可控 HTTP 服务；执行器仍走生产 AgentScope OpenAI adapter。 */
export async function startAgentModelServer(port = 4319) {
  const app = Fastify({ logger: false });
  const requests: CapturedAgentRequest[] = [];
  const mcpCalls: { name: string; arguments: unknown }[] = [];
  let gate: {matches:(request:CapturedAgentRequest)=>boolean;wait:Promise<void>}|undefined;
  app.post('/mcp', async (request, reply) => {
    const body = request.body as { id?: number; method: string; params?: { name: string; arguments: unknown } };
    if (body.method === 'notifications/initialized') return reply.code(202).send();
    const result = body.method === 'initialize'
      ? { protocolVersion: '2025-03-26', capabilities: { tools: {} }, serverInfo: { name: 'local-readonly-mcp', version: '1.0.0' } }
      : body.method === 'tools/list'
        ? { tools: [{ name: 'inspect_context', description: '本地只读上下文协议验收', inputSchema: { type: 'object', properties: {}, additionalProperties: false }, annotations: { readOnlyHint: true } }] }
        : body.method === 'tools/call' && body.params?.name === 'inspect_context'
          ? (mcpCalls.push(body.params), { content: [{ type: 'text', text: '真实本地MCP传输返回-AT05' }], isError: false })
          : null;
    return { jsonrpc: '2.0', id: body.id, ...(result ? { result } : { error: { code: -32601, message: 'Method not found' } }) };
  });
  app.post('/v1/chat/completions', async (request, reply) => {
    const body = request.body as CapturedAgentRequest;
    requests.push(structuredClone(body));
    if(gate?.matches(body))await gate.wait;
    const tool = body.tools?.find(item => (['application_context','delegate_to_member'].includes(item.function.name) || item.function.name.startsWith('mcp_')) && !body.messages.some(message => message.role === 'tool' && message.tool_call_id === `controlled_${item.function.name}`));
    const content = `受控模型 ${body.model}：${JSON.stringify(body.messages.filter(message => message.role === 'system' || message.role === 'user' || message.role === 'tool'))}`;
    const delta = tool
      ? { role: 'assistant', tool_calls: [{ index: 0, id: `controlled_${tool.function.name}`, type: 'function', function: { name: tool.function.name, arguments: tool.function.name==='delegate_to_member'?JSON.stringify({target:tool.function.parameters?.properties?.target?.enum?.[0],task:content}):'{}' } }] }
      : { role: 'assistant', content };
    const chunk = (deltaValue: unknown, finish: string | null) => ({ id: `local-${requests.length}`, object: 'chat.completion.chunk', created: 1, model: body.model, choices: [{ index: 0, delta: deltaValue, finish_reason: finish }] });
    reply.header('Content-Type', 'text/event-stream');
    return `data: ${JSON.stringify(chunk(delta, null))}\n\ndata: ${JSON.stringify(chunk({}, tool ? 'tool_calls' : 'stop'))}\n\ndata: ${JSON.stringify({ ...chunk({}, null), choices: [], usage: { prompt_tokens: 11, completion_tokens: 7, total_tokens: 18 } })}\n\ndata: [DONE]\n\n`;
  });
  await app.listen({ port, host: '127.0.0.1' });
  return { requests, mcpCalls, hold(matches:(request:CapturedAgentRequest)=>boolean){let release!:()=>void;const wait=new Promise<void>(resolve=>{release=resolve;});gate={matches,wait};return ()=>{gate=undefined;release();};},close: () => app.close() };
}
