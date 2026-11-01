
/* Skill package authoring. Imported content is data: never evaluated or executed.
 * Built-in checks cover paths, required metadata and local references, NOT a complete
 * YAML validator or a Python runtime. All files remain inside a virtual package. */
const SP_LIMITS={files:200,fileBytes:2*1024*1024,packageBytes:8*1024*1024,zipBytes:8*1024*1024,pathLength:240};
const SP={session:null,aux:null,pendingImport:null,importScope:'package',importBase:'',fileQuery:'',examples:SP_EXAMPLES};
const spOwn=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
const spSize=t=>new TextEncoder().encode(String(t)).length;
const spBytesLabel=n=>n>=1048576?(n/1048576).toFixed(1)+' MB':n>=1024?(n/1024).toFixed(1)+' KB':n+' B';
const spNameValid=n=>/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(n)&&n.length<=64;
const spExt=p=>(p.split('/').pop().split('.').pop()||'').toLowerCase();
const spLanguage=p=>({py:'python',js:'javascript',mjs:'javascript',json:'json',md:'markdown',yaml:'yaml',yml:'yaml',html:'markup',xml:'markup',css:'css',sh:'bash',txt:'text',csv:'text'})[spExt(p)]||'text';
const spMime=p=>({png:'image/png',jpg:'image/jpeg',jpeg:'image/jpeg',gif:'image/gif',webp:'image/webp',json:'application/json',md:'text/markdown',py:'text/x-python',txt:'text/plain',csv:'text/csv',pdf:'application/pdf'})[spExt(p)]||'application/octet-stream';
function spTextFile(path,content){return {path,content:String(content),encoding:'utf8',mime:spMime(path),size:spSize(content)};}
function spPath(path,isDirectory=false){
 if(typeof path!=='string'||!path||path.length>SP_LIMITS.pathLength)throw Error('路径不能为空，且最多 240 个字符。');
 if(path!==path.trim()||/[\\\x00-\x1f\x7f]/.test(path)||path.startsWith('/')||/^[a-zA-Z]:/.test(path))throw Error('请使用包内相对路径，不允许绝对路径、反斜线或控制字符。');
 const clean=isDirectory?path.replace(/\/$/,''):path;
 if(clean.split('/').some(s=>!s||s==='.'||s==='..'||/[<>:"|?*]/.test(s)||/[. ]$/.test(s)||/^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(s)))throw Error('路径中有无效目录名；不允许 ..、空层级或系统保留名称。');
 return clean;
}
function spBaseMetadata(raw){
 const text=String(raw).replace(/^\uFEFF/,'').replace(/\r\n/g,'\n');
 const match=text.match(/^---[ \t]*\n([\s\S]*?)\n---[ \t]*(?:\n|$)/);
 if(!match)return {values:{},body:text,front:'',error:'SKILL.md 需要以 YAML frontmatter（---）开头。'};
 const values={},lines=match[1].split('\n'),seen=new Set();let error='';
 for(let i=0;i<lines.length;i++){
  const m=lines[i].match(/^([A-Za-z][\w-]*):(?:[ \t]+(.*)|[ \t]*)$/);if(!m)continue;
  const key=m[1];if(seen.has(key)){error='重复的 frontmatter 字段：'+key;break;}seen.add(key);
  let v=(m[2]||'').trim();
  if(/^[|>][+-]?$/.test(v)){
   const fold=v[0]==='>',parts=[];while(i+1<lines.length&&(/^[ \t]/.test(lines[i+1])||lines[i+1]==='')){parts.push(lines[++i].replace(/^[ \t]+/,''));}v=parts.join(fold?' ':'\n').trim();
  }else if(v.startsWith('"')){try{v=JSON.parse(v);}catch{error='字段 '+key+' 的双引号字符串格式无法识别。';break;}}
  else if(v.startsWith("'")){if(!v.endsWith("'")){error='字段 '+key+' 的单引号未闭合。';break;}v=v.slice(1,-1).replace(/''/g,"'");}
  else v=v.replace(/\s+#.*$/,'').trim();
  values[key]=v;
 }
 return {values,body:text.slice(match[0].length),front:match[1],error};
}
function spSetHeader(text,updates){
 let t=String(text).replace(/^\uFEFF/,'').replace(/\r\n/g,'\n');const m=t.match(/^---[ \t]*\n([\s\S]*?)\n---[ \t]*(?:\n|$)/);
 if(!m)return '---\n'+Object.entries(updates).map(([k,v])=>k+': '+JSON.stringify(v)).join('\n')+'\n---\n\n'+t;
 const lines=m[1].split('\n');for(const [key,v] of Object.entries(updates)){
  const at=lines.findIndex(l=>l.startsWith(key+':'));const replacement=key+': '+JSON.stringify(v);
  if(at<0)lines.push(replacement);else{let end=at+1;if(/:\s*[|>][+-]?\s*$/.test(lines[at]))while(end<lines.length&&(/^[ \t]/.test(lines[end])||!lines[end]))end++;lines.splice(at,end-at,replacement);}
 }
 return '---\n'+lines.join('\n')+'\n---\n'+t.slice(m[0].length);
}
function spNormalize(skill){
 const out=clone(skill);out.directories=Array.isArray(out.directories)?[...new Set(out.directories)]:[];
 if(!Array.isArray(out.files)){
  let txt=out.text||'# '+out.name+'\n';if(!/^\uFEFF?---\s*\n/.test(txt))txt=spSetHeader(txt,{name:out.name,description:out.desc||'填写任务与适用场景。'});
  out.files=[spTextFile('SKILL.md',txt)];
 }
 out.files=out.files.map(f=>({...f,size:f.encoding==='base64'?Math.floor(f.content.length*3/4)-(f.content.endsWith('==')?2:f.content.endsWith('=')?1:0):spSize(f.content)}));
 const set=new Set(out.directories);for(const f of out.files){const parts=f.path.split('/');parts.pop();while(parts.length){set.add(parts.join('/'));parts.pop();}}
 out.directories=[...set].sort();out.text=out.files.find(f=>f.path==='SKILL.md')?.content||out.text||'';return out;
}
function spFromExample(ex,name=ex.name){
 const files=Object.entries(ex.files).map(([p,t])=>spTextFile(p,p==='SKILL.md'?spSetHeader(t,{name}):t));
 return spNormalize({id:hbUid('skill'),name,desc:spBaseMetadata(files[0].content).values.description||ex.desc,version:1,status:'草稿',updated:timeLocal(),text:files[0].content,files,directories:clone(ex.directories),source:'内置示例 · Mock'});
}
function spEnsure(){
 S.data.skills=S.data.skills.map(spNormalize);
 if(!S.data.skillPackageExamplesAdded){
  for(const ex of SP_EXAMPLES.filter(e=>e.id!=='standard'))if(!S.data.skills.some(s=>s.name===ex.name))S.data.skills.push(spFromExample(ex));
  S.data.skillPackageExamplesAdded=true;
 }
 // Migrate only Skill authoring records, never frozen release snapshots.
 S.committed.skills=clone(S.data.skills);S.committed.skillPackageExamplesAdded=S.data.skillPackageExamplesAdded;
 if(typeof HB!=='undefined')HB.stagedSkills=HB.stagedSkills.map(spNormalize);
}
spEnsure();
function spFingerprint(p){return JSON.stringify({name:p.name,desc:p.desc,files:p.files,directories:p.directories});}
function spSession(pkg,context='library',extra={}){
 const working=spNormalize(pkg);return {context,working,base:clone(working),dirty:false,selected:'SKILL.md',open:['SKILL.md'],closed:new Set(),changed:new Set(),mode:'代码',checks:null,checksShown:false,...extra};
}
function spCurrent(){return SP.session?.working;}
function spCurrentFile(){return spCurrent()?.files.find(f=>f.path===SP.session.selected);}
function spMark(path=''){
 const se=SP.session;if(!se)return;se.dirty=spFingerprint(se.working)!==spFingerprint(se.base);if(path)se.changed.add(path);
 if(se.context==='library'){if(se.dirty)dirty('skill-package');else{S.dirtyDomains.delete('skill-package');S.dirty=S.dirtyDomains.size>0;}}
 se.checks=null;spChrome();
 if(se.checksShown)document.querySelectorAll('.sp-check-panel').forEach(el=>el.innerHTML='<div class="sp-check-head"><strong>结构检查</strong>'+badge('内容已变更')+ib('close','sp-check-close','收起结构检查')+'</div>'+spCheckHTML([{kind:'info',title:'内容已修改，请重新校验。'}]));
}
function spChrome(){
 const se=SP.session;if(!se)return;document.querySelectorAll('[data-sp-dirty]').forEach(el=>{el.textContent=se.dirty?'未保存修改':'已保存';el.className=se.dirty?'badge warn':'badge';});
 document.querySelectorAll('[data-sp-save]').forEach(el=>el.disabled=se.readonly||(!se.dirty&&se.context==='library'));
 document.querySelectorAll('[data-sp-current-size]').forEach(el=>el.textContent=spBytesLabel(spCurrentFile()?.size||0));
}
function spChecks(pkg){
 const items=[],add=(kind,title,detail='')=>items.push({kind,title,detail});const required=pkg.files.find(f=>f.path==='SKILL.md');
 if(!required||required.encoding!=='utf8')add('error','缺少根目录 SKILL.md','必须提供 UTF-8 编码的 SKILL.md。');else{
  const m=spBaseMetadata(required.content);if(m.error)add('error',m.error,'SKILL.md');else{
   add('ok','已识别 frontmatter 和 Markdown 正文','SKILL.md');
   if(!spNameValid(m.values.name||''))add('error','name 格式不正确','本原型接受 1–64 位小写英文字母、数字和单连字符。');
   else if(m.values.name!==pkg.name)add('error','name 与 Skill 目录名不一致',`元数据：${m.values.name}；目录：${pkg.name}。可在「元数据」中修改目录名。`);
   else add('ok','name 与 Skill 目录名一致',pkg.name);
   if(typeof m.values.description!=='string'||!m.values.description.trim()||m.values.description.length>1024)add('error','description 必须为 1–1024 个字符','填写具体任务及适用场景。');else add('ok','description 已填写');
   if(!m.body.trim())add('warn','Markdown 指令正文为空','建议补充执行步骤和输出要求。');
   if(m.values.compatibility&&m.values.compatibility.length>500)add('error','compatibility 超过 500 个字符');
  }
 }
 let total=0;const paths=new Set(),dirs=new Set(pkg.directories);let pathError=false;
 for(const f of pkg.files){try{spPath(f.path);if(paths.has(f.path.toLowerCase()))throw Error('存在同路径或仅大小写不同的文件');paths.add(f.path.toLowerCase());if(dirs.has(f.path))throw Error('文件与目录重名');if(f.size>SP_LIMITS.fileBytes)throw Error('文件超过 2 MB');total+=f.size;}catch(e){add('error',f.path,e.message);pathError=true;}}
 for(const d of pkg.directories){try{spPath(d,true);if(pkg.files.some(f=>d===f.path||d.startsWith(f.path+'/')))throw Error('目录位于同名文件之下');}catch(e){add('error',d,e.message);pathError=true;}}
 if(pkg.files.length>SP_LIMITS.files||total>SP_LIMITS.packageBytes)add('error','超过原型包容量限制','最多 200 个文件、解压后共 8 MB。');
 else if(!pathError)add('ok',`${pkg.files.length} 个文件的路径与容量检查通过`,`${spBytesLabel(total)}；可选目录可省略，自定义目录允许保留。`);
 const missing=new Set();for(const f of pkg.files.filter(f=>f.encoding==='utf8'&&spExt(f.path)==='md')){
  for(const m of f.content.matchAll(/\[[^\]]*\]\(([^\s)]+)(?:\s+[^)]*)?\)/g)){
   let path=m[1].split('#')[0];if(!path||/^[a-zA-Z][\w+.-]*:/.test(path))continue;
   try{path=decodeURIComponent(path);}catch{}const base=f.path.split('/').slice(0,-1),parts=path.split('/');for(const part of parts){if(part==='..')base.pop();else if(part&&part!=='.')base.push(part);}path=base.join('/');
   if(!pkg.files.some(x=>x.path===path)&&!dirs.has(path))missing.add(f.path+' → '+path);
  }
 }
 if(missing.size)for(const m of missing)add('warn','相对引用未找到',m);else add('ok','Markdown 相对链接未发现缺失文件');
 add('info','检查范围：目录、必填元数据和相对链接','不等于完整 YAML / Python 语法、安全或运行验证；脚本未执行。');return items;
}
function spCheckHTML(items){return `<div class="sp-check-list">${items.map(x=>`<div class="sp-check-item ${x.kind}">${icon(x.kind==='ok'?'circlecheck':x.kind==='info'?'info':'warning')}<div>${esc(x.title)}${x.detail?`<small>${esc(x.detail)}</small>`:''}</div></div>`).join('')}</div>`;}
function spFileMark(f){const ex=spExt(f.path);return `<span class="sp-file-badge ${ex==='py'?'py':ex==='md'?'md':''}">${ex==='py'?'PY':ex==='md'?'M↓':ex==='json'?'{}':f.encoding==='base64'?'BIN':ex.toUpperCase().slice(0,3)}</span>`;}
function spTreeHTML(pkg,se,parent='',depth=0){
 const direct=p=>p.split('/').slice(0,-1).join('/')===parent;
 const rank=d=>({scripts:0,references:1,assets:2})[d]??3;
 const ds=pkg.directories.filter(d=>direct(d)).sort((a,b)=>parent?a.localeCompare(b):rank(a)-rank(b)||a.localeCompare(b)),fs=pkg.files.filter(f=>direct(f.path)).sort((a,b)=>a.path==='SKILL.md'?-1:b.path==='SKILL.md'?1:a.path.localeCompare(b.path));
 const fileHTML=f=>`<li class="sp-tree-row ${se.selected===f.path?'is-active':''}" style="--depth:${depth}"><button class="sp-tree-item" data-action="sp-file-select" data-path="${esc(f.path)}" aria-label="打开 ${esc(f.path)}" ${se.selected===f.path?'aria-current="true"':''}>${spFileMark(f)}<span class="sp-name">${esc(f.path.split('/').pop())}</span>${se.changed.has(f.path)?'<i class="sp-change-dot" title="已修改"></i>':''}${f.path==='SKILL.md'?'<span class="sp-file-badge">必需</span>':''}</button>${!se.readonly?ib('more','sp-file-menu','文件操作 '+f.path,`data-path="${esc(f.path)}" class="sp-tree-menu"`).replace('class="icon-button"','class="sp-tree-menu"'):''}</li>`;
 const dirsHTML=ds.map(d=>`<li><div class="sp-tree-row" style="--depth:${depth}"><button class="sp-tree-item" data-action="sp-folder-toggle" data-path="${esc(d)}" aria-expanded="${!se.closed.has(d)}">${icon('chevron','sp-chevron'+(se.closed.has(d)?' is-closed':''))}${icon('folder')}<span class="sp-name">${esc(d.split('/').pop())}</span></button>${!se.readonly?ib('more','sp-folder-menu','目录操作 '+d,`data-path="${esc(d)}"`).replace('class="icon-button"','class="sp-tree-menu"'):''}</div>${!se.closed.has(d)?spTreeHTML(pkg,se,d,depth+1):''}</li>`).join('');
 const result=(parent===''?fs.filter(f=>f.path==='SKILL.md').map(fileHTML).join(''):'')+dirsHTML+fs.filter(f=>parent!==''||f.path!=='SKILL.md').map(fileHTML).join('');
 return `<ul class="sp-tree-group" aria-label="${esc(parent||pkg.name)}">${result||`<li class="sp-empty-folder" style="--depth:${depth}">空目录</li>`}</ul>`;
}
function spHighlighted(text,path){const lang=spLanguage(path),grammar=Prism.languages[lang];try{return grammar&&text.length<200000?Prism.highlight(text,grammar,lang):esc(text);}catch{return esc(text);}}
function spMd(raw,path){
 const m=spBaseMetadata(raw);let head='';if(path==='SKILL.md'&&!m.error){head=`<div class="sp-frontmatter">${esc(m.front)}</div>`;raw=m.body;}
 const lines=raw.split('\n');let code=false,buffer=[],out=[];
 const inline=t=>esc(t).replace(/`([^`]+)`/g,'<code>$1</code>').replace(/\*\*(.+?)\*\*/g,'<strong>$1</strong>').replace(/\[([^\]]+)\]\(([^\s)]+)\)/g,(all,label,ref)=>{
  if(/^[a-zA-Z][\w+.-]*:/.test(ref))return label+' <span class="muted">('+ref+')</span>';
  return `<button class="sp-ref-link" data-action="sp-open-ref" data-ref="${ref}" data-from="${esc(path)}">${label}</button>`;
 });
 for(const l of lines){if(l.startsWith('```')){if(code){out.push('<pre><code>'+esc(buffer.join('\n'))+'</code></pre>');buffer=[];}code=!code;continue;}if(code){buffer.push(l);continue;}
  const h=l.match(/^(#{1,4})\s+(.+)$/);if(h)out.push(`<h${h[1].length}>${inline(h[2])}</h${h[1].length}>`);else if(l.trim())out.push('<p>'+inline(l)+'</p>');}
 if(buffer.length)out.push('<pre><code>'+esc(buffer.join('\n'))+'</code></pre>');return head+out.join('');
}
function spEditorHTML(se){
 const pkg=se.working,f=pkg.files.find(f=>f.path===se.selected)||pkg.files[0];if(!f)return '<div class="sp-binary">没有文件</div>';se.selected=f.path;
 const tabs=se.open.filter(p=>pkg.files.some(f=>f.path===p));if(!tabs.includes(f.path))tabs.push(f.path);se.open=tabs;
 let body='';if(f.encoding!=='utf8'){
  const raster=['png','jpg','jpeg','gif','webp'].includes(spExt(f.path));body=`<div class="sp-binary">${raster?`<img src="data:${spMime(f.path)};base64,${f.content}" alt="${esc(f.path)}">`:icon('file')}<strong>${esc(f.path.split('/').pop())}</strong><span>${spBytesLabel(f.size)} · 二进制文件</span>${btn('下载文件','sp-download-file',{icon:'download'})}</div>`;
 }else if(se.mode==='预览'&&spExt(f.path)==='md')body=`<article class="sp-preview">${spMd(f.content,f.path)}</article>`;
 else body=`<div class="sp-editor-frame"><pre class="sp-gutter" aria-hidden="true">${f.content.split('\n').map((_,i)=>i+1).join('\n')}</pre><div class="sp-code-stack"><pre class="sp-highlight" aria-hidden="true"><code>${spHighlighted(f.content+'\n',f.path)}</code></pre><textarea id="sp-code-input" class="sp-code-input" aria-label="编辑 ${esc(f.path)}" spellcheck="false" autocapitalize="off" autocomplete="off" autocorrect="off" wrap="off" ${se.readonly?'readonly':''}>${esc(f.content)}</textarea></div></div>`;
 return `<div class="sp-file-tabs" role="tablist" aria-label="已打开文件">${tabs.map(p=>`<div class="sp-file-tab ${f.path===p?'active':''}"><button role="tab" aria-selected="${f.path===p}" tabindex="${f.path===p?0:-1}" data-action="sp-file-select" data-path="${esc(p)}">${spFileMark(pkg.files.find(f=>f.path===p))}${esc(p.split('/').pop())}${se.changed.has(p)?'<i class="sp-change-dot"></i>':''}</button>${tabs.length>1?ib('close','sp-file-close','关闭标签 '+p,`data-path="${esc(p)}"`).replace('class="icon-button"','class="sp-tab-close"'):''}</div>`).join('')}</div><div class="sp-file-bar"><span class="sp-file-path">${esc(f.path)}</span><span class="grow"></span>${f.encoding==='utf8'&&spExt(f.path)==='md'?`<div class="segment">${['代码','预览'].map(mode=>btn(mode,'sp-editor-mode',{cls:se.mode===mode?'active':'',data:`data-mode="${mode}"`})).join('')}</div>`:''}${!se.readonly?ib('more','sp-file-menu','当前文件操作',`data-path="${esc(f.path)}"`):badge('历史只读')}</div>${body}${se.checksShown?`<section class="sp-check-panel"><div class="sp-check-head"><strong>结构检查</strong>${se.checks?badge(se.checks.some(x=>x.kind==='error')?'需要修正':'基础检查完成',se.checks.some(x=>x.kind==='error')?'error':'ok'):badge('内容已变更')}${ib('close','sp-check-close','收起结构检查')}</div>${spCheckHTML(se.checks||[{kind:'info',title:'内容已修改，请重新校验。'}])}</section>`:''}<footer class="sp-statusbar"><span>${f.encoding==='utf8'?'UTF-8':'Binary'}</span><span>${spLanguage(f.path)==='text'?spExt(f.path).toUpperCase():spLanguage(f.path)}</span><span data-sp-current-size>${spBytesLabel(f.size)}</span><span data-sp-position>Ln 1, Col 1</span><span>${spExt(f.path)==='py'?'脚本未执行':se.readonly?'历史版本只读':'文件修改随 Skill 一起保存'}</span></footer>`;
}
function spWorkspace(se){return `<div class="sp-workspace"><aside class="sp-explorer"><div class="sp-explorer-head"><strong>文件目录</strong>${se.readonly?'':ib('plus','sp-new-file','新建文件')+ib('folder','sp-new-folder','新建文件夹')+ib('upload','sp-import-files','导入文件')}</div><div class="sp-folder-summary">${icon('folder')}<span title="${esc(se.working.name)}">${esc(se.working.name)}/</span></div><nav class="sp-tree" aria-label="Skill 文件目录">${spTreeHTML(se.working,se)}</nav><div class="sp-explorer-foot">${icon('package')}<span>${se.working.files.length} 个文件 · ${se.working.directories.length} 个目录</span></div></aside><section class="sp-edit-zone" aria-label="文件编辑器">${spEditorHTML(se)}</section></div>`;}
function spToolbar(se,modal=false){return `<div class="sp-toolbar ${modal?'sp-editor-modal-tools':''}">${!modal?goBtn('','P13','icon-button','back')+`<span class="sp-identity">${esc(se.working.name)}</span>`:''}${badge('v'+se.working.version)}<span data-sp-dirty class="badge">${se.dirty?'未保存修改':'已保存'}</span><span class="grow"></span><div class="sp-actions">${se.readonly?'':btn('新建 .py','sp-new-python',{icon:'code'})+btn('导入文件','sp-import-files',{icon:'upload'})+btn('元数据','sp-metadata',{cls:'ghost',icon:'sliders'})}${btn('校验结构','sp-validate',{cls:'ghost',icon:'checkfile'})}${!modal?btn('版本','sp-history',{cls:'ghost',icon:'git'}):''}${btn('导出 ZIP','sp-export',{icon:'download'})}${!modal&&!se.readonly?btn('保存新版本','sp-save',{cls:'primary',icon:'check',data:'data-sp-save',disabled:!se.dirty}):''}</div></div>`;}
V.P13=()=>`<div class="sp-toolbar">${search('搜索 Skill 名称、用途或文件…',S.query.P13||'')}${choice('filter-status',S.filters['P13-status']||'全部状态',['全部状态','启用','草稿','归档'],{label:'Skill 状态'})}${choice('filter-packagekind',S.filters['P13-packagekind']||'全部内容',['全部内容','含脚本','仅文档'],{label:'Skill 内容'})}<span class="grow"></span>${btn('示例库','sp-examples',{cls:'ghost',icon:'layers'})}${btn('导入 Skill','import-skill',{icon:'upload'})}${btn('新建 Skill','new-skill',{cls:'primary',icon:'plus'})}</div>${table(['Skill','内容','文件 / 脚本','版本','状态','最近更新','操作'],S.data.skills.map(sk=>{const pkg=spNormalize(sk),scripts=pkg.files.filter(f=>/\.(py|sh|js|mjs)$/i.test(f.path)).length;return {attrs:`data-status="${esc(sk.status)}" data-packagekind="${scripts?'含脚本':'仅文档'}"`,cells:[nameCell(sk.name,sk.desc,'skill','open-skill',`data-id="${esc(sk.id)}"`)+`<span hidden aria-hidden="true">${esc(pkg.files.map(f=>f.path).join(' '))}</span>`,`<span class="sp-kind">${icon(scripts?'code':'book')}${scripts?'指令 + 脚本':'文档指令'}</span>`,`${pkg.files.length} 个文件<span class="subtext">${scripts} 个脚本</span>`,'v'+sk.version,badge(sk.status,sk.status==='启用'?'ok':''),esc(sk.updated),`<div class="sp-table-actions">${btn('编辑','open-skill',{cls:'text-button',data:`data-id="${esc(sk.id)}"`})}${ib('download','sp-export-row','导出 '+sk.name,`data-id="${esc(sk.id)}"`)}</div>`]};}))}${listFooter(S.data.skills.length)}`;
V.P14=()=>{if(!SP.session||SP.session.context!=='library'||SP.session.working.id!==S.skill)SP.session=spSession(activeSkill());return spToolbar(SP.session)+spWorkspace(SP.session);};
function spDraw(){const se=SP.session;if(!se)return;if(se.context==='library')render();else{const root=$('#sp-editor-content');if(root)root.innerHTML=spToolbar(se,true)+spWorkspace(se);spChrome();}}
function spRefreshCode(input){const f=spCurrentFile();if(!f)return;f.content=input.value;f.size=spSize(f.content);if(f.path==='SKILL.md')spCurrent().text=f.content;spMark(f.path);const wrap=input.closest('.sp-editor-frame');$('.sp-highlight code',wrap).innerHTML=spHighlighted(f.content+'\n',f.path);$('.sp-gutter',wrap).textContent=f.content.split('\n').map((_,i)=>i+1).join('\n');spSyncScroll(input);spPosition(input);}
function spSyncScroll(input){const wrap=input.closest('.sp-editor-frame');if(!wrap)return;const pre=$('.sp-highlight',wrap),gutter=$('.sp-gutter',wrap);pre.scrollTop=input.scrollTop;pre.scrollLeft=input.scrollLeft;gutter.scrollTop=input.scrollTop;}
function spPosition(input){const before=input.value.slice(0,input.selectionStart),lines=before.split('\n');document.querySelectorAll('[data-sp-position]').forEach(el=>el.textContent=`Ln ${lines.length}, Col ${lines.at(-1).length+1}`);}
/* Auxiliary dialogs retain the underlying file editor and draft. */
document.body.insertAdjacentHTML('beforeend',`<dialog id="sp-dialog" aria-labelledby="sp-dialog-title"><header class="modal-head"><h2 id="sp-dialog-title"></h2>${ib('close','sp-aux-close','关闭')}</header><div class="modal-body" id="sp-dialog-body"></div><footer class="modal-foot" id="sp-dialog-foot"></footer></dialog><dialog id="sp-editor-dialog" aria-labelledby="sp-editor-title"><header class="modal-head"><h2 id="sp-editor-title"></h2>${ib('close','sp-editor-close','关闭 Skill 编辑器')}</header><div class="modal-body" id="sp-editor-content"></div><footer class="modal-foot" id="sp-editor-foot"></footer></dialog><input type="file" id="sp-zip-input" accept=".zip,application/zip" hidden><input type="file" id="sp-directory-input" webkitdirectory multiple hidden><input type="file" id="sp-files-input" multiple hidden>`);
function spAux(title,body,footer,kind,wide=false){
 const d=$('#sp-dialog'),was=d.open;const restore=was?SP.aux?.restore:document.activeElement;
 SP.aux={kind,changed:false,restore,footer};$('#sp-dialog-title').textContent=title;$('#sp-dialog-body').innerHTML=body+'<p class="sp-dialog-error" id="sp-dialog-error" role="alert" hidden></p>';$('#sp-dialog-foot').innerHTML=footer;d.className=wide?'sp-wide':'';
 if(!was)d.showModal();requestAnimationFrame(()=>($('#sp-dialog-body input:not([type=radio]):not([type=file]),#sp-dialog-body textarea')||$('#sp-dialog-foot button'))?.focus());
}
function spAuxError(message){const e=$('#sp-dialog-error');if(e){e.hidden=false;e.textContent=message;}else notify(message);}
function spAuxClose(force=false){if(SP.aux?.changed&&!force){$('#sp-dialog-foot').innerHTML='<span class="sp-dialog-footnote">尚有未提交的内容。</span>'+btn('继续编辑','sp-aux-keep')+btn('放弃并关闭','sp-aux-discard',{cls:'danger-button'});return;}const restore=SP.aux?.restore;$('#sp-dialog').close();SP.aux=null;SP.pendingImport=null;if(restore?.isConnected)restore.focus();}
function spEditorModal(){const se=SP.session;$('#sp-editor-title').textContent=se.readonly?'历史版本 · '+se.working.name+' · v'+se.working.version:'编辑 Skill · '+se.working.name;$('#sp-editor-content').innerHTML=spToolbar(se,true)+spWorkspace(se);$('#sp-editor-foot').innerHTML=se.readonly?btn('关闭','sp-editor-close'):'<span class="sp-dialog-footnote">保存到当前 Agent 草稿，不覆盖共享 Skill。</span>'+btn('取消','sp-editor-close')+btn('保存到当前草稿','sp-save',{cls:'primary',data:'data-sp-save'});$('#sp-editor-dialog').showModal();spChrome();}
function spEditorClose(force=false){const se=SP.session;if(se?.dirty&&!force){spAux('关闭 Skill 编辑器','<p class="sp-danger-summary">有未保存的文件修改。关闭后将放弃这些修改。</p>',btn('继续编辑','sp-aux-close')+btn('放弃修改','sp-editor-discard',{cls:'danger-button'}),'editor-discard');return;}$('#sp-editor-dialog').close();const restore=se?.returnSession;SP.session=restore||null;if(se?.context==='builder')hbDraw();}
$('#sp-dialog').addEventListener('cancel',e=>{e.preventDefault();spAuxClose();});$('#sp-editor-dialog').addEventListener('cancel',e=>{e.preventDefault();spEditorClose();});
function spSelect(path){const focusTree=document.activeElement?.closest('.sp-tree'),focusTab=document.activeElement?.closest('.sp-file-tabs');const se=SP.session;if(!se?.working.files.some(f=>f.path===path))return;se.selected=path;se.mode='代码';if(!se.open.includes(path))se.open.push(path);const dirs=path.split('/');dirs.pop();while(dirs.length){se.closed.delete(dirs.join('/'));dirs.pop();}spDraw();if(focusTree||focusTab){const area=focusTree?'.sp-tree':'.sp-file-tabs';$(area+' [data-action="sp-file-select"][data-path="'+CSS.escape(path)+'"]')?.focus({preventScroll:true});}}
function spOpenSkill(id){const sk=S.data.skills.find(x=>x.id===id);if(!sk)return;guardNavigation('P14',()=>{SP.session=spSession(sk);S.skill=id;actualNavigate('P14');});}
function spTemplateText(name,desc){return spSetHeader(SP_EXAMPLES.find(x=>x.id==='standard').files['SKILL.md'],{name,description:desc});}
function spUniqueName(base){base=base.replace(/[^a-z0-9-]/g,'-').replace(/-+/g,'-').replace(/^-|-$/g,'').slice(0,54)||'new-skill';const all=[...S.data.skills,...HB.stagedSkills];if(!all.some(x=>x.name===base))return base;for(let i=2;i<9999;i++)if(!all.some(x=>x.name===base+'-'+i))return base+'-'+i;return base+'-'+Date.now().toString(36);}
function spNew(context='library'){
 if(context==='library'&&S.dirty){guardNavigation('P13',()=>spNew(context));return;}
 const name=spUniqueName('new-skill');
 spAux('新建 Skill',field('目录名称','sp-new-name',name,{required:true,placeholder:'例如：order-status-parser',help:'小写英文字母、数字和连字符；与 SKILL.md 的 name 一致。'})+field('用途与触发场景','sp-new-desc','',{required:true,area:true,rows:2,placeholder:'说明这个 Skill 做什么、什么时候使用。'})+`<div class="field-label">初始结构</div><div class="sp-options">${[['standard','标准目录','SKILL.md + 可选空目录'],['minimal','仅 SKILL.md','不创建可选目录'],['python','Python 示例','包含脚本、文档、资源和测试']].map(([v,l,h],i)=>`<label class="sp-option"><input type="radio" name="sp-create-template" value="${v}" ${!i?'checked':''}><span><strong>${l}</strong><small>${h}</small></span></label>`).join('')}</div><pre class="sp-tree-preview" id="sp-new-tree">SKILL.md\nscripts/\nreferences/\nassets/</pre>`,btn('取消','sp-aux-close')+btn('创建并编辑','sp-create-confirm',{cls:'primary',data:`data-context="${context}"`}),context==='builder'?'create-builder':'create-library');
}
function spCreateConfirm(context){
 const name=val('sp-new-name').trim(),desc=val('sp-new-desc').trim(),type=$('input[name="sp-create-template"]:checked')?.value;
 if(!spNameValid(name))return spAuxError('目录名称需要 1–64 位小写英文字母、数字和单连字符。');if(!desc||desc.length>1024)return spAuxError('用途与触发场景需要 1–1024 个字符。');if([...S.data.skills,...HB.stagedSkills].some(s=>s.name===name))return spAuxError('同名 Skill 已存在，请更换目录名称。');
 let pkg;if(type==='python')pkg=spFromExample(SP_EXAMPLES[0],name);else pkg=spNormalize({id:hbUid('skill'),name,desc,version:1,status:'草稿',updated:timeLocal(),text:spTemplateText(name,desc),directories:type==='minimal'?[]:['scripts','references','assets']});
 const f=pkg.files.find(f=>f.path==='SKILL.md');f.content=spSetHeader(f.content,{name,description:desc});f.size=spSize(f.content);pkg.text=f.content;pkg.desc=desc;pkg.source='本地创建';spAuxClose(true);
 if(context==='builder'){SP.session=spSession(pkg,'builder',{isNew:true});SP.session.dirty=true;spEditorModal();}
 else{S.data.skills.push(pkg);commit();S.query.P13='';S.filters['P13-status']='全部状态';spOpenSkill(pkg.id);notify('Skill 已创建，未执行任何脚本。');}
}
function spExamples(){spAux('导入示例',`<div class="sp-example-grid">${SP_EXAMPLES.map(ex=>`<article class="sp-example">${icon(ex.icon)}<h3>${esc(ex.label)}</h3><p>${esc(ex.desc)}</p><pre class="sp-tree-preview">${esc(ex.id==='python-order'?'SKILL.md\nscripts/parse_order.py\nreferences/FIELDS.md\nassets/\n  order.example.json\n  response-template.json\ntests/test_parse_order.py':ex.id==='reference'?'SKILL.md\nreferences/\n  CITATIONS.md':'SKILL.md\nscripts/\nreferences/\nassets/')}</pre><div class="row">${btn('下载 ZIP','sp-example-download',{cls:'ghost',icon:'download',data:`data-id="${ex.id}"`})}${btn('导入示例','sp-example-import',{cls:'primary',data:`data-id="${ex.id}"`})}</div></article>`).join('')}</div>`,btn('关闭','sp-aux-close'),'examples',true);}
const SP_PY_SKELETON=`#!/usr/bin/env python3
"""Read a local JSON file and return a structured result; no network access."""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any


def run(payload: dict[str, Any]) -> dict[str, Any]:
    if not isinstance(payload, dict):
        raise ValueError("Input must be a JSON object")
    # TODO: implement the authorized task here.
    return {"ok": True, "data": payload}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, type=Path)
    args = parser.parse_args()
    try:
        payload = json.loads(args.input.read_text(encoding="utf-8"))
        print(json.dumps(run(payload), ensure_ascii=False, indent=2))
        return 0
    except (OSError, ValueError, TypeError) as exc:
        print(json.dumps({"error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
`;
function spNewFile(type='file',base=''){
 const isDir=type==='folder',isPy=type==='python',path=isDir?(base?base+'/':'')+'new-folder':isPy?'scripts/main.py':(base?base+'/':'')+'notes.md';
 spAux(isDir?'新建文件夹':isPy?'新建 Python 脚本':'新建文件',field('包内相对路径','sp-file-path',path,{required:true,help:isDir?'支持嵌套目录，例如 tests/fixtures。':'支持自定义目录，例如 scripts/utils/format.py。'})+(isPy?`<label class="check-row"><input id="sp-py-template" type="checkbox" checked><span>插入 Python 命令行模板</span></label><pre class="sp-tree-preview">scripts/\n└── main.py</pre>`:''),btn('取消','sp-aux-close')+btn('创建','sp-file-confirm',{cls:'primary',data:`data-type="${type}"`}),isDir?'new-folder':'new-file');
}
function spCheckAvailable(pkg,path,isDir=false,except=''){
 const names=[...pkg.files.map(f=>f.path),...pkg.directories];if(names.some(n=>n!==except&&n.toLowerCase()===path.toLowerCase()))throw Error('该路径已存在（名称不区分大小写）。');
 for(const f of pkg.files)if(f.path!==except&&path.startsWith(f.path+'/'))throw Error('路径的父级是文件，不能在文件下创建子项。');
 if(!isDir&&names.some(n=>n.startsWith(path+'/')&&n!==except))throw Error('该路径已被目录使用。');
}
function spAddParents(pkg,path){const parts=path.split('/');parts.pop();while(parts.length){const d=parts.join('/');if(!pkg.directories.includes(d))pkg.directories.push(d);SP.session?.closed.delete(d);parts.pop();}pkg.directories.sort();}
function spCreateFile(type){try{
 const dir=type==='folder',path=spPath(val('sp-file-path').trim(),dir),pkg=spCurrent();if(type==='python'&&!path.endsWith('.py'))throw Error('Python 脚本文件名需要以 .py 结尾。');spCheckAvailable(pkg,path,dir);
 if(dir){pkg.directories.push(path);spAddParents(pkg,path+'/new');}else{
  if(pkg.files.length>=SP_LIMITS.files)throw Error('当前原型最多支持 200 个文件。');const template=type==='python'&&$('#sp-py-template')?.checked;
  const content=template?SP_PY_SKELETON:spExt(path)==='json'?'{}\n':spExt(path)==='md'?'# '+path.split('/').pop().replace(/\.md$/,'')+'\n\n':'';
  pkg.files.push(spTextFile(path,content));spAddParents(pkg,path);SP.session.selected=path;SP.session.open.push(path);
 }
 spMark(path);spAuxClose(true);spDraw();$('#sp-code-input')?.focus();
 }catch(e){spAuxError(e.message);}}
function spMenu(path,isDir=false){const required=path==='SKILL.md';spAux(path,`<div class="sp-file-actions">${isDir?btn('新建文件','sp-menu-add',{icon:'plus',data:`data-path="${esc(path)}"`})+btn('新建子目录','sp-menu-folder',{icon:'folder',data:`data-path="${esc(path)}"`}):btn('下载文件','sp-menu-download',{icon:'download',data:`data-path="${esc(path)}"`})}${!required?btn('重命名 / 移动','sp-rename',{icon:'edit',data:`data-path="${esc(path)}" data-dir="${isDir}"`})+btn('删除','sp-delete',{cls:'danger-button',icon:'trash',data:`data-path="${esc(path)}" data-dir="${isDir}"`}):badge('根目录必需文件')}</div>`+(required?'<p class="sp-inline-help">SKILL.md 的内容可编辑，文件名和根目录位置保留。</p>':''),btn('关闭','sp-aux-close'),'file-menu');}
function spRename(path,isDir){spAux('重命名 / 移动',field('新路径','sp-rename-path',path,{required:true})+'<p class="sp-inline-help">文件内容中的路径引用不会自动替换；保存前可重新校验。</p>',btn('取消','sp-aux-close')+btn('确定','sp-rename-confirm',{cls:'primary',data:`data-path="${esc(path)}" data-dir="${isDir}"`}),'rename');}
function spRenameConfirm(old,isDir){try{
 if(old==='SKILL.md')throw Error('根目录 SKILL.md 不能移动或改名。');const pkg=spCurrent(),path=spPath(val('sp-rename-path').trim(),isDir);if(path===old){spAuxClose(true);return;}if(isDir&&path.startsWith(old+'/'))throw Error('不能将目录移动到自身内部。');spCheckAvailable(pkg,path,isDir,old);
 const map=p=>(p===old||isDir&&p.startsWith(old+'/'))?path+p.slice(old.length):p;
 const files=pkg.files.map(f=>({...f,path:map(f.path)}));const all=[...files.map(f=>f.path),...pkg.directories.map(map)];if(new Set(all.map(p=>p.toLowerCase())).size!==all.length)throw Error('目标目录存在重名文件。');
 pkg.files=files;pkg.directories=pkg.directories.map(map);spAddParents(pkg,path+(isDir?'/x':''));SP.session.selected=map(SP.session.selected);SP.session.open=SP.session.open.map(map);spMark(path);spAuxClose(true);spDraw();
 }catch(e){spAuxError(e.message);}}
function spDelete(path,isDir){const pkg=spCurrent(),count=pkg.files.filter(f=>f.path===path||isDir&&f.path.startsWith(path+'/')).length;spAux('删除'+(isDir?'目录':'文件'),`<p class="sp-danger-summary">删除 <strong class="mono">${esc(path)}</strong>${isDir?' 及其中 '+count+' 个文件':''}？<br>只修改当前草稿，历史版本保留。</p>`,btn('取消','sp-aux-close')+btn('删除','sp-delete-confirm',{cls:'danger-button',data:`data-path="${esc(path)}" data-dir="${isDir}"`}),'delete');}
function spDeleteConfirm(path,isDir){if(path==='SKILL.md')return spAuxError('SKILL.md 是必需文件，不能删除。');const pkg=spCurrent(),match=p=>p===path||isDir&&p.startsWith(path+'/');pkg.files=pkg.files.filter(f=>!match(f.path));pkg.directories=pkg.directories.filter(d=>!match(d));SP.session.open=SP.session.open.filter(p=>!match(p));if(match(SP.session.selected))SP.session.selected='SKILL.md';spMark(path);spAuxClose(true);spDraw();}
function spMetadata(){const pkg=spCurrent(),m=spBaseMetadata(pkg.files.find(f=>f.path==='SKILL.md')?.content||'');spAux('Skill 元数据',field('目录名称 / name','sp-meta-name',pkg.name,{required:true})+field('description','sp-meta-desc',m.values.description||pkg.desc,{required:true,area:true,rows:3})+field('compatibility（可选）','sp-meta-compat',m.values.compatibility||'',{placeholder:'例如：Requires Python 3.10+; no network access.'})+'<p class="sp-inline-help">只更新以上字段，其他 frontmatter 和指令正文保留。</p>',btn('取消','sp-aux-close')+btn('应用到草稿','sp-metadata-confirm',{cls:'primary'}),'metadata');}
function spMetadataConfirm(){const name=val('sp-meta-name').trim(),desc=val('sp-meta-desc').trim(),compat=val('sp-meta-compat').trim(),pkg=spCurrent();if(!spNameValid(name))return spAuxError('目录名称格式不正确。');if(!desc||desc.length>1024)return spAuxError('description 需要 1–1024 个字符。');if(compat.length>500)return spAuxError('compatibility 最多 500 个字符。');if([...S.data.skills,...HB.stagedSkills].some(s=>s.name===name&&s.id!==pkg.id))return spAuxError('同名 Skill 已存在。');const f=pkg.files.find(f=>f.path==='SKILL.md');if(!f)return spAuxError('需要先提供 SKILL.md。');const updates={name,description:desc};if(compat)updates.compatibility=compat;f.content=spSetHeader(f.content,updates);if(!compat)f.content=f.content.replace(/^compatibility:[^\n]*(?:\n[ \t]+[^\n]*)*\n/m,'');f.size=spSize(f.content);pkg.name=name;pkg.desc=desc;pkg.text=f.content;spMark('SKILL.md');spAuxClose(true);spDraw();}
function spValidate(){const se=SP.session;se.checks=spChecks(se.working);se.checksShown=true;spDraw();return !se.checks.some(x=>x.kind==='error');}
function spSave(options={}){
 const se=SP.session;if(!se||se.readonly)return false;se.working=spNormalize(se.working);if(!spValidate())return false;
 const pkg=se.working,m=spBaseMetadata(pkg.text);pkg.desc=m.values.description;
 if(S.data.skills.some(s=>s.name===pkg.name&&s.id!==pkg.id)){se.checks.unshift({kind:'error',title:'同名 Skill 已存在',detail:pkg.name});spDraw();return false;}
 if(se.context==='builder'){
  if(!se.dirty&&!se.isNew){spEditorClose(true);return true;}
  const old=se.sourceId?hbSkill(se.sourceId):null;const id=old?.hbLocal?old.id:pkg.id;
  const next={...clone(pkg),id,hbLocal:true,sourceId:old?.sourceId||old?.id||null,status:'草稿',updated:timeLocal(),version:old?.hbLocal?Math.max(1,old.version+(S.data.skills.some(s=>s.id===id)?1:0)):1};
  HB.stagedSkills=HB.stagedSkills.filter(s=>s.id!==id);HB.stagedSkills.push(next);HB.config.skills=[...new Set(HB.config.skills.map(k=>k===se.sourceId?id:k).concat(id))];hbMarkDirty();se.dirty=false;spEditorClose(true);notify('完整 Skill 包已保存到当前 Agent 草稿。');return true;
 }
 const existing=S.data.skills.find(x=>x.id===pkg.id);if(!existing)return false;
 if(existing.version!==se.base.version){se.checks.unshift({kind:'error',title:'资源版本已变化，未覆盖',detail:'请导出当前草稿，重新打开最新版本后合并。'});spDraw();return false;}
 if(!se.dirty){if(!options.silent)notify('没有待保存修改。');return true;}
 S.data.skillHistory[pkg.id]||=[];S.data.skillHistory[pkg.id].push(clone(existing));const next={...clone(pkg),version:existing.version+1,updated:timeLocal()};Object.assign(existing,next);se.working=clone(next);se.base=clone(next);se.dirty=false;se.changed.clear();S.dirtyDomains.delete('skill-package');S.dirty=S.dirtyDomains.size>0;commit();spDraw();if(!options.silent)notify('完整 Skill 包已保存为 v'+next.version+'，历史文件快照保留。');return true;
}
function spDiscard(){const se=SP.session;if(!se)return;se.working=clone(se.base);se.dirty=false;se.changed.clear();se.selected='SKILL.md';se.open=['SKILL.md'];S.dirtyDomains.delete('skill-package');S.dirty=S.dirtyDomains.size>0;}
function spHistory(){const pkg=spCurrent(),versions=[spNormalize(S.data.skills.find(x=>x.id===pkg.id)||pkg),...(S.data.skillHistory[pkg.id]||[]).slice().reverse().map(spNormalize)];SP.historyVersions=versions;spAux('版本与引用',`<div class="sp-history">${versions.map((v,i)=>`<div class="sp-history-row">${icon('package')}<div><strong>v${v.version}${i===0?' · 当前保存版本':''}</strong><small>${v.files.length} 个文件 · ${esc(v.updated||'')}${v.legacy?' · 历史记录':''}</small></div>${btn('查看文件','sp-history-open',{cls:'ghost',data:`data-index="${i}"`})}${btn('导出 ZIP','sp-history-export',{cls:'ghost',icon:'download',data:`data-index="${i}"`})}</div>`).join('')}</div><div class="sp-inline-help">当前应用引用：${esc(S.data.members.filter(m=>m.skills.includes(pkg.id)).map(m=>m.name).join('、')||'无')}。查看历史不会替换当前草稿。</div>`,btn('关闭','sp-aux-close'),'history',true);}
function spOpenBuilderSkill(id){const old=id?hbSkill(id):null;if(!old)return spNew('builder');const pkg=spNormalize(old);if(!old.hbLocal){pkg.name=spUniqueName(pkg.name+'-custom');pkg.id=hbUid('skill');pkg.text=spSetHeader(pkg.text,{name:pkg.name});const f=pkg.files.find(f=>f.path==='SKILL.md');f.content=pkg.text;f.size=spSize(pkg.text);pkg.version=1;}
 SP.session=spSession(pkg,'builder',{sourceId:id,isNew:!old.hbLocal});SP.session.dirty=!old.hbLocal;spEditorModal();}
/* ZIP handling: inspect central directory before decompression; do not allow path
 * traversal, symlinks, encryption, conflicting paths or unbounded payloads. */
function spCheckZipBytes(buffer){
 const data=new Uint8Array(buffer),v=new DataView(buffer);if(data.length>SP_LIMITS.zipBytes)throw Error('ZIP 压缩包最多 8 MB。');let end=-1;
 for(let i=data.length-22;i>=Math.max(0,data.length-65557);i--)if(v.getUint32(i,true)===0x06054b50){end=i;break;}
 if(end<0)throw Error('不是有效的 ZIP 文件。');
 const count=v.getUint16(end+10,true),start=v.getUint32(end+16,true),len=v.getUint32(end+12,true);
 if(v.getUint16(end+4,true)||v.getUint16(end+6,true)||count===65535||start===0xffffffff)throw Error('不支持分卷 ZIP 或 ZIP64。');
 if(count>400||start+len>end)throw Error('压缩包文件过多或目录损坏。');let offset=start,total=0,files=0;const names=new Set();
 for(let i=0;i<count;i++){
  if(offset+46>data.length||v.getUint32(offset,true)!==0x02014b50)throw Error('ZIP 中央目录格式错误。');
  const flags=v.getUint16(offset+8,true),method=v.getUint16(offset+10,true),size=v.getUint32(offset+24,true),nameLen=v.getUint16(offset+28,true),extra=v.getUint16(offset+30,true),comment=v.getUint16(offset+32,true),attrs=v.getUint32(offset+38,true);
  if(offset+46+nameLen+extra+comment>data.length)throw Error('ZIP 文件名越界。');
  const name=new TextDecoder('utf-8',{fatal:true}).decode(data.slice(offset+46,offset+46+nameLen));offset+=46+nameLen+extra+comment;
  if(flags&1)throw Error('不支持加密 ZIP。');if(![0,8].includes(method))throw Error('只支持 Store / Deflate 压缩方式。');if(((attrs>>>16)&0xf000)===0xa000)throw Error('不导入符号链接，请使用真实文件。');
  spPath(name,name.endsWith('/'));if(names.has(name.toLowerCase()))throw Error('ZIP 中存在重复路径：'+name);names.add(name.toLowerCase());
  if(!name.endsWith('/')){files++;total+=size;if(size>SP_LIMITS.fileBytes)throw Error(name+' 超过单文件 2 MB 限制。');}
 }
 if(files>SP_LIMITS.files||total>SP_LIMITS.packageBytes)throw Error('解压后最多 200 个文件、共 8 MB。');return {files,total};
}
function spBase64(bytes){let out='';for(let i=0;i<bytes.length;i+=16384)out+=String.fromCharCode(...bytes.subarray(i,i+16384));return btoa(out);}
function spBytesFile(path,bytes){
 if(bytes.length>SP_LIMITS.fileBytes)throw Error(path+' 超过 2 MB。');let text=null;
 try{text=new TextDecoder('utf-8',{fatal:true}).decode(bytes);if(/\x00/.test(text))text=null;}catch{}
 if(text!==null)return spTextFile(path,text);return {path,content:spBase64(bytes),encoding:'base64',mime:spMime(path),size:bytes.length};
}
async function spReadZip(file){
 const buffer=await file.arrayBuffer();spCheckZipBytes(buffer);const z=await JSZip.loadAsync(buffer,{checkCRC32:true,createFolders:false});const entries=[];
 for(const item of Object.values(z.files)){
  const path=item.unsafeOriginalName||item.name;spPath(path,item.dir);
  if(path.startsWith('__MACOSX/')||path.split('/').pop()==='.DS_Store')continue;
  if(item.dir)entries.push({path:path.replace(/\/$/,''),directory:true});else{const bytes=await item.async('uint8array');entries.push(spBytesFile(path,bytes));}
 }
 return entries;
}
async function spReadFiles(files,directory=false){
 if(files.length>SP_LIMITS.files)throw Error('最多导入 200 个文件。');if([...files].reduce((n,f)=>n+f.size,0)>SP_LIMITS.packageBytes)throw Error('文件总大小最多 8 MB。');const out=[];
 for(const f of files){const path=directory?(f.webkitRelativePath||f.name):f.name;spPath(path);if(path.split('/').pop()==='.DS_Store')continue;out.push(spBytesFile(path,new Uint8Array(await f.arrayBuffer())));}return out;
}
function spEntriesPackage(entries){
 let files=entries.filter(x=>!x.directory),dirs=entries.filter(x=>x.directory).map(x=>x.path);let sourceRoot='';
 if(!files.some(f=>f.path==='SKILL.md')){
  const roots=files.filter(f=>/^[^/]+\/SKILL\.md$/.test(f.path));if(roots.length!==1)throw Error('请选择包含一个根目录 SKILL.md 的 Skill 包。多个 Skill 请分别导入。');sourceRoot=roots[0].path.split('/')[0];
  if(files.some(f=>!f.path.startsWith(sourceRoot+'/')))throw Error('ZIP 根目录中还包含其他文件，请仅保留一个 Skill 目录。');
  files=files.map(f=>({...f,path:f.path.slice(sourceRoot.length+1)}));dirs=dirs.filter(d=>d!==sourceRoot).map(d=>d.startsWith(sourceRoot+'/')?d.slice(sourceRoot.length+1):d);
 }
 const required=files.find(f=>f.path==='SKILL.md');if(!required||required.encoding!=='utf8')throw Error('SKILL.md 必须是 UTF-8 文本文件。');const meta=spBaseMetadata(required.content);if(meta.error)throw Error(meta.error);
 if(!spNameValid(meta.values.name||''))throw Error('SKILL.md 的 name 不符合命名要求。');
 return spNormalize({id:hbUid('skill'),name:meta.values.name,desc:meta.values.description||'',version:1,status:'草稿',updated:timeLocal(),source:'本地导入',sourceRoot,files,directories:dirs,text:required.content});
}
function spImportDialog(scope='package'){
 SP.importScope=scope;SP.pendingImport=null;
 if(scope==='files')SP.importBase=spCurrentFile()?.path.split('/').slice(0,-1).join('/')||'';
 const body=(scope==='files'?field('目标目录','sp-import-base',SP.importBase,{help:'留空为 Skill 根目录，或填写 scripts、references、assets 等目录。'}):'')+`<div class="sp-drop" id="sp-drop-area">${icon('upload')}<strong style="font-size:14px">${scope==='files'?'添加文件到当前 Skill':'导入一个 Skill 包'}</strong><p>${scope==='files'?'支持 .py、.md、.json、图片及其他文件。':'ZIP 或文件夹；必须包含 SKILL.md，其他目录按原结构保留。'}</p><div class="row">${scope==='files'?btn('选择文件','sp-pick-files',{icon:'file',cls:'primary'}):btn('选择 ZIP','sp-pick-zip',{icon:'package',cls:'primary'})}${btn('选择文件夹','sp-pick-directory',{icon:'folder'})}${scope==='package'?btn('导入示例','sp-examples',{cls:'ghost'}):''}</div><p>最多 200 个文件 · 单文件 2 MB · 合计 8 MB</p></div><div id="sp-import-preview"></div>`;
 spAux(scope==='files'?'导入文件':'导入 Skill',body,btn('取消','sp-aux-close')+btn(scope==='files'?'添加到草稿':'确认导入','sp-import-confirm',{cls:'primary',disabled:true}),scope==='files'?'import-files':'import-package',true);
}
function spPreviewImport(pkgOrFiles){
 SP.pendingImport=pkgOrFiles;const scope=SP.importScope;
 const isPkg=scope==='package',pkg=isPkg?pkgOrFiles:null,files=isPkg?pkg.files:pkgOrFiles.filter(x=>!x.directory);
 const checks=isPkg?spChecks(pkg):[];const host=$('#sp-import-preview');if(!host)return;
 host.innerHTML=(isPkg?field('导入后的目录名称','sp-import-name',spUniqueName(pkg.name),{required:true,help:'名称变更会同步更新 SKILL.md 的 name；不覆盖同名 Skill。'}):`<label class="check-row"><input type="checkbox" id="sp-import-overwrite"><span>允许替换当前草稿中的同路径文件</span></label>`)+`<div class="sp-import-summary">${icon('package')}<strong>${files.length} 个文件</strong><span>${spBytesLabel(files.reduce((n,f)=>n+f.size,0))}</span>${isPkg?badge(pkg.source.includes('示例')?'内置示例 · Mock':'本地文件'):''}</div><div class="sp-import-list">${files.map(f=>`<div class="sp-import-row">${icon(spExt(f.path)==='py'?'code':'file')}<span class="mono">${esc(f.path)}</span><span>${spBytesLabel(f.size)}</span></div>`).join('')}</div>`+(checks.some(c=>c.kind==='error')?spCheckHTML(checks.filter(c=>c.kind==='error')):'');
 const errors=checks.some(c=>c.kind==='error');$('#sp-dialog-foot').innerHTML=btn('取消','sp-aux-close')+btn(isPkg?'确认导入':'添加到草稿','sp-import-confirm',{cls:'primary',disabled:errors});SP.aux.footer=$('#sp-dialog-foot').innerHTML;SP.aux.changed=true;$('#sp-dialog-error').hidden=true;
}
async function spLoadImport(input,kind){
 const files=[...input.files];input.value='';if(!files.length)return;const marker=SP.aux;
 try{const entries=kind==='zip'?await spReadZip(files[0]):await spReadFiles(files,kind==='directory');if(SP.aux!==marker)return;if(SP.importScope==='package')spPreviewImport(spEntriesPackage(entries));else spPreviewImport(entries);}
 catch(e){spAuxError(e.message);SP.pendingImport=null;const b=$('[data-action="sp-import-confirm"]',$('#sp-dialog'));if(b)b.disabled=true;}
}
function spImportConfirm(){
 try{if(!SP.pendingImport)throw Error('请先选择文件。');if(SP.importScope==='package'){
  const pkg=clone(SP.pendingImport),name=val('sp-import-name').trim();if(!spNameValid(name))throw Error('目录名称格式不正确。');if(S.data.skills.some(s=>s.name===name))throw Error('同名 Skill 已存在，请更换目录名称。');
  pkg.name=name;const f=pkg.files.find(f=>f.path==='SKILL.md');f.content=spSetHeader(f.content,{name});f.size=spSize(f.content);pkg.text=f.content;pkg.id=hbUid('skill');pkg.updated=timeLocal();
  const checks=spChecks(pkg);if(checks.some(x=>x.kind==='error'))throw Error(checks.filter(x=>x.kind==='error').map(x=>x.title).join('\n'));
  S.data.skills.push(pkg);commit();S.query.P13='';S.filters['P13-status']='全部状态';spAuxClose(true);spOpenSkill(pkg.id);notify('Skill 包已导入，脚本未执行。');
 }else{
  const base=val('sp-import-base').trim();if(base)spPath(base,true);const overwrite=$('#sp-import-overwrite')?.checked,pkg=clone(spCurrent());
  for(const entry of SP.pendingImport){const path=spPath((base?base+'/':'')+entry.path,!!entry.directory);
   if(entry.directory){if(!pkg.directories.includes(path)){spCheckAvailable(pkg,path,true);pkg.directories.push(path);}continue;}
   const old=pkg.files.find(f=>f.path.toLowerCase()===path.toLowerCase());if(old&&!overwrite)throw Error('已有文件：'+path+'。请更换目标目录或明确允许替换。');
   if(old&&old.path!==path)throw Error('存在仅大小写不同的文件：'+path);
   if(!old)spCheckAvailable(pkg,path);const f={...entry,path};if(old)pkg.files[pkg.files.indexOf(old)]=f;else pkg.files.push(f);spAddParents(pkg,path);
  }
  const normalized=spNormalize(pkg);if(normalized.files.length>SP_LIMITS.files||normalized.files.reduce((n,f)=>n+f.size,0)>SP_LIMITS.packageBytes)throw Error('导入后超过 200 个文件或合计 8 MB 限制。');
  SP.session.working=normalized;const added=SP.pendingImport.filter(x=>!x.directory);added.forEach(x=>SP.session.changed.add((base?base+'/':'')+x.path));if(added[0]){SP.session.selected=(base?base+'/':'')+added[0].path;SP.session.open.push(SP.session.selected);}spMark();spAuxClose(true);spDraw();notify('文件已加入当前草稿，请保存新版本。');
 }}catch(e){spAuxError(e.message);}
}
async function spMakeZip(pkg){
 const z=new JSZip(),root=z.folder(pkg.name);for(const d of pkg.directories)root.folder(d);for(const f of pkg.files)root.file(f.path,f.content,{base64:f.encoding==='base64',binary:f.encoding==='base64',createFolders:true});return z.generateAsync({type:'blob',compression:'DEFLATE',compressionOptions:{level:6}});
}
function spBlobDownload(blob,name){const a=document.createElement('a'),url=URL.createObjectURL(blob);a.href=url;a.download=name;a.hidden=true;document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(url),5000);}
async function spExport(pkg=spCurrent()){if(!pkg)return;try{const zip=await spMakeZip(pkg);spBlobDownload(zip,pkg.name+'-v'+pkg.version+'.zip');notify('已生成完整 Skill ZIP 包。');}catch(e){notify('导出失败：'+e.message);}}
function spDownloadFile(path=SP.session?.selected){const f=spCurrent()?.files.find(f=>f.path===path);if(!f)return;const content=f.encoding==='base64'?Uint8Array.from(atob(f.content),x=>x.charCodeAt(0)):f.content;spBlobDownload(new Blob([content],{type:f.mime||spMime(path)}),path.split('/').pop());}
async function spExampleDownload(id){const ex=SP_EXAMPLES.find(x=>x.id===id);if(ex)await spExport(spFromExample(ex));}
function spExampleImport(id){const ex=SP_EXAMPLES.find(x=>x.id===id);if(!ex)return;spImportDialog('package');spPreviewImport(spFromExample(ex));}
/* Shared navigation guards must save the entire package, not only SKILL.md. */
const spOldGuard=guardNavigation;
guardNavigation=function(target,callback){const se=SP.session;if(se?.context==='library'&&se.dirty&&S.page==='P14'){
 SP.pendingNav={target,callback};spAux('保存文件修改','<p class="sp-danger-summary">当前 Skill 存在未保存的文件修改。</p>',btn('继续编辑','sp-aux-close')+btn('放弃并离开','sp-nav-discard',{cls:'danger-button'})+btn('保存并离开','sp-nav-save',{cls:'primary'}),'navigation');return;
 }return spOldGuard(target,callback);};
const spPreviousSaveDraft=saveDraft;saveDraft=function(show=true){if(S.dirtyDomains.has('skill-package'))return spSave({silent:!show});return spPreviousSaveDraft(show);};
const spOriginalDiscard=discardAll;discardAll=function(){if(SP.session?.context==='library'&&SP.session.dirty)spDiscard();return spOriginalDiscard();};
const spPreviousHbSave=hbSave;
hbSave=function(options={}){
 // Resource comparison in the base is extended at build time to include all files.
 HB.stagedSkills=HB.stagedSkills.map(spNormalize);return spPreviousHbSave(options);
};
Object.assign(ACTIONS,{
 'new-skill':()=>spNew(), 'open-skill':el=>spOpenSkill(el.dataset.id),
 'import-skill':()=>{if(S.dirty)guardNavigation('P13',()=>spImportDialog());else spImportDialog();},
 'confirm-import':()=>spImportConfirm(), 'save-skill':()=>spSave(), 'skill-history':()=>spHistory(), 'export-skill':()=>spExport(),
 'sp-examples':()=>{if(S.dirty&&S.page!=='P14')guardNavigation('P13',spExamples);else spExamples();},
 'sp-create-confirm':el=>spCreateConfirm(el.dataset.context),
 'sp-file-select':el=>spSelect(el.dataset.path),
 'sp-folder-toggle':el=>{const se=SP.session,path=el.dataset.path;se.closed.has(path)?se.closed.delete(path):se.closed.add(path);spDraw();},
 'sp-file-close':el=>{const se=SP.session;se.open=se.open.filter(p=>p!==el.dataset.path);if(!se.open.length)se.open=['SKILL.md'];if(se.selected===el.dataset.path)se.selected=se.open.at(-1);spDraw();},
 'sp-editor-mode':el=>{SP.session.mode=el.dataset.mode;spDraw();},
 'sp-new-file':()=>spNewFile(), 'sp-new-python':()=>spNewFile('python'), 'sp-new-folder':()=>spNewFile('folder'),
 'sp-file-confirm':el=>spCreateFile(el.dataset.type),
 'sp-file-menu':el=>spMenu(el.dataset.path), 'sp-folder-menu':el=>spMenu(el.dataset.path,true),
 'sp-menu-add':el=>spNewFile('file',el.dataset.path), 'sp-menu-folder':el=>spNewFile('folder',el.dataset.path),
 'sp-menu-download':el=>spDownloadFile(el.dataset.path), 'sp-download-file':()=>spDownloadFile(),
 'sp-rename':el=>spRename(el.dataset.path,el.dataset.dir==='true'),
 'sp-rename-confirm':el=>spRenameConfirm(el.dataset.path,el.dataset.dir==='true'),
 'sp-delete':el=>spDelete(el.dataset.path,el.dataset.dir==='true'),
 'sp-delete-confirm':el=>spDeleteConfirm(el.dataset.path,el.dataset.dir==='true'),
 'sp-metadata':spMetadata,'sp-metadata-confirm':spMetadataConfirm,
 'sp-validate':spValidate, 'sp-save':()=>spSave(), 'sp-check-close':()=>{SP.session.checksShown=false;spDraw();},
 'sp-aux-close':()=>spAuxClose(), 'sp-aux-discard':()=>spAuxClose(true), 'sp-aux-keep':()=>{$('#sp-dialog-foot').innerHTML=SP.aux.footer;},
 'sp-editor-close':()=>spEditorClose(),'sp-editor-discard':()=>{spAuxClose(true);spEditorClose(true);},
 'sp-nav-save':()=>{const next=SP.pendingNav;if(spSave({silent:true})){SP.pendingNav=null;spAuxClose(true);next.callback();}else spAuxError('请修正结构检查中的错误，当前修改已保留。');},
 'sp-nav-discard':()=>{const next=SP.pendingNav;SP.pendingNav=null;spDiscard();spAuxClose(true);next.callback();},
 'sp-import-files':()=>spImportDialog('files'),
 'sp-pick-zip':()=>$('#sp-zip-input').click(),'sp-pick-directory':()=>$('#sp-directory-input').click(),'sp-pick-files':()=>$('#sp-files-input').click(),
 'sp-import-confirm':spImportConfirm,
 'sp-example-import':el=>spExampleImport(el.dataset.id), 'sp-example-download':el=>spExampleDownload(el.dataset.id),
 'sp-export':()=>spExport(),'sp-export-row':el=>spExport(spNormalize(S.data.skills.find(s=>s.id===el.dataset.id))),
 'sp-history':spHistory,
 'sp-history-open':el=>{const pkg=SP.historyVersions[+el.dataset.index],saved=SP.session;spAuxClose(true);SP.session=spSession(pkg,'history',{readonly:true,returnSession:saved});spEditorModal();},
 'sp-history-export':el=>spExport(SP.historyVersions[+el.dataset.index]),
 'sp-open-ref':el=>{let ref=el.dataset.ref.split('#')[0];try{ref=decodeURIComponent(ref);}catch{}const parts=el.dataset.from.split('/').slice(0,-1);for(const p of ref.split('/')){if(p==='..')parts.pop();else if(p&&p!=='.')parts.push(p);}const path=parts.join('/');if(spCurrent().files.some(f=>f.path===path))spSelect(path);else notify('当前包中没有这个引用文件：'+path);},
 'hb-new-skill':()=>spNew('builder'),'hb-edit-skill':el=>spOpenBuilderSkill(el.dataset.id),'hb-save-skill':()=>spSave()
});
$('#sp-zip-input').addEventListener('change',e=>spLoadImport(e.target,'zip'));$('#sp-files-input').addEventListener('change',e=>spLoadImport(e.target,'files'));$('#sp-directory-input').addEventListener('change',e=>spLoadImport(e.target,'directory'));
document.addEventListener('input',e=>{
 if(e.target.id==='sp-code-input'){spRefreshCode(e.target);return;}
 if(e.target.closest('#sp-dialog')&&SP.aux&&e.target.matches('input,textarea')){SP.aux.changed=true;const error=$('#sp-dialog-error');if(error)error.hidden=true;}
});
document.addEventListener('change',e=>{
 if(e.target.name==='sp-create-template'){const text=e.target.value==='minimal'?'SKILL.md':e.target.value==='python'?'SKILL.md\nscripts/parse_order.py\nreferences/FIELDS.md\nassets/order.example.json\nassets/response-template.json\ntests/test_parse_order.py':'SKILL.md\nscripts/\nreferences/\nassets/';$('#sp-new-tree').textContent=text;if(SP.aux)SP.aux.changed=true;}
});
document.addEventListener('scroll',e=>{if(e.target.id==='sp-code-input')spSyncScroll(e.target);},true);
document.addEventListener('keyup',e=>{if(e.target.id==='sp-code-input')spPosition(e.target);});
document.addEventListener('click',e=>{if(e.target.id==='sp-code-input')spPosition(e.target);});
document.addEventListener('keydown',e=>{
 if(e.target.id==='sp-code-input'){
  if(e.key==='Tab'&&!e.shiftKey&&!e.target.readOnly){e.preventDefault();e.stopPropagation();const start=e.target.selectionStart,end=e.target.selectionEnd;e.target.setRangeText('    ',start,end,'end');spRefreshCode(e.target);}
  if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'){e.preventDefault();spSave();}
 }
 if(e.target.closest('.sp-tree')&&['ArrowDown','ArrowUp','Home','End'].includes(e.key)){
  const buttons=$$('.sp-tree-item',e.target.closest('.sp-tree')),index=buttons.indexOf(e.target);if(index>=0){e.preventDefault();const next=e.key==='Home'?0:e.key==='End'?buttons.length-1:Math.max(0,Math.min(buttons.length-1,index+(e.key==='ArrowDown'?1:-1)));buttons[next]?.focus();}
 }
 // Native dialogs supply modal isolation; explicit wrap keeps focus within visible controls.
 if(e.key==='Tab'&&e.target.id!=='sp-code-input'){
  const d=$('#sp-dialog').open?$('#sp-dialog'):$('#sp-editor-dialog').open?$('#sp-editor-dialog'):null;if(!d)return;
  const all=$$('button:not([disabled]),input:not([disabled]):not([type=hidden]),textarea:not([disabled]),select,[tabindex="0"]',d).filter(el=>el.getClientRects().length);if(!all.length)return;const first=all[0],last=all.at(-1);if(e.shiftKey&&document.activeElement===first){e.preventDefault();last.focus();}else if(!e.shiftKey&&document.activeElement===last){e.preventDefault();first.focus();}
 }
});
for(const event of ['dragover','dragleave','drop'])document.addEventListener(event,e=>{const target=e.target.closest?.('#sp-drop-area');if(!target)return;e.preventDefault();target.classList.toggle('dragging',event==='dragover');if(event==='drop'){
 const files=[...e.dataTransfer.files];if(files.length===1&&files[0].name.toLowerCase().endsWith('.zip')&&SP.importScope==='package')spReadZip(files[0]).then(spEntriesPackage).then(spPreviewImport).catch(err=>spAuxError(err.message));
 else if(SP.importScope==='files')spReadFiles(files).then(spPreviewImport).catch(err=>spAuxError(err.message));else spAuxError('请拖入 ZIP，或使用「选择文件夹」。');
}});
window.addEventListener('beforeunload',e=>{if(SP.session?.dirty){e.preventDefault();e.returnValue='';}});
window.SkillPackages={state:SP,normalize:spNormalize,validate:spChecks,readZip:spReadZip,makeZip:spMakeZip,open:spOpenSkill,examples:SP_EXAMPLES};
render();

