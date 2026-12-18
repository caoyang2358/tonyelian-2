// Uploads and deletes one disposable image through the real local UI.
import assert from 'node:assert/strict';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {randomUUID} from 'node:crypto';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/attachment-delete');
await mkdir(out, {recursive: true});
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH
  ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1366, height: 1000}});
page.setDefaultTimeout(12000);
const operator = `附件删除界面验收-${randomUUID()}`;
await page.addInitScript(value => localStorage.setItem('eq-operator-name', value), operator);
const report = {operator, checks: []};
let attachment;
let done = false;
let deleteRequests = 0;
let deleteRequestBody;
const fileName = '临时验收-删除测试.png';
const base = 'http://127.0.0.1:5174';
page.on('request', request => {
  if (request.method() === 'DELETE' && /\/attachments\//.test(request.url())) {
    deleteRequests += 1;
    deleteRequestBody = request.postDataJSON();
  }
});
async function check(label, action) { await action(); report.checks.push(label); console.log('PASS ' + label); }
try {
  await page.goto(base);
  await page.locator('.asset-entry').first().click();
  await page.getByRole('tab', {name: '附件', exact: true}).click();
  const waiting = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/attachments'));
  await page.locator('.eq-att-tools input[type=file]').setInputFiles({name: fileName, mimeType: 'image/png',
    buffer: await readFile(path.join(root, 'scripts/fixtures/attachments/sample.png'))});
  const uploaded = await waiting;
  assert.equal(uploaded.status(), 200);
  attachment = (await uploaded.json()).data;
  report.attachmentId = attachment.attachmentId;
  const row = () => page.locator('.eq-supplier-item').filter({hasText: fileName});
  const trigger = () => row().getByRole('button', {name: '删除', exact: true});
  await trigger().click();
  const dialog = page.getByRole('dialog', {name: '删除设备附件', exact: true});
  await check('显示删除确认框、文件信息及引用保护说明', async () => {
    await dialog.waitFor();
    const text = await dialog.innerText();
    for (const word of [fileName, '设备配图', '无法恢复', '引用']) assert.ok(text.includes(word));
    assert.equal(await dialog.getByRole('button', {name: '取消', exact: true}).evaluate(el => el === document.activeElement), true);
  });
  await page.screenshot({path: path.join(out, 'confirm-desktop.png')});
  await check('取消与 Esc 不删除附件', async () => {
    await dialog.getByRole('button', {name: '取消', exact: true}).click();
    await dialog.waitFor({state: 'hidden'});
    assert.equal(await row().isVisible(), true);
    await trigger().click(); await page.keyboard.press('Escape');
    await dialog.waitFor({state: 'hidden'});
    assert.equal(deleteRequests, 0);
  });
  await trigger().click();
  await check('手机宽度下弹窗与按钮完整可见', async () => {
    await page.setViewportSize({width: 390, height: 844});
    const rect = await dialog.boundingBox();
    assert.ok(rect.x >= 0 && rect.x + rect.width <= 390);
    assert.ok(rect.y >= 0 && rect.y + rect.height <= 844);
    await page.screenshot({path: path.join(out, 'confirm-mobile.png')});
    await page.setViewportSize({width: 1366, height: 1000});
  });
  const routePattern = `**/api/v1/attachments/${attachment.attachmentId}`;
  const reject = async route => {
    if (route.request().method() !== 'DELETE') return route.continue();
    return route.fulfill({status: 409, json: {code: 'RELATED_DATA_EXISTS',
      message: '该附件仍被知识库引用，请先解除引用后再删除。', data: {blockers: []}}});
  };
  await page.route(routePattern, reject);
  await check('被引用时在弹窗内提示并保留原文件', async () => {
    await dialog.getByRole('button', {name: '确认删除附件', exact: true}).click();
    await dialog.getByRole('alert').waitFor();
    assert.equal((await page.request.get(`${base}/api/v1/attachments/${attachment.attachmentId}/content`)).status(), 200);
    assert.equal(await dialog.isVisible(), true);
  });
  await page.unroute(routePattern, reject);
  await check('真实确认删除仅提交一次，列表更新且文件不可再下载', async () => {
    const waiting = page.waitForResponse(response => response.request().method() === 'DELETE' && response.url().endsWith(`/attachments/${attachment.attachmentId}`));
    await dialog.getByRole('button', {name: '确认删除附件', exact: true}).evaluate(el => { el.click(); el.click(); });
    const response = await waiting;
    assert.equal(response.status(), 200, await response.text());
    done = true;
    await dialog.waitFor({state: 'hidden'});
    await row().waitFor({state: 'hidden'});
    await page.getByRole('status').filter({hasText: '已删除'}).waitFor();
    assert.equal(deleteRequests, 2); // one intercepted conflict, one real delete
    assert.equal((await page.request.get(`${base}/api/v1/attachments/${attachment.attachmentId}/content`)).status(), 404);
    const replay = await page.request.delete(`${base}/api/v1/attachments/${attachment.attachmentId}`, {data: deleteRequestBody});
    assert.equal(replay.status(), 200);
  });
  await page.screenshot({path: path.join(out, 'list-final.png'), fullPage: true});
  report.passed = true;
} finally {
  if (attachment && !done) {
    await page.unrouteAll({behavior: 'wait'});
    await page.request.delete(`${base}/api/v1/attachments/${attachment.attachmentId}`, {data: {
      requestId: randomUUID(), operatorName: operator, expectedVersion: attachment.version,
      reason: '清理本次界面验收临时文件', confirmed: true}});
  }
  await writeFile(path.join(out, 'ui-report.json'), JSON.stringify(report, null, 2));
  await browser.close();
  console.log(`${report.checks.length} UI checks completed.`);
}
