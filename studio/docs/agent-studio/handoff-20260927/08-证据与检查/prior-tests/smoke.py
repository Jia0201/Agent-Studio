from playwright.sync_api import sync_playwright
from pathlib import Path
import os, shutil
import json
root=Path(__file__).resolve().parents[1]
with sync_playwright() as p:
 b=p.chromium.launch(executable_path=os.environ.get('CHROMIUM_EXECUTABLE') or shutil.which('chromium'),headless=True,args=['--no-sandbox'])
 page=b.new_page(viewport={'width':1440,'height':900},device_scale_factor=1)
 errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
 page.set_content((root/'Agent-Studio-Skills-Package.html').read_text());page.wait_for_timeout(200)
 print('Load errors',errors)
 page.evaluate("S.page='P13';render()")
 print(page.locator('#main').inner_text()[:1300])
 page.screenshot(path=str(root/'screenshots/01-skills-list.png'))
 page.get_by_role('button',name='order-status-parser',exact=True).click();page.wait_for_timeout(200)
 print('Editor',page.locator('#main').inner_text()[:1400])
 page.screenshot(path=str(root/'screenshots/02-skill-package.png'))
 page.get_by_role('button',name='打开 scripts/parse_order.py',exact=True).click()
 page.screenshot(path=str(root/'screenshots/03-python-editor.png'))
 print('errors',errors)
 print(page.evaluate('spChecks(spCurrent())'))
 page.get_by_role('button',name='新建 .py',exact=True).click();page.screenshot(path=str(root/'screenshots/04-new-python.png'))
 print(page.locator('#sp-dialog').inner_text())
 page.locator('[data-bind="sp-file-path"]').fill('scripts/validate_input.py')
 page.get_by_role('button',name='创建',exact=True).click()
 print('created',page.evaluate('SP.session.selected'),page.locator('#sp-code-input').input_value()[:50])
 page.get_by_role('button',name='保存新版本',exact=True).click();print('saved',page.evaluate('spCurrent().version'), 'errors',errors)
 b.close()
