from pathlib import Path
import os, shutil
from playwright.sync_api import sync_playwright
import json, base64, zipfile, io, traceback, time
ROOT=Path(__file__).resolve().parents[1]; HTML=(ROOT/'Agent-Studio-Skills-Package.html').read_text(); REPORT=[]

def click(p,a,**kwargs):p.locator(f'[data-action="{a}"]').filter(**kwargs).first.click() if kwargs else p.locator(f'[data-action="{a}"]').first.click()
def go(p,id):p.evaluate('(id)=>{S.page=id;render()}',id)
def open_sample(p):
 go(p,'P13');p.get_by_role('button',name='order-status-parser',exact=True).click()
def auxclose(p):p.evaluate('spAuxClose(true)')
def make_file(p,path,py=False):
 click(p,'sp-new-python' if py else 'sp-new-file');p.locator('[data-bind="sp-file-path"]').fill(path);click(p,'sp-file-confirm')
def fillcode(p,text):p.locator('#sp-code-input').fill(text)
def save(p):click(p,'sp-save')
def check(p,expr):assert p.evaluate(expr),expr
def wait(p,expr,timeout=5000):
 end=time.monotonic()+timeout/1000
 while time.monotonic()<end:
  if p.evaluate('Boolean('+expr+')'):return
  p.wait_for_timeout(50)
 raise AssertionError('Timeout: '+expr)

def t_list(p):
 go(p,'P13');assert p.locator('#main h1').count()==0
 p.get_by_role('searchbox',name='搜索 Skill 名称、用途或文件…').fill('parse_order.py')
 assert p.locator('.table-wrap tbody tr:visible').count()==1
 p.get_by_role('searchbox',name='搜索 Skill 名称、用途或文件…').fill('不存在');assert p.locator('.table-wrap tbody tr:visible').count()==0
 p.get_by_role('searchbox',name='搜索 Skill 名称、用途或文件…').fill('')
 assert p.locator('.table-wrap tbody tr:visible').count()==5

def t_minimal(p):
 go(p,'P13');click(p,'new-skill');click(p,'sp-create-confirm');assert p.locator('#sp-dialog-error').is_visible()
 p.locator('[data-bind="sp-new-name"]').fill('minimal-test');p.locator('[data-bind="sp-new-desc"]').fill('用于验证最小 Skill 包。')
 p.locator('input[name="sp-create-template"][value="minimal"]').check();click(p,'sp-create-confirm')
 check(p,"spCurrent().files.length===1 && spCurrent().directories.length===0")
 check(p,"!spChecks(spCurrent()).some(x=>x.kind==='error')")

def t_new_python(p):
 open_sample(p);click(p,'sp-new-python');p.locator('[data-bind="sp-file-path"]').fill('../escape.py');click(p,'sp-file-confirm');assert p.locator('#sp-dialog-error').is_visible()
 p.locator('[data-bind="sp-file-path"]').fill('scripts/utils/validate.py');click(p,'sp-file-confirm')
 check(p,"SP.session.selected==='scripts/utils/validate.py' && spCurrent().directories.includes('scripts/utils')")
 assert 'argparse' in p.locator('#sp-code-input').input_value()
 click(p,'sp-new-python');p.locator('[data-bind="sp-file-path"]').fill('scripts/utils/validate.py');click(p,'sp-file-confirm');assert '已存在' in p.locator('#sp-dialog-error').inner_text();auxclose(p)
 fillcode(p,'def validate(data):\n    return {"ok": bool(data)}\n');save(p)
 check(p,"spCurrent().version===2 && !SP.session.dirty")
 check(p,"S.data.skillHistory[spCurrent().id][0].files.length===6")

def t_switch_files(p):
 open_sample(p);p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();fillcode(p,'# changed script\nprint("mock")\n')
 p.get_by_role('button',name='打开 assets/order.example.json',exact=True).click();jsontext=p.locator('#sp-code-input').input_value();assert 'MOCK-1001' in jsontext
 p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();assert 'changed script' in p.locator('#sp-code-input').input_value();save(p)
 check(p,"spCurrent().files.find(f=>f.path==='scripts/parse_order.py').content.includes('changed script')")

def t_rename_delete(p):
 open_sample(p);make_file(p,'tests/notes.md');p.locator('[data-action="sp-file-menu"][data-path="tests/notes.md"]').last.click();click(p,'sp-rename')
 p.locator('[data-bind="sp-rename-path"]').fill('references/notes.md');click(p,'sp-rename-confirm');check(p,"SP.session.selected==='references/notes.md'")
 p.locator('[data-action="sp-file-menu"][data-path="references/notes.md"]').last.click();click(p,'sp-delete');click(p,'sp-delete-confirm');check(p,"!spCurrent().files.some(f=>f.path==='references/notes.md')")
 p.get_by_role('button',name='打开 SKILL.md',exact=True).click();p.locator('[data-action="sp-file-menu"][data-path="SKILL.md"]').last.click();assert p.locator('#sp-dialog [data-action="sp-delete"]').count()==0

def t_metadata(p):
 open_sample(p);click(p,'sp-metadata');p.locator('[data-bind="sp-meta-name"]').fill('renamed-parser');p.locator('[data-bind="sp-meta-desc"]').fill('根据输入校验订单字段。');click(p,'sp-metadata-confirm')
 check(p,"spCurrent().name==='renamed-parser' && spCurrent().text.includes('metadata:')")
 save(p);check(p,"spCurrent().version===2 && spBaseMetadata(spCurrent().text).values.name==='renamed-parser'")
 fillcode(p,'# missing frontmatter');save(p);check(p,"SP.session.dirty && spCurrent().version===2 && SP.session.checks.some(x=>x.kind==='error')")

def t_preview(p):
 open_sample(p);p.locator('[data-action="sp-editor-mode"][data-mode="预览"]').click();assert p.locator('.sp-preview h1').inner_text()=='订单结果校验'
 p.get_by_role('button',name='字段说明',exact=True).click();check(p,"SP.session.selected==='references/FIELDS.md'")

def t_zip_import(p):
 go(p,'P13');click(p,'import-skill');p.locator('#sp-zip-input').set_input_files(ROOT/'examples/order-status-parser.zip')
 wait(p,'SP.pendingImport && SP.pendingImport.files.length===6')
 p.locator('[data-bind="sp-import-name"]').fill('imported-parser');click(p,'sp-import-confirm')
 check(p,"spCurrent().name==='imported-parser' && spCurrent().files.length===6 && spCurrent().directories.includes('tests')")
 assert p.locator('#sp-dialog').is_visible()==False

def t_directory_import(p):
 go(p,'P13');click(p,'import-skill');p.locator('#sp-directory-input').set_input_files(ROOT/'examples/answer-with-evidence')
 wait(p,'SP.pendingImport && SP.pendingImport.files.length===2')
 p.locator('[data-bind="sp-import-name"]').fill('directory-test');click(p,'sp-import-confirm');check(p,"spCurrent().name==='directory-test' && spCurrent().files.some(f=>f.path==='references/CITATIONS.md')")

def t_file_import(p):
 open_sample(p);p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();click(p,'sp-import-files')
 p.locator('#sp-files-input').set_input_files({'name':'helper.py','mimeType':'text/x-python','buffer':b'def helper():\n    return 1\n'})
 wait(p,'Array.isArray(SP.pendingImport) && SP.pendingImport.length===1');click(p,'sp-import-confirm');check(p,"spCurrent().files.some(f=>f.path==='scripts/helper.py')")
 click(p,'sp-import-files');p.locator('#sp-files-input').set_input_files({'name':'helper.py','mimeType':'text/x-python','buffer':b'# replacement\n'})
 wait(p,'Array.isArray(SP.pendingImport)');click(p,'sp-import-confirm');assert '已有文件' in p.locator('#sp-dialog-error').inner_text()
 p.locator('#sp-import-overwrite').check();click(p,'sp-import-confirm');assert p.locator('#sp-code-input').input_value()=='# replacement\n'

def t_binary(p):
 open_sample(p);click(p,'sp-import-files');p.locator('[data-bind="sp-import-base"]').fill('assets')
 data=b'\x00\xFF\x03\x04binary data';p.locator('#sp-files-input').set_input_files({'name':'sample.bin','mimeType':'application/octet-stream','buffer':data})
 wait(p,'Array.isArray(SP.pendingImport)');click(p,'sp-import-confirm');check(p,"spCurrentFile().encoding==='base64'");assert '二进制文件' in p.locator('.sp-binary').inner_text()
 encoded=p.evaluate('spCurrentFile().content');assert base64.b64decode(encoded)==data

def t_zip_roundtrip(p):
 open_sample(p);make_file(p,'scripts/helpers/worker.py');fillcode(p,'# retained\n');save(p)
 encoded=p.evaluate('async()=>{const blob=await spMakeZip(spCurrent());return spBase64(new Uint8Array(await blob.arrayBuffer()));}')
 raw=base64.b64decode(encoded);z=zipfile.ZipFile(io.BytesIO(raw));assert z.read('order-status-parser/scripts/helpers/worker.py')==b'# retained\n';assert 'order-status-parser/tests/' in z.namelist()
 (ROOT/'tests/export-roundtrip.zip').write_bytes(raw)
 go(p,'P13');click(p,'import-skill');p.locator('#sp-zip-input').set_input_files({'name':'roundtrip.zip','mimeType':'application/zip','buffer':raw});wait(p,'SP.pendingImport && SP.pendingImport.files');p.locator('[data-bind="sp-import-name"]').fill('roundtrip-parser');click(p,'sp-import-confirm')
 check(p,"spCurrent().files.find(f=>f.path==='scripts/helpers/worker.py').content==='# retained\\n'")

def malicious_zip(entries,symlink=False):
 b=io.BytesIO()
 with zipfile.ZipFile(b,'w',zipfile.ZIP_DEFLATED) as z:
  for n,data in entries:
   if symlink:
    info=zipfile.ZipInfo(n);info.create_system=3;info.external_attr=0o120777<<16;z.writestr(info,data)
   else:z.writestr(n,data)
 return b.getvalue()

def t_zip_reject(p):
 go(p,'P13');click(p,'import-skill')
 cases=[malicious_zip([('../escaped.py','print(1)')]),malicious_zip([('scripts/link','../target')],True),malicious_zip([('SKILL.md','# no YAML')]),malicious_zip([('SKILL.md','a'),('SKILL.md','b')]),malicious_zip([('scripts/huge.py','a'*(2*1024*1024+1))])]
 for i,data in enumerate(cases):
  p.locator('#sp-zip-input').set_input_files({'name':f'bad-{i}.zip','mimeType':'application/zip','buffer':data});p.wait_for_timeout(100)
  assert p.locator('#sp-dialog-error').is_visible();assert p.locator('#sp-dialog [data-action="sp-import-confirm"]').is_disabled()
 check(p,'S.data.skills.length===5')

def t_history(p):
 open_sample(p);make_file(p,'scripts/extra.py');fillcode(p,'# version two\n');save(p)
 click(p,'sp-history');p.locator('[data-action="sp-history-open"][data-index="1"]').click();assert p.locator('#sp-editor-dialog').is_visible();check(p,"SP.session.readonly && SP.session.working.version===1 && !spCurrent().files.some(f=>f.path==='scripts/extra.py')")
 assert p.locator('#sp-editor-dialog #sp-code-input').get_attribute('readonly') is not None
 click(p,'sp-editor-close');check(p,"SP.session.context==='library' && spCurrent().version===2")

def t_navigation(p):
 open_sample(p);p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();fillcode(p,'# unsaved change\n')
 p.locator('#navigation a[href="#P15"]').click();assert p.locator('#sp-dialog').is_visible();click(p,'sp-aux-close');check(p,"S.page==='P14' && SP.session.dirty")
 p.locator('#navigation a[href="#P15"]').click();click(p,'sp-nav-save');check(p,"S.page==='P15' && !S.dirty")
 go(p,'P13');p.get_by_role('button',name='order-status-parser',exact=True).click();p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();assert p.locator('#sp-code-input').input_value()=='# unsaved change\n'
 fillcode(p,'# discard me\n');p.locator('#navigation a[href="#P15"]').click();click(p,'sp-nav-discard');check(p,"S.page==='P15' && !S.dirty")
 check(p,"S.data.skills.find(x=>x.name==='order-status-parser').files.find(f=>f.path==='scripts/parse_order.py').content==='# unsaved change\\n'")

def t_builder(p):
 p.emulate_media(reduced_motion='reduce');p.evaluate("hbStart('帮我创建一个订单查询客服 Agent')");wait(p,'HB.ready && !HB.generating',timeout=5000)
 click(p,'hb-link-skills');p.locator('#modal label').filter(has_text='order-status-parser').locator('input').check();click(p,'hb-apply-resources')
 sid=p.evaluate("S.data.skills.find(s=>s.name==='order-status-parser').id")
 p.locator(f'[data-action="hb-edit-skill"][data-id="{sid}"]').first.click();assert p.locator('#sp-editor-dialog').is_visible()
 p.locator('#sp-editor-dialog [data-action="sp-file-select"][data-path="scripts/parse_order.py"]').first.click();fillcode(p,'# builder only\n');p.locator('#sp-editor-foot [data-action="sp-save"]').click();assert not p.locator('#sp-editor-dialog').is_visible()
 check(p,"HB.stagedSkills.some(s=>s.files.length===6 && s.files.find(f=>f.path==='scripts/parse_order.py').content==='# builder only\\n')")
 check(p,"!S.data.skills.find(s=>s.name==='order-status-parser').files.find(f=>f.path==='scripts/parse_order.py').content.includes('builder only')")
 click(p,'hb-save');check(p,"!!HB.savedAppId && S.data.skills.some(s=>s.name.startsWith('order-status-parser-custom') && s.files.length===6)")
 # Updating just a script must not be ignored by the legacy text-only comparison.
 stagedid=p.evaluate("HB.stagedSkills.find(s=>s.name.startsWith('order-status-parser-custom')).id")
 p.locator(f'[data-action="hb-edit-skill"][data-id="{stagedid}"]').first.click();p.locator('#sp-editor-dialog [data-action="sp-file-select"][data-path="scripts/parse_order.py"]').first.click();fillcode(p,'# second script-only edit\n');p.locator('#sp-editor-foot [data-action="sp-save"]').click();click(p,'hb-save')
 check(p,"S.data.skills.find(s=>s.name.startsWith('order-status-parser-custom')).files.find(f=>f.path==='scripts/parse_order.py').content==='# second script-only edit\\n'")

def t_example(p):
 go(p,'P13');click(p,'sp-examples');assert p.locator('.sp-example').count()==3
 p.locator('[data-action="sp-example-import"][data-id="standard"]').click();p.locator('[data-bind="sp-import-name"]').fill('standard-demo');click(p,'sp-import-confirm');check(p,"spCurrent().files.length===1 && spCurrent().directories.length===3")

def t_injection(p):
 open_sample(p);fillcode(p,'---\nname: order-status-parser\ndescription: test\n---\n\n<script>window.pwned=1</script>\n\n<img src=x onerror=window.pwned=2>\n');p.locator('[data-action="sp-editor-mode"][data-mode="预览"]').click();check(p,'window.pwned===undefined');assert p.locator('.sp-preview script,.sp-preview img').count()==0

def t_pagination(p):
 go(p,'P13');p.evaluate("for(let i=0;i<8;i++){const ex=spFromExample(SP_EXAMPLES[1],'mock-extra-'+i);S.data.skills.push(ex);}render()")
 p.locator('[data-page-size="P13"]').select_option('5');assert p.locator('.table-wrap tbody tr:visible').count()==5
 p.get_by_role('button',name='下一页',exact=True).click();check(p,"S.pagers.P13.page===2")
 p.get_by_role('searchbox',name='搜索 Skill 名称、用途或文件…').fill('order-status-parser');check(p,"S.pagers.P13.page===1 && S.pagers.P13.total===1")

TESTS=[t_list,t_minimal,t_new_python,t_switch_files,t_rename_delete,t_metadata,t_preview,t_zip_import,t_directory_import,t_file_import,t_binary,t_zip_roundtrip,t_zip_reject,t_history,t_navigation,t_builder,t_example,t_injection,t_pagination]
with sync_playwright() as pw:
 browser=pw.chromium.launch(executable_path=os.environ.get('CHROMIUM_EXECUTABLE') or shutil.which('chromium'),headless=True,args=['--no-sandbox'])
 for fn in TESTS:
  page=browser.new_page(viewport={'width':1440,'height':900},device_scale_factor=1);page.set_default_timeout(2500);errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
  try:
   page.set_content(HTML);fn(page);assert not errors,errors;REPORT.append({'test':fn.__name__,'passed':True});print('PASS',fn.__name__,flush=True)
  except Exception as e:
   REPORT.append({'test':fn.__name__,'passed':False,'error':str(e),'pageErrors':errors});print('FAIL',fn.__name__,str(e)[:700],flush=True);page.screenshot(path=str(ROOT/'screenshots'/('failed-'+fn.__name__+'.png')))
  page.close()
 browser.close()
(ROOT/'tests/interaction-results.json').write_text(json.dumps(REPORT,ensure_ascii=False,indent=2))
print('RESULT',sum(r['passed'] for r in REPORT),'/',len(REPORT))
