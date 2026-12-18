// Run against the local development app. Creates labeled fixtures; cleanup uses the JSON manifest.
import assert from 'node:assert/strict';
import {readFile, mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {randomUUID} from 'node:crypto';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/attachment-formats');
await mkdir(out, {recursive: true});
const manifest = path.join(out, 'report.json');
try {
  const previous = JSON.parse(await readFile(manifest, 'utf8'));
  assert.ok(previous.cleanedUp || previous.attachmentIds?.length === 0,
    '先运行 cleanup_attachment_format_verification.py --apply 清理上一轮测试，再重新验收。');
} catch (error) {
  if (error.code !== 'ENOENT') throw error;
}
const base = 'http://127.0.0.1:5174';
const operator = `附件格式验收-${randomUUID()}`;
const report = {operator, attachmentIds: [], requestIds: [], checks: [], screenshots: []};
const fixtures = path.join(root, 'scripts/fixtures/attachments');
const images = ['jpg', 'jpeg', 'png', 'webp', 'gif', 'bmp'];
const kinds = {IMAGE: images, MANUAL: ['pdf', 'jpg', 'jpeg', 'png', 'webp'],
  DOCUMENT: ['pdf', 'doc', 'docx', 'xls', 'xlsx', 'txt', 'csv']};
const types = {jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', webp: 'image/webp',
  gif: 'image/gif', bmp: 'image/bmp', pdf: 'application/pdf', txt: 'text/plain', csv: 'text/csv',
  doc: 'application/msword', xls: 'application/vnd.ms-excel',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'};
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH
  ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1100}, deviceScaleFactor: 1});
page.setDefaultTimeout(15000);
await page.addInitScript(value => localStorage.setItem('eq-operator-name', value), operator);

async function check(label, action) {
  await action(); report.checks.push(label); console.log(`PASS ${label}`);
}
async function saveReport() { await writeFile(manifest, JSON.stringify(report, null, 2)); }
async function writeResult(response, knownRequestId) {
  const payload = await response.json();
  const body = response.request?.().postDataBuffer()?.toString('utf8') ?? '';
  const requestId = knownRequestId ?? /name="requestId"\r?\n\r?\n([^\r\n]+)/.exec(body)?.[1];
  if (requestId) report.requestIds.push(requestId);
  if (payload.data?.attachmentId) report.attachmentIds.push(String(payload.data.attachmentId));
  await saveReport();
  assert.equal(response.status(), 200, JSON.stringify(payload));
  assert.equal(payload.code, 'OK', JSON.stringify(payload));
  return payload.data;
}
async function verifyContent(data, expected) {
  for (const suffix of ['', '?download=true']) {
    const response = await page.request.get(`${base}/api/v1/attachments/${data.attachmentId}/content${suffix}`);
    assert.equal(response.status(), 200);
    assert.deepEqual(await response.body(), expected);
    if (suffix) assert.match(response.headers()['content-disposition'], /^attachment/);
  }
}
async function exercise(scope, input, kind, ext, prefix) {
  const buffer = await readFile(path.join(fixtures, `sample.${ext}`));
  const name = `格式验收-${prefix}-${ext}.${ext}`;
  const waiting = page.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/api/v1/attachments'));
  await input.setInputFiles({name, mimeType: types[ext], buffer});
  const data = await writeResult(await waiting);
  assert.equal(data.fileKind, kind); assert.equal(data.mediaType, types[ext]);
  await verifyContent(data, buffer);
  const row = scope.locator('li').filter({hasText: name});
  await row.getByRole('button', {name: '替换', exact: true}).click();
  const dialog = page.getByRole('dialog');
  const hint = dialog.locator('.eq-form-hint').filter({hasText: '支持以下格式'});
  await hint.waitFor({state: 'visible'});
  const replacement = `格式验收-${prefix}-${ext}-新版.${ext}`;
  await dialog.locator('input[type=file]').setInputFiles({name: replacement, mimeType: 'application/octet-stream', buffer});
  assert.equal(await hint.isVisible(), true, '选择替换文件后格式提示仍可见');
  await dialog.getByRole('textbox').fill('附件格式验收：验证替换和下载');
  const replacing = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith(`/attachments/${data.attachmentId}/content`));
  await dialog.getByRole('button', {name: '确认替换', exact: true}).click();
  const updated = await writeResult(await replacing);
  assert.equal(updated.attachmentId, data.attachmentId);
  assert.equal(updated.version, data.version + 1);
  assert.equal(updated.mediaType, types[ext]);
  await verifyContent(updated, buffer);
  await dialog.waitFor({state: 'hidden'});
  await scope.getByText(replacement, {exact: true}).waitFor();
}
try {
  await page.goto(base);
  await page.locator('.asset-entry').first().waitFor();
  const equipment = await (await page.request.get(`${base}/api/v1/equipment?pageSize=100`)).json();
  const target = equipment.data.items[0];
  await page.locator('.asset-entry').filter({hasText: target.code}).first().click();
  report.equipmentId = String(target.id);
  await page.getByRole('tab', {name: '维保合同', exact: true}).click();
  const contract = page.locator('.eq-contract-card').first();
  await contract.waitFor();
  await check('合同已有文件时仍显示完整格式与 20 MB 说明', async () => {
    const hint = contract.locator('.eq-contract-format-hint');
    await hint.waitFor();
    const text = await hint.innerText();
    for (const word of ['JPG/JPEG', 'PNG', 'WebP', 'GIF', 'BMP', 'PDF', 'DOC', 'DOCX', 'XLS', 'XLSX', 'TXT', 'CSV', '20 MB']) assert.ok(text.includes(word), word);
  });
  for (const ext of [...images, ...kinds.DOCUMENT]) {
    await check(`维保合同 .${ext} 页面上传、替换、查看与下载`, () => exercise(contract,
      contract.locator('input[type=file]'), images.includes(ext) ? 'IMAGE' : 'DOCUMENT', ext, 'contract'));
  }
  await page.screenshot({path: path.join(out, 'contracts.png'), fullPage: true});
  report.screenshots.push('contracts.png');
  await page.getByRole('tab', {name: '附件', exact: true}).click();
  for (const [kind, extensions] of Object.entries(kinds)) {
    await page.getByLabel('附件类别').selectOption(kind);
    await check(`${kind} 提示、文件选择器与允许格式一致`, async () => {
      const input = page.locator('.eq-att-tools input[type=file]');
      const accepted = (await input.getAttribute('accept')).split(',').map(v => v.slice(1));
      assert.deepEqual(accepted, extensions);
      assert.match(await page.locator('.eq-att-format-hint').innerText(), /20 MB/);
    });
    for (const ext of extensions) {
      await check(`${kind} .${ext} 页面上传、替换、查看与下载`, () => exercise(page.locator('#main-content'),
        page.locator('.eq-att-tools input[type=file]'), kind, ext, kind));
    }
    await page.screenshot({path: path.join(out, `${kind}.png`), fullPage: true});
    report.screenshots.push(`${kind}.png`);
  }
  const aliases = [
    ['bmp', 'image/x-ms-bmp', 'IMAGE'], ['csv', 'application/vnd.ms-excel', 'DOCUMENT'],
    ['csv', 'text/plain', 'DOCUMENT'], ['docx', 'application/zip', 'DOCUMENT'],
    ['xlsx', 'application/x-zip-compressed', 'DOCUMENT']];
  for (const [ext, mimeType, fileKind] of aliases) {
    await check(`MIME 兼容 ${ext}: ${mimeType}`, async () => {
      const buffer = await readFile(path.join(fixtures, `sample.${ext}`));
      const requestId = randomUUID();
      const response = await page.request.post(`${base}/api/v1/attachments`, {multipart: {
        requestId, operatorName: operator, ownerType: 'EQUIPMENT', ownerId: String(target.id),
        fileKind, file: {name: `格式验收-alias.${ext}`, mimeType, buffer}}});
      const data = await writeResult(response, requestId);
      assert.equal(data.mediaType, types[ext]); await verifyContent(data, buffer);
    });
  }
  for (const [name, mimeType, buffer, fileKind] of [
    ['empty.pdf', 'application/pdf', Buffer.alloc(0), 'DOCUMENT'],
    ['setup.exe', 'application/x-msdownload', Buffer.from('MZ'), 'DOCUMENT'],
    ['photo.svg', 'image/svg+xml', Buffer.from('<svg/>'), 'IMAGE'],
    ['manual.docx', types.docx, await readFile(path.join(fixtures, 'sample.docx')), 'MANUAL'],
    ['oversize.pdf', 'application/pdf', Buffer.alloc(20 * 1024 * 1024 + 1), 'DOCUMENT']]) {
    await check(`不合格文件被拒绝: ${name}`, async () => {
      const response = await page.request.post(`${base}/api/v1/attachments`, {multipart: {
        requestId: randomUUID(), operatorName: operator, ownerType: 'EQUIPMENT', ownerId: String(target.id),
        fileKind, file: {name, mimeType, buffer}}});
      assert.equal(response.status(), 400, await response.text());
    });
  }
  await page.setViewportSize({width: 390, height: 844});
  await page.screenshot({path: path.join(out, 'mobile.png'), fullPage: true});
  report.screenshots.push('mobile.png');
  report.passed = true;
} catch (error) {
  report.error = error.stack; process.exitCode = 1;
  await page.screenshot({path: path.join(out, 'failure.png'), fullPage: true}).catch(() => {});
  console.error(error);
} finally {
  report.attachmentIds = [...new Set(report.attachmentIds)];
  report.requestIds = [...new Set(report.requestIds)];
  await saveReport(); await browser.close();
  console.log(`Verified ${report.checks.length} checks; manifest: ${manifest}`);
}
