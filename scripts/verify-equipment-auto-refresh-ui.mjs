// Read-only browser regression: simulate other users' changes in GET responses; never write business data.
import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/equipment-auto-refresh');
await mkdir(out, {recursive: true});
const base = 'http://127.0.0.1:5174';
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
page.setDefaultTimeout(15000);
const report = {checks: [], errors: [], writes: []};
page.on('pageerror', error => report.errors.push(error.message));
const ok = data => ({code: 'OK', message: '成功', data, timestamp: new Date().toISOString()});
async function get(endpoint) {
  const response = await page.request.get(base + '/api/v1' + endpoint);
  assert.equal(response.status(), 200, endpoint);
  return (await response.json()).data;
}
async function check(label, action) { await action(); report.checks.push(label); console.log('PASS ' + label); }
const equipmentList = await get('/equipment?page=1&pageSize=20');
const equipment = equipmentList.items[0];
assert.ok(equipment);
const id = String(equipment.id);
const equipmentDetail = await get('/equipment/' + id);
const sensors = await get('/sensors?equipmentId=' + id + '&pageSize=100');
assert.ok(sensors.items[0], 'Read-only fixture needs one equipment with a sensor.');
const sensor = sensors.items[0];
const sensorDetail = await get('/sensors/' + sensor.sensorId);
assert.ok(sensorDetail.parameters[0], 'Read-only fixture needs a configured parameter.');
const parameter = sensorDetail.parameters[0];
const changes = await get('/equipment/' + id + '/changes?page=1&pageSize=20');
assert.ok(changes.items[0]);
const initialOverview = await get('/bootstrap/overview');
const state = {revision: 0, blocked: true, detailError: false, listError: false, listPaging: false,
  supplierRevision: 0, attachmentRevision: 0, contractRevision: 0, fileRevision: 0,
  sensorRevision: 0, historyRevision: 0, ruleRevision: 0, changeRevision: 0, deadlineRevision: 0,
  delayDetail: false};
const counts = new Map();
let releaseDetail = null;
await page.route('**/api/v1/**', async route => {
  const request = route.request();
  if (request.method() !== 'GET') {
    report.writes.push(request.method() + ' ' + request.url());
    return route.abort();
  }
  const url = new URL(request.url());
  const endpoint = url.pathname.replace('/api/v1', '');
  counts.set(endpoint, (counts.get(endpoint) ?? 0) + 1);
  const fulfill = data => route.fulfill({status: 200, json: ok(data)});
  const fail = message => route.fulfill({status: 503, json: {code: 'DATABASE_UNAVAILABLE', message, data: null}});
  if (endpoint === '/equipment') {
    if (state.listError) return fail('设备列表暂时不可用');
    const list = structuredClone(equipmentList);
    const row = list.items.find(item => String(item.id) === id);
    row.name = state.revision ? equipment.name + '自动同步' : equipment.name;
    const keyword = url.searchParams.get('keyword');
    if (keyword) list.items = list.items.filter(item => (item.code + item.name).includes(keyword));
    list.total = list.items.length;
    if (state.listPaging) {
      list.page = Number(url.searchParams.get('page') ?? 1);
      list.items = Array.from({length: list.page === 2 ? 5 : 20}, (_, index) => ({...row, id: 910000 + (list.page - 1) * 20 + index, code: 'AUTO-' + index}));
      list.total = 25;
    }
    return fulfill(list);
  }
  if (endpoint === '/bootstrap/overview') {
    const overview = structuredClone(initialOverview);
    overview.counts.sensors += state.revision;
    return fulfill(overview);
  }
  if (endpoint === '/equipment/' + id) {
    if (state.delayDetail) await new Promise(resolve => { releaseDetail = resolve; });
    if (state.detailError) return fail('设备检查暂时不可用');
    const detail = structuredClone(equipmentDetail);
    detail.responsiblePerson = state.revision ? '自动同步责任人' : equipmentDetail.responsiblePerson;
    detail.deletion = state.blocked ? {allowed: false, blockers: [{type: 'ATTACHMENT', count: 1, message: '请先处理测试关联附件。'}]}
      : {allowed: true, blockers: []};
    return fulfill(detail);
  }
  if (endpoint === '/equipment/' + id + '/changes') {
    const pageNumber = Number(url.searchParams.get('page') ?? 1);
    return fulfill({items: Array.from({length: pageNumber === 3 ? 5 : 20}, (_, index) => ({...structuredClone(changes.items[0]),
      id: String(920000 + (pageNumber - 1) * 20 + index), operatorName: '自动记录' + state.changeRevision})),
      page: pageNumber, pageSize: 20, total: 45});
  }
  if (endpoint === '/suppliers') return fulfill({items: [{supplierId: '930001', name: '自动供应商' + state.supplierRevision,
    contactName: '联系人', phone: '123456789', equipmentCount: 1}], page: 1, pageSize: 100, total: 1});
  if (endpoint === '/suppliers/930001') return fulfill({supplierId: '930001', name: '自动供应商' + state.supplierRevision,
    contactName: '联系人', phone: '123456789', remark: null, equipmentIds: [id], version: 1, updatedAt: null});
  if (endpoint === '/maintenance-contracts') return fulfill({items: [{contractId: '930002', serviceOrganization: '自动合同' + state.contractRevision,
    contractNumber: 'AUTO-C', startDate: null, endDate: null, remark: null, equipmentCount: 1, expiryState: 'UNKNOWN', remainingDays: null}],
    page: 1, pageSize: 100, total: 1});
  if (endpoint === '/maintenance-contracts/930002') return fulfill({contractId: '930002', serviceOrganization: '自动合同' + state.contractRevision,
    contractNumber: 'AUTO-C', startDate: null, endDate: null, remark: null, equipmentIds: [id], attachmentIds: [], expiryState: 'UNKNOWN', remainingDays: null,
    version: 1, updatedAt: null});
  if (endpoint === '/attachments') {
    const contractFile = url.searchParams.get('ownerType') === 'MAINTENANCE_CONTRACT';
    return fulfill({items: [{attachmentId: contractFile ? '930004' : '930003', ownerType: contractFile ? 'MAINTENANCE_CONTRACT' : 'EQUIPMENT',
      ownerId: contractFile ? '930002' : id, fileKind: 'DOCUMENT', originalName: (contractFile ? '自动合同文件' + state.fileRevision : '自动设备文档' + state.attachmentRevision) + '.pdf',
      mediaType: 'application/pdf', size: 2048, version: 1, updatedAt: null, contentPath: '/api/v1/attachments/930003/content', downloadPath: '/api/v1/attachments/930003/content?download=true'}],
      page: 1, pageSize: 100, total: 1});
  }
  if (endpoint === '/sensors') {
    const list = structuredClone(sensors);
    list.items[0].name = '自动测点' + state.sensorRevision;
    return fulfill(list);
  }
  if (endpoint === '/sensors/' + sensor.sensorId) {
    const detail = structuredClone(sensorDetail);
    detail.purpose = '自动用途' + state.sensorRevision;
    return fulfill(detail);
  }
  if (endpoint === '/sensor-parameters/' + parameter.parameterId + '/history') return fulfill({items: [{recordId: '930005', value: String(100 + state.historyRevision),
    valueText: null, sourceUnit: null, qualityCode: 'GOOD', collectTime: new Date().toISOString(), sourceSystem: '自动采集'}], page: 1, pageSize: 20, total: 1});
  if (endpoint === '/sensor-parameters/' + parameter.parameterId + '/rule-versions') return fulfill({items: [{ruleVersionId: '930006', ruleVersion: 1,
    previousRuleVersionId: null, rule: {enabled: true, normalLower: '0', normalUpper: '50', alarmLower: null, alarmUpper: '100',
      triggerMode: 'IMMEDIATE', durationSeconds: null, unitCode: null}, effectiveAt: null, reason: '自动规则' + state.ruleRevision,
    operatorName: '设备管理员', affectedEventIds: []}], page: 1, pageSize: 20, total: 1});
  if (endpoint === '/equipment-deadlines') {
    const response = await route.fetch();
    const result = await response.json();
    result.data.items[0].equipmentName = '自动期限设备' + state.deadlineRevision;
    return route.fulfill({response, json: result});
  }
  return route.continue();
});

async function visible(text) { await page.getByText(text, {exact: false}).first().waitFor(); }
async function poll() { await page.clock.runFor(10_100); }
const dialog = () => page.locator('.eq-equipment-delete-dialog');
const tab = name => page.getByRole('tab', {name, exact: true}).click();
async function noRefreshButtons() {
  assert.equal(await page.getByRole('button', {name: /刷新|重新检查|重新读取|重试读取/}).count(), 0);
}
try {
  await page.goto(base);
  await page.locator('.asset-entry').filter({hasText: equipment.name}).click();
  await page.locator('.eq-grid').first().waitFor();
  await page.clock.install();
  await check('设备列表、统计和当前档案持续打开时自动同步', async () => {
    state.revision = 1;
    await poll();
    await visible('自动同步责任人');
    await visible(equipment.name + '自动同步');
    assert.ok((await page.locator('.asset-summary').innerText()).includes(String(initialOverview.counts.sensors + 1)));
    await noRefreshButtons();
  });
  await check('删除弹窗自动解除关联限制，保留输入并在重新出现关联时自动拦截', async () => {
    await page.getByRole('button', {name: '删除设备', exact: true}).click();
    await visible('暂时无法删除设备');
    await noRefreshButtons();
    state.blocked = false;
    await poll();
    await visible('确认删除这台设备？');
    await dialog().getByRole('textbox').fill('自动刷新期间保留的删除原因');
    const inputHandle = await dialog().getByRole('textbox').elementHandle();
    await poll();
    assert.equal(await dialog().getByRole('textbox').inputValue(), '自动刷新期间保留的删除原因');
    assert.equal(await inputHandle.evaluate(el => el.isConnected), true);
    state.blocked = true;
    await poll();
    await visible('暂时无法删除设备');
    assert.equal(await dialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
    state.blocked = false;
    await poll();
    await visible('确认删除这台设备？');
    assert.equal(await dialog().getByRole('textbox').inputValue(), '自动刷新期间保留的删除原因');
    await dialog().getByRole('button', {name: '取消', exact: true}).click();
  });
  await check('供应商自动更新且不覆盖正在填写的供应商表单', async () => {
    await tab('供应商'); await visible('自动供应商0');
    await page.getByRole('button', {name: '关联供应商', exact: true}).click();
    const form = page.getByRole('dialog', {name: '关联供应商', exact: true});
    await form.getByRole('textbox').first().fill('供应商未保存草稿');
    state.supplierRevision++;
    await poll(); await visible('自动供应商1');
    assert.equal(await form.getByRole('textbox').first().inputValue(), '供应商未保存草稿');
    await form.getByRole('button', {name: '取消', exact: true}).click();
  });
  await check('合同和合同文件独立自动更新，保留合同编辑草稿', async () => {
    await tab('维保合同'); await visible('自动合同0'); await visible('自动合同文件0.pdf');
    await page.getByRole('button', {name: '编辑合同', exact: true}).click();
    const form = page.getByRole('dialog', {name: '编辑合同', exact: true});
    await form.getByRole('textbox').first().fill('合同未保存草稿');
    state.contractRevision++; state.fileRevision++;
    await poll(); await visible('自动合同1'); await visible('自动合同文件1.pdf');
    assert.equal(await form.getByRole('textbox').first().inputValue(), '合同未保存草稿');
    await form.getByRole('button', {name: '取消', exact: true}).click();
  });
  await check('设备附件自动更新并保留已选择的附件类别', async () => {
    await tab('附件'); await visible('自动设备文档0.pdf');
    await page.getByRole('combobox', {name: '附件类别'}).selectOption('MANUAL');
    state.attachmentRevision++;
    await poll(); await visible('自动设备文档1.pdf');
    assert.equal(await page.getByRole('combobox', {name: '附件类别'}).inputValue(), 'MANUAL');
  });
  await check('测点列表和展开的测点配置自动更新，保持展开状态', async () => {
    await tab('测点'); await visible('自动测点0');
    await page.locator('.eq-sensor-head').first().click(); await visible('自动用途0');
    state.sensorRevision++;
    await poll(); await visible('自动测点1'); await visible('自动用途1');
    assert.equal(await page.locator('.eq-sensor-head').first().getAttribute('aria-expanded'), 'true');
  });
  await check('参数历史和规则版本自动同步，保留用户选定的时间范围', async () => {
    await page.getByRole('button', {name: '历史 / 规则', exact: true}).first().click();
    const records = page.getByRole('dialog', {name: '参数读数与规则', exact: true});
    await records.getByText('100.00', {exact: true}).waitFor();
    const start = records.locator('input[type=datetime-local]').first();
    const original = (await start.inputValue()).slice(0, 10) + 'T00:00';
    await start.fill(original);
    await start.press('ArrowLeft');
    state.historyRevision++;
    await poll(); await records.getByText('101.00', {exact: true}).waitFor();
    assert.equal(await start.inputValue(), original);
    await records.getByRole('tab', {name: '规则版本', exact: true}).click();
    await visible('自动规则0');
    state.ruleRevision++;
    await poll(); await visible('自动规则1');
    await records.getByRole('button', {name: '关闭', exact: true}).click();
  });
  await check('变更记录自动同步且保留已加载的多页记录', async () => {
    await tab('变更记录'); await visible('自动记录0');
    await page.getByRole('button', {name: /加载更多/}).click();
    await page.waitForFunction(() => document.querySelectorAll('.eq-timeline > li').length === 40);
    state.changeRevision++;
    await poll(); await visible('自动记录1');
    assert.equal(await page.locator('.eq-timeline > li').count(), 40);
  });
  await check('期限提醒自动重算，保留筛选和提醒设置草稿', async () => {
    await page.getByRole('button', {name: '期限提醒', exact: true}).click();
    const deadline = page.getByRole('dialog', {name: '期限提醒', exact: true});
    await visible('自动期限设备0');
    await deadline.locator('select').first().selectOption('WARRANTY');
    await deadline.getByRole('button', {name: '提醒设置', exact: true}).click();
    await deadline.getByRole('button', {name: '保存', exact: true}).waitFor();
    await page.waitForFunction(() => !document.querySelector('.eq-dl-setting-row button').disabled);
    await deadline.locator('input[type=number]').first().fill('37');
    state.deadlineRevision++;
    await poll(); await visible('自动期限设备1');
    assert.equal(await deadline.locator('select').first().inputValue(), 'WARRANTY');
    assert.equal(await deadline.locator('input[type=number]').first().inputValue(), '37');
    await page.getByRole('button', {name: '关闭期限提醒', exact: true}).click();
  });
  await check('设备筛选与编辑草稿不受自动同步影响', async () => {
    await tab('档案信息');
    const search = page.getByRole('searchbox');
    await search.fill(equipment.code);
    await page.clock.runFor(400);
    await page.getByRole('button', {name: '编辑档案', exact: true}).click();
    const form = page.getByRole('dialog', {name: '更正设备档案', exact: true});
    await form.getByRole('textbox').nth(1).fill('设备未保存草稿');
    await poll();
    assert.equal(await form.getByRole('textbox').nth(1).inputValue(), '设备未保存草稿');
    assert.equal(await search.inputValue(), equipment.code);
    await form.getByRole('button', {name: '取消', exact: true}).click();
    await search.fill(''); await page.clock.runFor(400);
  });
  await check('暂时读取失败时保留资料与草稿，恢复后自动清除错误', async () => {
    await page.getByRole('button', {name: '删除设备', exact: true}).click();
    await visible('确认删除这台设备？');
    await dialog().getByRole('textbox').fill('恢复后仍保留的原因');
    state.detailError = true; state.listError = true;
    await poll(); await visible('正在自动重试');
    assert.equal(await dialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
    assert.equal(await page.locator('.asset-entry').count() > 0, true);
    await noRefreshButtons();
    state.detailError = false; state.listError = false;
    await page.clock.runFor(6_100);
    await visible('确认删除这台设备？');
    assert.equal(await dialog().getByRole('textbox').inputValue(), '恢复后仍保留的原因');
    assert.equal(await page.getByText('当前无法读取设备', {exact: true}).count(), 0);
    await dialog().getByRole('button', {name: '取消', exact: true}).click();
  });
  await check('页面隐藏时暂停轮询，回到页面和网络恢复时自动同步', async () => {
    await page.evaluate(() => { Object.defineProperty(document, 'hidden', {configurable: true, value: true}); document.dispatchEvent(new Event('visibilitychange')); });
    const before = counts.get('/equipment');
    await page.clock.runFor(30_000);
    assert.equal(counts.get('/equipment'), before);
    state.revision++;
    await page.evaluate(() => { Object.defineProperty(document, 'hidden', {configurable: true, value: false}); document.dispatchEvent(new Event('visibilitychange')); });
    await page.waitForFunction(expected => document.querySelector('.asset-summary').textContent.includes(String(expected)), initialOverview.counts.sensors + state.revision);
    const onlineBefore = counts.get('/equipment');
    const refreshed = page.waitForResponse(response => response.url().includes('/api/v1/equipment?'));
    await page.evaluate(() => window.dispatchEvent(new Event('online')));
    await refreshed;
    assert.ok(counts.get('/equipment') > onlineBefore);
  });
  await check('慢请求期间合并重复同步信号，不并发读取同一资源', async () => {
    state.delayDetail = true; releaseDetail = null;
    await page.evaluate(() => window.dispatchEvent(new Event('equipment-data-changed')));
    const deadline = Date.now() + 10_000;
    while (!releaseDetail && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 10));
    assert.ok(releaseDetail);
    const before = counts.get('/equipment/' + id);
    await page.evaluate(() => { window.dispatchEvent(new Event('equipment-data-changed')); window.dispatchEvent(new Event('equipment-data-changed')); });
    await page.clock.runFor(10_100);
    assert.equal(counts.get('/equipment/' + id), before);
    state.delayDetail = false;
    releaseDetail();
    await page.clock.runFor(100);
    await page.waitForFunction(() => document.querySelector('.asset-profile .eq-grid') !== null);
  });
  await check('读取超时后自动恢复，不会永久停在检查中', async () => {
    state.delayDetail = true; releaseDetail = null;
    await page.evaluate(() => window.dispatchEvent(new Event('equipment-data-changed')));
    const deadline = Date.now() + 10_000;
    while (!releaseDetail && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 10));
    assert.ok(releaseDetail);
    await page.clock.runFor(20_100);
    await visible('连接超时');
    state.delayDetail = false; releaseDetail();
    await page.clock.runFor(3_100);
    await page.waitForFunction(() => !document.querySelector('.asset-profile .eq-alert.is-error'));
  });
  await check('当前设备切换会取消旧请求，迟到结果不会覆盖新档案', async () => {
    state.delayDetail = true;
    releaseDetail = null;
    await page.evaluate(() => window.dispatchEvent(new Event('equipment-data-changed')));
    const deadline = Date.now() + 10_000;
    while (!releaseDetail && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 10));
    assert.ok(releaseDetail);
    const other = page.locator('.asset-entry').filter({hasNotText: equipment.name}).first();
    await other.click();
    releaseDetail(); state.delayDetail = false;
    await page.locator('.asset-profile .eq-grid').first().waitFor();
    assert.equal(await page.locator('.asset-profile h2').innerText() === equipment.name, false);
    await page.locator('.asset-entry').filter({hasText: equipment.name}).click();
    await page.locator('.asset-profile .eq-grid').first().waitFor();
  });
  await check('台账分页在自动同步后保持当前页', async () => {
    await page.getByRole('button', {name: '台账表格', exact: true}).click();
    state.listPaging = true;
    await page.evaluate(() => window.dispatchEvent(new Event('equipment-data-changed')));
    await page.getByText('共 25 台，第 1 / 2 页', {exact: true}).waitFor();
    await page.getByRole('button', {name: '下一页', exact: true}).click();
    await page.getByText('共 25 台，第 2 / 2 页', {exact: true}).waitFor();
    await poll();
    await page.getByText('共 25 台，第 2 / 2 页', {exact: true}).waitFor();
    assert.equal(await page.locator('tbody > tr').count(), 5);
  });
  await noRefreshButtons();
  assert.deepEqual(report.errors, []);
  assert.deepEqual(report.writes, []);
  report.passed = true;
  await page.screenshot({path: path.join(out, 'automatic-refresh.png'), fullPage: true});
} finally {
  releaseDetail?.();
  if (!report.passed) await page.screenshot({path: path.join(out, 'failure.png'), fullPage: true}).catch(() => {});
  await writeFile(path.join(out, 'ui-report.json'), JSON.stringify(report, null, 2));
  await browser.close();
  console.log(report.checks.length + ' automatic refresh checks completed; no business records changed.');
}
