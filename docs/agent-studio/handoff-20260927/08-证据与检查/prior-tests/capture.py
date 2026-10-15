from pathlib import Path
import os, shutil
import json,time
from playwright.sync_api import sync_playwright
ROOT=Path(__file__).resolve().parents[1];HTML=(ROOT/'Agent-Studio-Skills-Package.html').read_text();SHOTS=[];QA=[]
def snap(p,name,title,group='Skills'):
 p.wait_for_timeout(90);p.screenshot(path=str(ROOT/'screenshots'/name));SHOTS.append({'file':'screenshots/'+name,'title':title,'group':group})
def c(p,a):p.locator('[data-action="'+a+'"]').first.click()
with sync_playwright() as pw:
 b=pw.chromium.launch(executable_path=os.environ.get('CHROMIUM_EXECUTABLE') or shutil.which('chromium'),headless=True,args=['--no-sandbox'])
 p=b.new_page(viewport={'width':1440,'height':900},device_scale_factor=1);errs=[];p.on('pageerror',lambda e:errs.append(str(e)));p.set_content(HTML)
 routes=p.evaluate('Object.keys(V).sort()')
 for id in routes:
  p.evaluate('(id)=>{S.page=id;S.statePreview="";render()}',id);p.wait_for_timeout(60)
  metrics=p.evaluate('({width:innerWidth,doc:document.documentElement.scrollWidth,title:document.title,visibleTitle:[...document.querySelectorAll(".page-head h1")].filter(e=>e.getClientRects().length).length,content:document.getElementById("main").innerText.length})')
  QA.append({'page':id,**metrics,'errors':list(errs)});errs.clear()
  snap(p,id+'.png',metrics['title'].replace('Agent Studio · ',''),'全部页面')
 # Main list and current Python example
 p.evaluate("S.page='P13';render()");snap(p,'01-skills-list.png','Skills 列表')
 p.get_by_role('button',name='order-status-parser',exact=True).click();snap(p,'02-skill-package.png','SKILL.md 与完整目录')
 p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click();snap(p,'03-python-editor.png','Python 脚本编辑')
 c(p,'sp-new-python');snap(p,'04-new-python.png','新建 Python 脚本');p.evaluate('spAuxClose(true)')
 p.get_by_role('button',name='打开 SKILL.md',exact=True).click();p.locator('[data-action="sp-editor-mode"][data-mode="预览"]').click();snap(p,'05-markdown-preview.png','SKILL.md 预览与文件引用')
 c(p,'sp-validate');snap(p,'06-validation.png','结构与元数据检查')
 p.evaluate("S.page='P13';render()");c(p,'sp-examples');snap(p,'07-examples.png','新建与导入示例库')
 p.locator('[data-action="sp-example-import"][data-id="python-order"]').click();snap(p,'08-import-preview.png','导入文件清单与目录名称确认');p.evaluate('spAuxClose(true)')
 c(p,'new-skill');snap(p,'09-new-skill.png','新建 Skill 的三种初始结构');p.evaluate('spAuxClose(true)')
 p.get_by_role('button',name='order-status-parser',exact=True).click();c(p,'sp-new-folder');snap(p,'10-custom-folder.png','创建自定义文件夹');p.evaluate('spAuxClose(true)')
 # Builder integration uses real UI generation flow (local Mock).
 p.evaluate("S.page='P00';render()");p.emulate_media(reduced_motion='reduce');p.evaluate("hbStart('创建支持订单查询的客服 Agent')")
 for i in range(60):
  if p.evaluate('HB.ready && !HB.generating'):break
  p.wait_for_timeout(100)
 c(p,'hb-link-skills');p.locator('#modal label').filter(has_text='order-status-parser').locator('input').check();c(p,'hb-apply-resources')
 sid=p.evaluate("S.data.skills.find(s=>s.name==='order-status-parser').id")
 p.locator('[data-action="hb-edit-skill"][data-id="'+sid+'"]').first.click();p.locator('#sp-editor-dialog [data-path="scripts/parse_order.py"][data-action="sp-file-select"]').first.click();snap(p,'11-builder-package.png','首页创建区 · 完整 Skill 副本编辑')
 p.evaluate('spEditorClose(true)');p.evaluate("HB.mode='home';HB.dirty=false;S.page='P13';render()")
 p.get_by_role('button',name='order-status-parser',exact=True).click();p.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click()
 responsive=[]
 for w,h in [(1920,1080),(1440,900),(1280,800),(1024,768),(768,1024),(390,844)]:
  p.set_viewport_size({'width':w,'height':h});p.wait_for_timeout(100)
  responsive.append(p.evaluate('({viewport:innerWidth,scrollWidth:document.documentElement.scrollWidth,editorWidth:document.querySelector(".sp-edit-zone").getBoundingClientRect().width,editorVisible:!!document.querySelector("#sp-code-input").getClientRects().length})'))
  p.screenshot(path=str(ROOT/'screenshots'/('responsive-'+str(w)+'.png')))
 b.close()
(ROOT/'page-manifest.json').write_text(json.dumps(SHOTS,ensure_ascii=False,indent=2))
(ROOT/'tests/render-results.json').write_text(json.dumps({'pages':QA,'responsive':responsive},ensure_ascii=False,indent=2))
print('pages',len(QA),'errors',[(q['page'],q['errors']) for q in QA if q['errors']],'overflow',[(q['page'],q['doc']) for q in QA if q['doc']>1440]);print('responsive',responsive)
