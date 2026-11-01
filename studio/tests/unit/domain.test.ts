import { describe, expect, it } from 'vitest';
import { aggregateUsage, integer, latestUsage, normalizeUsage } from '../../packages/domain/usage';
import { csvCell, decrypt, encrypt, equal, normalizePhone, redact } from '../../packages/domain/security';
import { parseEnv } from '../../packages/domain/env';
import { parametersSchema, submitSchema, idSchema } from '../../packages/contracts/index';

const usage = { prompt_tokens: 1000, completion_tokens: 500, total_tokens: 1500, prompt_tokens_details: { cached_tokens: 200 }, completion_tokens_details: { reasoning_tokens: 100 } };
const validEnv = { APP_ENV:'test',WEB_ORIGIN:'http://127.0.0.1:5173',MYSQL_HOST:'127.0.0.1',MYSQL_PORT:'3306',MYSQL_USER:'fixture',MYSQL_PASSWORD:'仅供测试_不是连接凭据',MYSQL_DATABASE:'fixture_isolated_test',MYSQL_TLS_MODE:'disabled',REDIS_HOST:'127.0.0.1',REDIS_PORT:'6379',REDIS_PASSWORD:'仅供测试',REDIS_DB:'9',REDIS_KEY_PREFIX:'ai-studio:test:unit',REDIS_TLS_MODE:'disabled',CREDENTIAL_ENCRYPTION_KEY:'ab'.repeat(32),SESSION_TOKEN_PEPPER:'p'.repeat(32),CAPTCHA_HMAC_KEY:'c'.repeat(32),ASSET_DIRECTORY:'/tmp/ai-studio-unit',TEST_DATABASE_CONFIRMED:'fixture_isolated_test',TEST_CAPTCHA_ENABLED:'true',MOCK_PROVIDER_ENABLED:'true' };

describe('领域单元边界（不代表数据库和真实厂商验收）', () => {
  it('USE-01 USE-03 USE-05 保留 reported 原始口径且不重复累加缓存与推理子集', () => {
    const result=normalizeUsage(usage,'openai');expect(result).toMatchObject({inputTokens:'1000',outputTokens:'500',totalTokens:'1500',cacheTokens:'200',reasoningTokens:'100',totalSource:'reported',source:'openai',schemaVersion:1,raw:usage});
    expect(aggregateUsage([result,result]).totalTokens).toBe('3000');
  });
  it('USE-01 USE-04 缺失 Token、图像、音视频单位保持独立且 null 不变零', () => {
    const result=normalizeUsage({images:2,audio_seconds:'120',video_seconds:'5'},'mock');expect(result).toMatchObject({totalTokens:null,inputTokens:null,outputTokens:null,images:'2',audioSeconds:'120',videoSeconds:'5',totalSource:'unknown'});
    const sum=aggregateUsage([normalizeUsage(usage,'mock'),result,null]);expect(sum).toMatchObject({totalTokens:'1500',images:'2',audioSeconds:'120',videoSeconds:'5',unknown:2,requests:3});expect(sum.missingByField.totalTokens).toBe(2);
    expect(aggregateUsage([]).totalTokens).toBeNull();
  });
  it('USE-02 相同事件重放、乱序和最终更正取最新版本，不追加更正全量', () => {
    const old=normalizeUsage(usage,'mock'),fixed=normalizeUsage({...usage,completion_tokens:600,total_tokens:1600},'mock');
    const events=[{eventId:'final',revision:2,usage:fixed},{eventId:'early',revision:1,usage:old},{eventId:'final',revision:2,usage:fixed},{eventId:'final',revision:1,usage:old}];
    expect(latestUsage(events)).toEqual(fixed);expect(aggregateUsage([latestUsage(events)]).totalTokens).toBe('1600');expect(latestUsage([])).toBeNull();
  });
  it('USE-01 USE-05 超安全整数通过字符串精确传输与合计', () => {
    const result=normalizeUsage({input_tokens:'9007199254740993',output_tokens:'2'},'mock');expect(result.totalTokens).toBe('9007199254740995');expect(result.totalSource).toBe('derived');expect(aggregateUsage([result,result]).totalTokens).toBe('18014398509481990');
  });
  it.each([9007199254740992,-1,1.5,'1.5','-1','1e3',true,{},[1],NaN,Infinity])('USE-01 非法整数不可静默变成有效用量 %s', value => expect(()=>integer(value)).toThrow());
  it('USE-05 Anthropic 缓存输入独立项并入一次，Gemini thoughts 并入输出一次', () => {
    expect(normalizeUsage({input_tokens:800,cache_read_input_tokens:200,cache_creation_input_tokens:50,output_tokens:500},'anthropic')).toMatchObject({inputTokens:'1050',outputTokens:'500',totalTokens:'1550',cacheTokens:'200'});
    expect(normalizeUsage({promptTokenCount:1000,candidatesTokenCount:500,thoughtsTokenCount:100,cachedContentTokenCount:200},'gemini')).toMatchObject({inputTokens:'1000',outputTokens:'600',totalTokens:'1600',reasoningTokens:'100'});
  });
  it('USE-01 音视频小数时长按十进制准确累计', () => expect(aggregateUsage([normalizeUsage({audio_seconds:'0.1'},'mock'),normalizeUsage({audio_seconds:'0.2'},'mock')]).audioSeconds).toBe('0.3'));
  it.each(['-1','abc','Infinity',{}])('USE-01 异常时长不可记录 %s', value=>expect(()=>normalizeUsage({audio_seconds:value} as never,'mock')).toThrow());
  it('KEY-02 SEC-03 密钥使用随机 IV 加密，篡改和错误密钥均拒绝', () => {
    const key='ab'.repeat(32),secret='fixture-only-sensitive',one=encrypt(secret,key),two=encrypt(secret,key);expect(one).not.toContain(secret);expect(one).not.toBe(two);expect(decrypt(one,key)).toBe(secret);expect(()=>decrypt(one,'cd'.repeat(32))).toThrow();expect(()=>decrypt(one.replace(/^v1/,'v2'),key)).toThrow();expect(equal('abc','abc')).toBe(true);expect(equal('abc','ab')).toBe(false);
  });
  it('DEBUG-03 KEY-02 SEC-03 嵌套对象、URL、鉴权头及显式秘密全部脱敏', () => {
    const result=JSON.stringify(redact({headers:{Authorization:'Bearer test-key',Cookie:'session=raw'},nested:[{password:'pw',api_key:'test-key'}],url:'https://name:pw@host.test/path?api_key=test-key&X-Amz-Signature=signed-value',free:'Bearer test-key explicit-sensitive'},['explicit-sensitive']));
    for(const secret of ['test-key','session=raw','name:pw','signed-value','explicit-sensitive'])expect(result).not.toContain(secret);expect(result).toContain('已脱敏');
  });
  it('STO-13 SEC-03 Azure与Google签名查询凭证不会保留在脱敏URL',()=>{
    const result=JSON.stringify(redact({azure:'https://assets.example/studio/file?sv=2023-11-03&sig=azure-sensitive-signature&se=2026-09-10',google:'https://assets.example/file?X-Goog-Credential=google-sensitive-credential&X-Goog-Signature=google-sensitive-signature&GoogleAccessId=google-sensitive-access&Signature=legacy-sensitive-signature'}));
    for(const secret of ['azure-sensitive-signature','google-sensitive-credential','google-sensitive-signature','google-sensitive-access','legacy-sensitive-signature'])expect(result).not.toContain(secret);expect(result).toContain('已脱敏');
  });
  it.each(['=SUM(A1:A2)',' +1','\t@IMPORT','-1','\u0000 \t=1'])('USE-06 CSV 公式前缀必须转义 %s', value=>expect(csvCell(value)).toMatch(/^"'/));
  it('USE-06 CSV 引号换行与未知值保留，脱敏由导出边界调用',()=>{expect(csvCell('一,"二"\n三')).toBe('"一,""二""\n三"');expect(csvCell(null)).toBe('"未提供"');});
  it('AUTH-02 中国手机号格式归一化，不允许 SQL 片段',()=>{expect(normalizePhone(' +86 138-0000-0000 ')).toBe('+8613800000000');expect(()=>normalizePhone("' OR 1=1--")).toThrow();});
  it('SEC-02 MODEL-02 未知参数、超量和恶意标识被 schema 拒绝',()=>{expect(parametersSchema.safeParse({temperature:3}).success).toBe(false);expect(parametersSchema.safeParse({n:5}).success).toBe(false);expect(parametersSchema.safeParse({injected:true}).success).toBe(false);expect(idSchema.safeParse("' OR 1=1--").success).toBe(false);});
  it('CHAT-04 双模型提交结构禁止重复 A 分支',()=>{const id='10000000-0000-4000-8000-000000000001';expect(submitSchema.safeParse({idempotencyKey:id,input:'测试',variants:[{deploymentId:id,side:'A'},{deploymentId:id,side:'A'}]}).success).toBe(false);});
  it('ENV-01 无外部连接地校验缺失配置，错误只包含变量名',()=>{const result=()=>parseEnv({...validEnv,MYSQL_HOST:undefined});expect(result).toThrow('MYSQL_HOST');try{result();}catch(error){expect(String(error)).not.toContain(validEnv.MYSQL_PASSWORD);}});
  it('ENV-02 已确认专用测试库和前缀可以启动解析',()=>expect(parseEnv(validEnv).MYSQL_DATABASE).toBe('fixture_isolated_test'));
  it('Agent 默认关闭时模板空项不阻断旧模型服务，启用必须补齐身份',()=>{
    const empty={...validEnv,AGENT_RUNTIME_ENABLED:'false',AGENT_RUNTIME_URL:'',AGENT_RUNTIME_AUTH_KEY:'',AGENT_CONTROL_PLANE_KEY:'',AGENT_RUNTIME_IMAGE_DIGEST:''};
    expect(parseEnv(empty).AGENT_RUNTIME_ENABLED).toBe(false);
    expect(()=>parseEnv({...empty,AGENT_RUNTIME_ENABLED:'true'})).toThrow('AGENT_RUNTIME_CONFIGURATION');
  });
  it.each([{TEST_DATABASE_CONFIRMED:undefined},{MYSQL_DATABASE:'fixture_other'},{REDIS_KEY_PREFIX:'ai-studio:dev'},{APP_ENV:'development',TEST_CAPTCHA_ENABLED:'false'}])('ENV-02 混用开发测试配置拒绝 %s',overrides=>expect(()=>parseEnv({...validEnv,...overrides})).toThrow());
  it('AUTH-08 ENV-02 production 拒绝测试验证码和 Mock',()=>expect(()=>parseEnv({...validEnv,APP_ENV:'production',MYSQL_DATABASE:'fixture_production',TEST_DATABASE_CONFIRMED:undefined,REDIS_KEY_PREFIX:'ai-studio:prod',WEB_ORIGIN:'https://studio.example'})).toThrow());
  it('ENV-01 远程明文仅在非生产获得明确授权后允许',()=>{const remote={...validEnv,MYSQL_HOST:'database.example',REDIS_HOST:'redis.example'};expect(()=>parseEnv(remote)).toThrow();expect(parseEnv({...remote,ALLOW_REMOTE_PLAINTEXT:'true'}).ALLOW_REMOTE_PLAINTEXT).toBe(true);});
});
