import { createHash } from 'node:crypto';
import { readFile, readdir, mkdir, writeFile, stat } from 'node:fs/promises';
import { resolve, relative, join } from 'node:path';

type State = 'PASS'|'FAIL'|'BLOCKED'|'NOT RUN'|'N/A';
type Layer = 'unit'|'contract'|'integration'|'e2e';
type Evidence = {layer:Layer;path:string;source:string;title:string;state:State;time:number};
type Assertion = {title?:string;fullName?:string;status?:string};
type Suite = {name?:string;status?:string;assertionResults?:Assertion[]};
type BrowserSuite = {file?:string;specs?:{title:string;tests:{results:{status:string}[]}[]}[];suites?:BrowserSuite[]};
type Report = {path:string;time:number;data:Record<string,unknown>};
const root=resolve('.');
const plan=await readFile(resolve(root,'../handoff/TEST-PLAN.md'),'utf8');
const cases=[...plan.matchAll(/^\| ([A-Z]+-\d{2}) \| (P[01]) \| ([^|]+) \| ([^|]+) \|$/gm)].map(m=>({id:m[1],priority:m[2],scenario:m[3].trim(),expected:m[4].trim()}));
if(cases.length!==94||new Set(cases.map(c=>c.id)).size!==94)throw new Error('验收计划必须保留原 80 项和新增 14 项，当前矩阵数量不符。');

// 此表来自逐条阅读测试断言，不是“测试标题包含 ID 即通过”。缺失子场景必须保留。
// 新增测试以后应重新审查此表；本脚本只整理证据，不自动把人工缺口改成 PASS。
const gaps:Record<string,string>={
  'ENV-03':'已验证重复迁移及 UTC；本轮没有从空专用库执行全量迁移的独立证据。',
  'ENV-04':'已验证 Redis 客户端断连和缺 MinIO 配置；MySQL 客户端不可用的 readiness 故障尚未单独验证。',
  'ENV-05':'干净锁文件安装／构建结果见运维证据；独立干净副本的完整 API＋Worker 启动尚需核对。',
  'AUTH-09':'密码显隐、验证码网络失败已验证；粘贴与登录提交网络失败尚无独立浏览器断言。',
  'KEY-03':'撤销后新请求拒绝已验证；禁用以及在途任务使用撤销凭据的状态边界尚未完整验证。',
  'KEY-04':'契约层 401/429/503 与取消超时已验证；凭据连通性测试 API 的失败／超时界面尚未完整验证。',
  'MODEL-03':'模型 ID／版本历史快照已验证；修改 Base URL 后新旧请求目标尚未完整验证。',
  'CHAT-09':'模型版本与历史快照已验证；同一会话中途换模型、新分支及退出比较保留选择尚未完整验证。',
  'DEBUG-01':'非弹窗、240ms、草稿／DOM／模型选择／运行保留已验证；滚动锚点与展开中发送尚需完整断言。',
  'IMG-02':'超数量、空响应及损坏图片已验证；无效尺寸的服务端拒绝与界面错误尚未完整验证。',
  'AUD-01':'WAV 流、MIME、资产及浏览器媒体元素已验证；浏览器实际音频播放／下载字节尚未完整断言。',
  'AUD-02':'ASR 文件和语言绑定已验证；失败时不伪造转写尚未独立断言。',
  'ASSET-02':'内网／保留地址和逐跳重定向拒绝已有断言，代码审查确认解析结果固定；DNS 在校验与连接之间变化的动态场景尚未注入验证。',
  'VID-01':'提交 ID、查单和刷新媒体已验证；视频查单期间 Worker 重启尚未直接验证。',
  'VEC-02':'排序、原文 ID 与正常 top_n 已验证；非法 top_n／文档数量的拒绝尚未直接断言。',
  'USE-04':'缺失、上游错误用量已验证，并新增 429 全部 Attempt 聚合断言（以最新运行证据为准）；取消后仍返回真实 usage 的子场景尚未完整验证。',
  'USE-06':'Key 筛选、CSV 转义脱敏已有证据，并新增厂商／模型与日汇总一致性断言；日期范围与完整组合筛选尚未完整验证。',
  'JOB-02':'终态重复执行与提交幂等已验证；实际入队成功后投递器崩溃重投尚未完整验证。',
  'JOB-03':'过期租约及重复终态消费已验证；执行中真实进程崩溃／BullMQ stalled 与查单恢复尚未完整验证。',
  'JOB-04':'Outbox 失败恢复和 unknown 不重发已验证；本轮 Redis 调度数据缺失后的重建尚未直接验证。',
  'JOB-05':'已新增 429 Retry-After／有界退避、新 Attempt 和队列状态实现及测试；长任务查单超时与高积压下限速行为尚未完整演练，不能只凭 429 成功场景验收整项。',
  'UI-01':'1440／1280／390、200% 缩放与无横向溢出已验证；全部主要控件遮挡与长正文可读性仍需人工复核。',
  'UI-02':'表单可访问名称、关闭调试焦点返回、Escape 已验证；全站 Tab 顺序与错误播报尚未完整覆盖。',
  'UI-03':'九页结构、动效时长、快速开关和减少动态效果已验证；不是逐像素黄金基线，不宣称全站人工视觉验收完成。',
  'UI-04':'主要导航、模型保存、双流、媒体、导出已验证；失败上传重传、全部配置操作等核心按钮仍需逐一回归。',
  'PERF-01':'20 并发 API／Worker 的 60 秒基线仅覆盖部分；大量历史的浏览器渲染、取消时延和长期内存增长未完整测量。',
  'OPS-01':'备份／恢复证据需另行审阅；不能由表数量或一次启动推断资产哈希、权限、用量及不重放全部满足。',
  'OPS-02':'Worker 优雅重启与终态不重放已验证；迁移失败演练及恢复／回滚步骤执行尚待验证。',
  'STO-02':'同名不同 ID／Key 已验证；当前两个样本字节相同且仅读回其中一份，未完整证明两份不同内容各自保留。',
  'STO-01':'Key／归属／日期与格式已验证；图片和视频的实际大小、SHA-256及HEAD元数据逐个精确比对尚需完整断言。',
  'STO-03':'跨账号／同 workspace 列表、读取、删除拒绝已验证；同 workspace 的 Run/SSE 旁路需单独验证。',
  'STO-05':'未登录代理拒绝已验证；私有桶与对象的匿名 S3 读取尚需直接请求证据。',
  'STO-09':'受控断连、半截缓存拒绝、完整缓存重试及在途删除拒绝已验证；真实分片上传超时／中断与残留清理尚未演练。',
  'STO-11':'大小／伪 MIME／完整图片解码及危险地址拒绝已验证；实际 DNS 变化故障注入子场景未运行，见 ASSET-02。',
  'STO-12':'路径环境约束与按本轮账号记录清理已验证；清理前后其他环境／其他账号对象不变尚缺直接对比证据。',
  'STO-13':'文本输出和解压 Trace 秘密扫描已验证；截图像素不在自动扫描能力范围，需人工检查，不能声明 OCR 安全保证。',
};
const requirements:Record<string,Layer[]>={};
const confirmedFindings:Record<string,string>={
  'DEBUG-03':'安全复核发现短参数 sig 的签名 URL 未完整脱敏；合成输入已复现，待修复回归。',
  'STO-13':'安全复核发现 sig 短期签名可进入可导出结果，不能以已知私密值扫描 PASS 证明完整脱敏。',
};
function requireLayers(ids:string,layers:Layer[]){for(const id of ids.split(' '))requirements[id]=layers;}
requireLayers('ENV-01 ENV-02 AUTH-08', ['unit']);
requireLayers('AUTH-01 AUTH-09 CHAT-03 CHAT-05 CHAT-06 CHAT-10 DEBUG-01 DEBUG-02 DEBUG-03 DEBUG-04 IMG-01 AUD-01 VID-01 USE-07', ['integration','e2e']);
requireLayers('KEY-01 KEY-02 MODEL-01 MODEL-02 CHAT-01 CHAT-02 CHAT-07 PLAY-02 IMG-02 AUD-02 VEC-01 VEC-02 ASSET-02 ASSET-03 SEC-04', ['integration','contract']);
requireLayers('USE-01 USE-02 USE-03 USE-04 USE-05 USE-06 SEC-02 SEC-03 ASSET-01', ['unit','integration']);
requireLayers('SEC-01 UI-01 UI-02 UI-03 UI-04', ['e2e']);
for(const c of cases)requirements[c.id]??=['integration'];
requirements['STO-08']=['integration','e2e'];
requirements['AUTH-09']=['e2e'];requirements['DEBUG-01']=['e2e'];

async function walk(path:string):Promise<string[]>{let entries;try{entries=await readdir(path,{withFileTypes:true});}catch{return [];}const result:string[]=[];for(const e of entries){const target=join(path,e.name);if(e.isDirectory())result.push(...await walk(target));else result.push(target);}return result;}
const jsonFiles=(await walk('output')).filter(p=>p.endsWith('.json')&&!p.includes('/html/')&&!p.includes('/artifacts/')&&!p.startsWith('output/acceptance/'));
const reports:Report[]=[];
for(const path of jsonFiles){try{const data=JSON.parse(await readFile(path,'utf8'));if(data&&typeof data==='object')reports.push({path,time:(await stat(path)).mtimeMs,data});}catch{/* 未写完的并发报告不冒充成功；完成后再次运行 report。 */}}
reports.sort((a,b)=>a.time-b.time);
const state=(value:string|undefined):State=>value==='passed'?'PASS':value==='failed'||value==='timedOut'||value==='interrupted'?'FAIL':'NOT RUN';
const suites=new Map<string,Evidence[]>();
for(const report of reports){
  if(Array.isArray(report.data.testResults))for(const s of report.data.testResults as Suite[]){
    if(!s.name||!s.assertionResults)continue;const source=relative(root,resolve(s.name)).replaceAll('\\','/');
    const layer:Layer|undefined=source.includes('tests/unit/')?'unit':source.includes('tests/contract/')?'contract':source.includes('tests/integration/')?'integration':undefined;if(!layer)continue;
    suites.set(source,s.assertionResults.map(a=>({layer,path:report.path,source,title:a.fullName??a.title??'',state:s.status==='failed'&&a.status==='skipped'?'FAIL':state(a.status),time:report.time})));
  }
  if(Array.isArray(report.data.suites)){
    const visit=(s:BrowserSuite)=>{if(s.file&&s.specs){const source='tests/e2e/'+s.file;suites.set(source,s.specs.map(spec=>({layer:'e2e',path:report.path,source,title:spec.title,state:spec.tests.every(t=>t.results.length===1&&t.results[0].status==='passed')?'PASS':spec.tests.some(t=>t.results.some(r=>state(r.status)==='FAIL'))?'FAIL':'NOT RUN',time:report.time})));}for(const child of s.suites??[])visit(child);};
    for(const s of report.data.suites as BrowserSuite[])visit(s);
  }
}
const evidence=[...suites.values()].flat();
const latest=(prefix:string)=>reports.filter(r=>r.path.startsWith(prefix)).at(-1);
const linked=(id:string)=>evidence.filter(e=>new RegExp(`\\b${id}\\b`).test(e.title));
// 以下补充断言已人工阅读；必须本次修改之后真正执行 PASS 才解除对应缺口。
const supplements:Record<string,{id?:string;title:string;source:string}[]>={
  'ENV-04':[{title:'仅关闭独立MySQL客户端池后readiness拒绝',source:'tests/integration/studio.test.ts'}],
  'AUTH-09':[{title:'登录POST网络失败',source:'tests/e2e/login.spec.ts'},{title:'密码显隐与真实退出',source:'tests/e2e/login.spec.ts'}],
  'DEBUG-01':[{title:'真实长对话切换侧栏保留滚动位置',source:'tests/e2e/workbench.spec.ts'}],
  'JOB-02':[{title:'已入队但Outbox未标记',source:'tests/integration/studio.test.ts'}],
  'JOB-04':[{title:'仅删除本轮明确队列job',source:'tests/integration/studio.test.ts'}],
  'STO-02':[{title:'相同文件名生成不同assetId',source:'tests/integration/storage.test.ts'}],
  'STO-01':[{title:'图片和视频对象key',source:'tests/integration/storage.test.ts'}],
  'VEC-02':[{title:'向量索引维度、相似度和重排原文对应',source:'tests/integration/studio.test.ts'}],
  'STO-03':[{id:'ACL-02',title:'工作空间交叉访问拒绝',source:'tests/integration/studio.test.ts'},{title:'账号A不能列出读取删除B资产',source:'tests/integration/storage.test.ts'}],
};
const extraEvidence=new Map<string,Evidence[]>();
const signatureReview=reports.find(r=>r.path==='output/security/signature-redaction-review-20260909.json');
const signatureRegression=evidence.find(e=>e.layer==='unit'&&e.title.includes('Azure与Google签名查询凭证')&&e.state==='PASS'&&e.time>=(Date.parse(String(signatureReview?.data.reviewDate??''))||Infinity));
if(signatureReview?.data.status==='PASS'&&signatureRegression){delete confirmedFindings['DEBUG-03'];delete confirmedFindings['STO-13'];extraEvidence.set('DEBUG-03',[signatureRegression]);}
for(const [id,checks] of Object.entries(supplements)){
  const checked:Evidence[]=[];
  for(const check of checks){const modified=(await stat(check.source)).mtimeMs;const hit=linked(check.id??id).find(e=>e.source===check.source&&e.title.includes(check.title)&&e.state==='PASS'&&e.time>=modified);if(hit)checked.push(hit);}
  if(checked.length===checks.length){delete gaps[id];extraEvidence.set(id,checked);}
}
const link=(path:string,label=path)=>`[${label}](${resolve(root,path)})`;
const cell=(value:string)=>value.replaceAll('|','／').replaceAll('\n',' ');
const clean=reports.filter(r=>r.path.startsWith('output/verification/clean-')&&r.data.id==='ENV-05').at(-1);
const cleanSteps=(clean?.data.steps??[]) as {command?:string;exitCode?:number;log?:string}[];
const cleanVerified=clean?.data.status==='PASS'&&cleanSteps.length===3&&cleanSteps.every(s=>s.exitCode===0)&&cleanSteps.some(s=>s.command?.includes('--frozen-lockfile'))&&cleanSteps.some(s=>s.command==='pnpm build')&&cleanSteps.some(s=>s.command?.includes('node dist/api/main.js')&&s.command.includes('/api/ready'));
const matrix=cases.map(c=>{
  const matches=[...linked(c.id),...(extraEvidence.get(c.id)??[])],failed=matches.some(e=>e.state==='FAIL'),missing=requirements[c.id].filter(layer=>!matches.some(e=>e.layer===layer&&e.state==='PASS'));
  let status:State=failed?'FAIL':gaps[c.id]||missing.length?'NOT RUN':'PASS';
  let note=gaps[c.id]??(missing.length?`缺少已运行通过的 ${missing.join('／')} 证据；不由其他层推断。`:'已逐条审阅对应测试行为断言；仅限已执行的测试环境和本地 Mock 模型协议。');
  if(c.id.startsWith('LIVE-')){status='BLOCKED';note='未获真实厂商 Key、具体模型、调用次数和费用授权；没有发起收费模型调用。';}
  if(c.id==='STO-06'){status='N/A';note=`采用同源逐次鉴权代理，不签发预签名 URL，故预签名到期机制 N/A。代理退出后读取测试：${matches.some(e=>e.state==='PASS')?'PASS':failed?'FAIL':'NOT RUN'}；最新测试同时断言退出后 Range 401，只有该版本完成运行后才可作为通过证据，不用 N/A 免除鉴权要求。`;}
  if(c.id==='ENV-05'&&cleanVerified){status='PASS';note='新临时目录仅白名单源码和锁文件，无原 node_modules／私密 .env；离线 frozen-lockfile 安装、构建、构建 API 启动与真实 readiness 均退出 0，验证进程已关闭。范围不含空白操作系统或在线 registry 可用性。';}
  if(confirmedFindings[c.id]){status='FAIL';note=confirmedFindings[c.id]+' '+note;}
  if(failed)note='最新相关运行存在失败或 setup 失败，不能使用更早绿灯覆盖。'+note;
  return {...c,status,note,evidence:[...new Set([...matches.flatMap(e=>[e.path,e.source]),...(confirmedFindings[c.id]?['docs/SECURITY-REVIEW.md']:[]),...(c.id==='ENV-05'&&cleanVerified?[clean!.path,...cleanSteps.flatMap(s=>s.log?[s.log]:[])]:[])])]};
});

const fingerprintFiles=[...(await walk('apps')),...(await walk('packages')),'package.json','pnpm-lock.yaml','pnpm-workspace.yaml','tsconfig.json'].filter(p=>/\.(tsx?|css|html|json|sql|yaml)$/.test(p)).sort();
const fingerprint=createHash('sha256');for(const p of fingerprintFiles){fingerprint.update(p);fingerprint.update(await readFile(p));}
const runtimeFingerprint=fingerprint.digest('hex'),lockSha256=createHash('sha256').update(await readFile('pnpm-lock.yaml')).digest('hex');
const now=new Date().toISOString(),counts=matrix.reduce<Record<State,number>>((acc,row)=>{acc[row.status]++;return acc;},{PASS:0,FAIL:0,BLOCKED:0,'NOT RUN':0,'N/A':0});
const selected=[...new Set(evidence.map(e=>e.path))];
const additional=[...reports.filter(r=>r.path.startsWith('output/verification/')&&r.path.endsWith('/results.json')).slice(-4),...['output/performance/','output/security/secrets-','output/live/','output/ops/','output/verification/regression-','output/playwright/build-smoke-'].map(prefix=>latest(prefix)).filter((r):r is Report=>Boolean(r)),...reports.filter(r=>r.path.startsWith('output/storage/legacy-inventory-')||r.path.startsWith('output/security/')&&r.path.includes('-review-'))];
function commandSummary(r:Report){
  const checks=(r.data.checks??r.data.steps??r.data.runs) as {command?:string;exitCode?:number;status?:string}[]|undefined;
  if(Array.isArray(checks))return checks.filter(c=>typeof c.command==='string').map(c=>`${c.command}：退出码 ${c.exitCode??'未记录'}${c.status?'／'+c.status:''}`).join('；');
  return typeof r.data.status==='string'?r.data.status:typeof r.data.state==='string'?r.data.state:'状态／分项见原始报告';
}
const testRows=([...suites]).map(([source,entries])=>`| ${cell(source)} | ${entries.filter(e=>e.state==='PASS').length} | ${entries.filter(e=>e.state==='FAIL').length} | ${entries.filter(e=>e.state==='NOT RUN').length} | ${link(entries[0].path)} |`).join('\n');
const report=`# AI Studio V1 实际验收报告\n\n生成时间（UTC）：${now}。报告由 \`pnpm report\` 从已有证据生成，不会运行测试、调用厂商、连接私密配置或更改服务器。\n\n## 结论\n\n**未完成 V1 验收，不允许据此宣称可正式发布。** 原 80 项与新增 MinIO 14 项全部保留：PASS ${counts.PASS}，FAIL ${counts.FAIL}，BLOCKED ${counts.BLOCKED}，NOT RUN ${counts['NOT RUN']}，N/A ${counts['N/A']}。部分子场景通过不等于整项通过；缺少必要断言记 NOT RUN，已运行失败记 FAIL。真实 MinIO 不等于真实模型联调。\n\n## 版本与条件\n\n- 当前代码没有可引用的 Git commit；本报告运行时代码 SHA-256：\`${runtimeFingerprint}\`。此指纹为报告生成时快照，各测试自己的运行时指纹／时间以原始报告为准，不冒充同一版本。\n- 锁文件 SHA-256：\`${lockSha256}\`；Node：${process.version}；pnpm 10.32.0，Playwright 1.63.0；实际浏览器版本见构建浏览器 smoke 报告。\n- MySQL 与 Redis 使用私密配置中的独立测试数据目标和项目测试前缀；真实连接信息不进入报告。正式生产 TLS 不在本轮通过范围。\n- MinIO：已确认 HTTP S3 API 32809、私有 studio 桶；仅批准本轮 test/accounts/<内部测试账号 ID>/，不改用户、策略、生命周期、不清桶。代理按账号＋workspace＋持久业务 session 每次鉴权，使用数据库保存的 Key。\n- 对象日期使用资产创建时 Asia/Shanghai 分区，数据库 UTC；原本地文件保留、迁移待确认，见 ${link('docs/STORAGE.md')}。\n- 模型全部采用明确标识的本地 Mock HTTP 厂商。真实厂商三项 BLOCKED，不伪造外部 compatibility 或 usage。\n\n## 最新分层执行证据\n\n同一测试文件采用最后写完的报告；失败、setup 失败和跳过不会被更早 PASS 覆盖。以下为测试数量，不是 94 项业务验收数量；标题只是索引，完整性另经过人工断言审阅。\n\n| 测试文件 | PASS | FAIL | NOT RUN | 最新原始报告 |\n|---|---:|---:|---:|---|\n${testRows}\n\n## 运维、安全、性能与历史报告\n\n${additional.map(r=>'- '+link(r.path)).join('\n')}\n\n保留 output 下所有历史失败和 Trace。不能把 retries 后通过视为稳定；三轮确定性完整回归是否满足，需要对应各层三次完整运行及相同代码证据。性能报告仅建立受控 20 并发基线，不是生产 SLA 或浏览器长期无泄漏证明。\n\n## 原 80 项＋新增 14 项逐条矩阵\n\n| ID | 优先级 | 场景 | 状态 | 已验证与缺口 | 证据 |\n|---|---|---|---|---|---|\n${matrix.map(r=>`| ${r.id} | ${r.priority} | ${cell(r.scenario)} | ${r.status} | ${cell(r.note)} | ${r.evidence.length?r.evidence.map(p=>link(p)).join('<br>'):'无对应已完成运行证据'} |`).join('\n')}\n\n## 未完成事项与发布边界\n\n见 ${link('docs/KNOWN-ISSUES.md')}。真实厂商、生产专用凭据／TLS、视频封面、配额、分片故障恢复及矩阵所列缺口均不自动延期或缩小范围。没有用户批准，不推送 Git、不创建 PR、不发布公网、不批量迁移历史资产。\n\n## 重新生成\n\n执行 \`pnpm report\`；补测后还必须审阅 scripts/report.ts 中 gaps 与 requirements，不能直接清空缺口表追求 PASS。本报告保守展示当前证据，不能代替业务验收签字。\n`;
const rendered=report.replace('HTTP S3 API 32809、私有 studio 桶','HTTP S3 API 32809、要求保持私有的 studio 桶（匿名 S3 直读证据见 STO-05）').replace('\n\n保留 output 下所有历史失败和 Trace。',`\n\n| 验证记录 | 命令、退出码与状态 |\n|---|---|\n${additional.map(r=>`| ${link(r.path)} | ${cell(commandSummary(r))} |`).join('\n')}\n\n保留 output 下所有历史失败和 Trace。`);
await mkdir('docs',{recursive:true});await writeFile('docs/ACCEPTANCE-REPORT.md',rendered.replace('视频封面、配额、分片故障恢复','视频封面、失败缓存配额、分片故障恢复'));
const directory=`output/acceptance/${now.replace(/[:.]/g,'-')}`;await mkdir(directory,{recursive:true});
await writeFile(`${directory}/results.json`,JSON.stringify({createdAt:now,runtimeFingerprint,lockSha256,counts,selectedReports:selected,additionalReports:additional.map(r=>r.path),cases:matrix},null,2)+'\n');
console.log(`验收矩阵已更新：94 项，PASS ${counts.PASS}，FAIL ${counts.FAIL}，BLOCKED ${counts.BLOCKED}，NOT RUN ${counts['NOT RUN']}，N/A ${counts['N/A']}。这不是发布通过声明。`);
