import { describe, expect, it } from 'vitest';
import Fastify from 'fastify';
import { getPublicProviderCatalog,planCatalogImport } from '../../packages/provider-catalog/index';
import { registerProviderCatalog } from '../../apps/api/provider-catalog';
import { parameterDefinitionSchema } from '../../packages/contracts/index';

describe('public provider catalog', () => {
  it('includes exactly the requested first batch and retains custom protocols', () => {
    const catalog = getPublicProviderCatalog();
    expect(catalog.providers.map(p => p.id)).toEqual([
      'qwen', 'deepseek', 'glm', 'xiaomi', 'openai', 'google', 'anthropic', 'kimi', 'minimax', 'doubao',
    ]);
    expect(catalog.customProviderProtocols).toEqual(['openai', 'anthropic']);
    expect(catalog.tokenPlan).toBe('user-managed');
    expect(catalog.liveTested).toBe(false);
  });

  it('has unique identifiers, documented routes, and valid model references', () => {
    for (const provider of getPublicProviderCatalog().providers) {
      const ids = provider.routes.map(r => r.id);
      expect(new Set(ids).size).toBe(ids.length);
      expect(ids).toContain(provider.defaultRouteId);
      expect(new Set(provider.models.map(m => m.id)).size).toBe(provider.models.length);
      for (const model of provider.models) {
        expect(model.id).not.toMatch(/[{}$]/);
        expect(model.sources.length).toBeGreaterThan(0);
        expect(model.routeIds.length).toBeGreaterThan(0);
        for (const id of model.routeIds) expect(ids).toContain(id);
      }
      for (const route of provider.routes) {
        expect(route.sources.length).toBeGreaterThan(0);
        expect(route.operations.length).toBeGreaterThan(0);
        expect(['implemented-unverified', 'needs-adapter']).toContain(route.runtimeStatus);
        expect(['openai','openai-responses','anthropic','gemini','dashscope-image','dashscope-video','unsupported']).toContain(route.adapter);
        if (route.mode === 'async') expect(route.statusUrlTemplate).toBeTruthy();
        for (const address of [route.requestUrl, route.statusUrlTemplate, route.resultUrlTemplate].filter(Boolean)) {
          const url = new URL(address!.replace(/\{\w+\}/g, 'example'));
          expect(url.protocol).toBe('https:');
          expect(url.username + url.password + url.hash).toBe('');
          expect([...url.searchParams.keys()]).not.toContain('key');
          for (const match of address!.matchAll(/\{(\w+)\}/g)) {
            expect(['workspaceId', 'modelId', 'taskId', 'fileId', 'operationName']).toContain(match[1]);
            if (match[1] === 'workspaceId') expect(provider.inputs).toContain('workspaceId');
          }
        }
      }
    }
  });

  it('plans only recommended models backed by controlled implemented adapters', () => {
    const qwen=planCatalogImport('qwen')!;
    expect(qwen.selected.length).toBeGreaterThan(0);
    expect(qwen.selected.some(model=>model.operations.includes('chat'))).toBe(true);
    expect(qwen.selected.some(model=>model.operations.includes('video'))).toBe(true);
    for(const model of qwen.selected)for(const route of Object.values(model.routes)){
      expect(route!.runtimeStatus).toBe('implemented-unverified');
      expect(route!.adapter).not.toBe('unsupported');
    }
    expect(planCatalogImport('missing-provider')).toBeNull();
  });

  it('allows imported models to remain unverified instead of requiring a paid save-time test', () => {
    const catalog=getPublicProviderCatalog();
    expect(catalog.activationPolicy).toBe('locally-valid-implemented-models-are-enabled-unverified');
    expect(catalog.liveTested).toBe(false);
    expect(catalog.providers.every(provider=>provider.connectionFields?.some(field=>field.id==='apiKey'&&field.kind==='secret'))).toBe(true);
  });

  it('does not equate compatible chat with compatible media or authentication', () => {
    const providers = getPublicProviderCatalog().providers;
    const get = (provider: string, route: string) => providers.find(p => p.id === provider)!.routes.find(r => r.id === route)!;
    expect(get('qwen', 'image-compatible').requestUrl).toContain('/images/generations');
    expect(get('qwen', 'image-compatible').operations).toContain('image-edit');
    expect(get('qwen', 'image-sync').requestUrl).not.toBe(get('qwen', 'image-async').requestUrl);
    expect(get('qwen', 'image-sync').mode).toBe('sync');
    expect(get('qwen', 'image-async').headers).toEqual({'X-DashScope-Async': 'enable'});
    expect(get('doubao', 'video').requestUrl).toContain('/contents/generations/tasks');
    expect(get('minimax', 'video').resultUrlTemplate).toContain('{fileId}');
    expect(get('google', 'video').statusUrlTemplate).toContain('{operationName}');
    expect(get('anthropic', 'messages').auth).toBe('x-api-key');
    expect(get('xiaomi', 'messages').auth).toBe('api-key');
    expect(get('kimi', 'messages').auth).toBe('bearer');
    expect(providers.find(p => p.id === 'anthropic')!.routes.some(r => r.protocol === 'openai')).toBe(false);
  });

  it('does not leak mutations between consumers', () => {
    const first = getPublicProviderCatalog();
    first.providers[0]!.name = 'changed';
    first.providers[0]!.models[0]!.routeIds.length = 0;
    expect(getPublicProviderCatalog().providers[0]!.name).toBe('Qwen · 百炼');
    expect(getPublicProviderCatalog().providers[0]!.models[0]!.routeIds.length).toBeGreaterThan(0);
  });

  it('为全部模型的每项声明操作提供可解析的版本化参数契约',()=>{
    for(const provider of getPublicProviderCatalog().providers)for(const model of provider.models){
      const operations=[...new Set(model.routeIds.flatMap(id=>provider.routes.find(route=>route.id===id)!.operations))];
      expect(Object.keys(model.parameterContracts).sort(),`${provider.id}/${model.id}`).toEqual([...operations].sort());
      for(const operation of operations){const definitions=(model.parameterContracts[operation] as {definitions:unknown[]}).definitions;
        expect(definitions.length,`${provider.id}/${model.id}/${operation}`).toBeGreaterThan(0);
        for(const definition of definitions){const parsed=parameterDefinitionSchema.parse(definition);expect(parsed.definitionVersion).toBeGreaterThanOrEqual(2);expect(parsed.sourceUrl||model.sources[0]).toBeTruthy();}
        if(operation!=='chat')expect(definitions.map(value=>(value as {key:string}).key)).not.toContain('temperature');
      }
    }
  });

  it('区分不支持、待核实和思考模式条件限制',()=>{
    const catalog=getPublicProviderCatalog(),definition=(providerId:string,modelId:string,key:string)=>((catalog.providers.find(value=>value.id===providerId)!.models.find(value=>value.id===modelId)!.parameterContracts.chat as {definitions:Array<{key:string;support:string;disabledWhen?:unknown}>}).definitions.find(value=>value.key===key)!);
    expect(definition('deepseek','deepseek-v4-pro','top_k').support).toBe('unsupported');
    expect(definition('glm','glm-5.2','top_k').support).toBe('unverified');
    expect(definition('deepseek','deepseek-v4-pro','temperature').disabledWhen).toBeTruthy();
    expect(definition('anthropic','claude-opus-5','temperature').support).toBe('unsupported');
    expect(definition('anthropic','claude-haiku-4-5-20251001','temperature').support).toBe('supported');
    expect(definition('kimi','kimi-k3','temperature').support).toBe('unsupported');
    expect(definition('kimi','kimi-k3','reasoning_effort').support).toBe('supported');
    expect(definition('kimi','kimi-k2.6','thinking_mode').support).toBe('supported');
  });

  it('does not silently fall back to static metadata when the database source is unavailable', async () => {
    const app = Fastify();
    registerProviderCatalog(app);
    try {
      const response = await app.inject({method: 'GET', url: '/api/provider-catalog'});
      expect(response.statusCode).toBe(503);
      expect((await app.inject({method: 'POST', url: '/api/provider-catalog', payload: {}})).statusCode).toBe(404);
    } finally {
      await app.close();
    }
  });
});
