// Real UI regression using a disposable equipment aggregate; existing equipment is never edited.
import assert from 'node:assert/strict';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {randomUUID} from 'node:crypto';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/equipment-deletion');
await mkdir(out, {recursive: true});
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1100}});
page.setDefaultTimeout(15000);
const tag = randomUUID().slice(0, 8);
const operator = '设备删除界面验收-' + tag;
const report = {operator, checks: []};
const ids = report.fixtureIds = {};
const base = 'http://127.0.0.1:5174/api/v1';
const meta = extra => ({requestId: randomUUID(), operatorName: operator, ...extra});
const png = await readFile(path.join(root, 'scripts/fixtures/attachments/sample.png'));
await page.addInitScript(value => localStorage.setItem('eq-operator-name', value), operator);
async function api(method, endpoint, data) {
  const response = await page.request.fetch(base + endpoint, {method, data});
  const result = await response.json();
  assert.equal(response.status(), 200, JSON.stringify(result));
  return result.data;
}
async function check(label, action) { await action(); report.checks.push(label); console.log('PASS ' + label); }
async function attach() {
  const response = await page.request.post(base + '/attachments', {multipart: {
    ...meta(), ownerType: 'EQUIPMENT', ownerId: ids.equipment, fileKind: 'IMAGE',
    file: {name: '删除闭环临时配图.png', mimeType: 'image/png', buffer: png}}});
  assert.equal(response.status(), 200, await response.text());
  return (await response.json()).data;
}
const deletionButton = () => page.getByRole('button', {name: '删除设备', exact: true});
const profile = () => page.getByRole('tab', {name: '档案信息', exact: true}).click();
const deleteDialog = () => page.locator('.eq-equipment-delete-dialog');
async function openDeletion(blockers = 0) {
  await deletionButton().click();
  if (blockers) {
    await page.getByRole('dialog', {name: '暂时无法删除设备', exact: true}).waitFor();
    assert.equal(await deleteDialog().locator('.eq-deletion-review li').count(), blockers);
    assert.equal(await deleteDialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
  } else {
    await page.getByRole('dialog', {name: '确认删除这台设备？', exact: true}).waitFor();
    assert.equal(await deleteDialog().getByRole('button', {name: '确认删除', exact: true}).isEnabled(), true);
  }
}
async function cancelDeletion() {
  await deleteDialog().getByRole('button', {name: '取消', exact: true}).click();
  await deleteDialog().waitFor({state: 'hidden'});
}
async function deleteImage() {
  await page.getByRole('tab', {name: '附件', exact: true}).click();
  const row = page.locator('.eq-supplier-item').filter({hasText: '删除闭环临时配图.png'});
  await row.getByRole('button', {name: '删除', exact: true}).click();
  await page.getByRole('dialog', {name: '删除设备附件', exact: true}).getByRole('button', {name: '确认删除附件', exact: true}).click();
  await row.waitFor({state: 'hidden'});
}
try {
  const equipment = await api('POST', '/equipment', {...meta(), code: 'UIFLOW-' + tag, name: '删除闭环临时设备-' + tag,
    workshopId: '1', responsiblePerson: operator, enabled: true, profile: {typeCode: 'OTHER', model: null,
      installationLocation: null, manufacturer: null, factorySerialNo: null, purchasedOn: null,
      commissionedOn: null, expectedLifeYears: null, warrantyExpiresOn: null, managementStatus: 'IN_USE', technicalParameters: []}});
  ids.equipment = equipment.id;
  ids.supplier = (await api('POST', '/suppliers', {...meta(), name: operator, contactName: null, phone: null, remark: null, equipmentIds: [equipment.id]})).supplierId;
  ids.contract = (await api('POST', '/maintenance-contracts', {...meta(), serviceOrganization: operator, contractNumber: 'UIFLOW-' + tag,
    startDate: null, endDate: null, remark: null, equipmentIds: [equipment.id]})).contractId;
  ids.sensor = (await api('POST', '/sensors', {...meta(), reason: '临时验收', sensorCode: 'UIFLOW-' + tag,
    name: '删除闭环临时测点', equipmentId: equipment.id, sensorType: '温度', location: null, purpose: null, enabled: true})).sensorId;
  await attach();
  await page.goto('http://127.0.0.1:5174/');
  await page.locator('.asset-entry').filter({hasText: equipment.name}).click();
  await check('档案页隐藏删除限制，点击删除设备后才展示四类关联及处理入口', async () => {
    await page.locator('.eq-drawer-body .eq-grid').first().waitFor();
    assert.equal(await page.locator('.eq-deletion-review').count(), 0);
    assert.equal(await page.locator('.eq-drawer-foot').getByRole('button', {name: '重新检查', exact: true}).count(), 0);
    assert.equal(await deletionButton().isEnabled(), true);
    await page.screenshot({path: path.join(out, 'profile-without-blockers.png'), fullPage: true});
    await openDeletion(4);
    for (const name of ['管理附件', '处理供应商关联', '处理合同覆盖', '查看测点'])
      assert.equal(await page.getByRole('button', {name, exact: true}).isVisible(), true);
  });
  await page.locator('.eq-deletion-review').scrollIntoViewIfNeeded();
  await page.screenshot({path: path.join(out, 'blockers-desktop.png'), fullPage: true});
  await check('手机宽度下删除限制与操作按钮不溢出', async () => {
    await page.setViewportSize({width: 390, height: 844});
    await page.locator('.eq-deletion-review').scrollIntoViewIfNeeded();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    assert.equal(await deleteDialog().evaluate(el => el.scrollWidth <= el.clientWidth), true);
    await page.screenshot({path: path.join(out, 'blockers-mobile.png'), fullPage: true});
    await page.setViewportSize({width: 1440, height: 1100});
  });
  await check('Escape关闭检查弹窗并将焦点还给删除设备入口', async () => {
    await page.keyboard.press('Escape');
    await deleteDialog().waitFor({state: 'hidden'});
    assert.equal(await deletionButton().evaluate(el => el === document.activeElement), true);
    assert.equal(await page.locator('.eq-deletion-review').count(), 0);
    await openDeletion(4);
  });
  await check('删除附件后原阻塞自动消失，其余关联继续保护设备', async () => {
    await page.getByRole('button', {name: '管理附件', exact: true}).click();
    await deleteDialog().waitFor({state: 'hidden'});
    assert.equal(await page.getByRole('tab', {name: '附件', exact: true}).getAttribute('aria-selected'), 'true');
    await deleteImage(); await profile();
    await openDeletion(3);
    assert.equal(await page.getByRole('button', {name: '管理附件', exact: true}).count(), 0);
  });
  await check('供应商解绑后设备条件自动更新', async () => {
    await page.getByRole('button', {name: '处理供应商关联', exact: true}).click();
    await page.getByRole('button', {name: '解除关联', exact: true}).click();
    await page.getByRole('dialog', {name: '解除供应商关联'}).getByRole('button', {name: '确认解除关联', exact: true}).click();
    await page.getByRole('dialog', {name: '解除供应商关联'}).waitFor({state: 'hidden'});
    await profile(); await openDeletion(2);
  });
  await check('移出合同后设备条件自动更新', async () => {
    await page.getByRole('button', {name: '处理合同覆盖', exact: true}).click();
    await page.getByRole('button', {name: '移出本设备', exact: true}).click();
    await page.getByRole('dialog', {name: '移出合同覆盖'}).getByRole('button', {name: '确认移出设备', exact: true}).click();
    await page.getByRole('dialog', {name: '移出合同覆盖'}).waitFor({state: 'hidden'});
    await profile(); await openDeletion(1);
  });
  await check('删除最后一个无历史测点后，再点删除设备直接进入确认表单', async () => {
    await page.getByRole('button', {name: '查看测点', exact: true}).click();
    await page.locator('.eq-sensor-head').click();
    await page.locator('.eq-sensor-detail-bar').getByRole('button', {name: '删除', exact: true}).click();
    const dialog = page.getByRole('dialog', {name: '确认删除这个测点？', exact: true});
    await dialog.getByRole('textbox').fill('临时设备删除闭环验收');
    await dialog.getByRole('button', {name: '确认删除', exact: true}).click();
    await dialog.waitFor({state: 'hidden'});
    await profile(); await openDeletion(); await cancelDeletion();
  });
  await check('新上传附件只在删除弹窗展示限制，删除附件后直接进入确认', async () => {
    await page.getByRole('tab', {name: '附件', exact: true}).click();
    await page.locator('.eq-att-tools input[type=file]').setInputFiles({name: '删除闭环临时配图.png', mimeType: 'image/png', buffer: png});
    await page.getByText('删除闭环临时配图.png', {exact: true}).waitFor();
    assert.equal(await page.locator('.eq-deletion-review').count(), 0);
    await openDeletion(1);
    await page.getByRole('button', {name: '管理附件', exact: true}).click();
    await deleteImage(); await openDeletion(); await cancelDeletion();
  });
  await check('检查失败不会放行，连接恢复后弹窗自动恢复且无手动刷新入口', async () => {
    const pattern = `**/api/v1/equipment/${equipment.id}`;
    await page.route(pattern, route => route.fulfill({status: 503, json: {code: 'DATABASE_UNAVAILABLE', message: '验收：检查暂不可用', data: null}}));
    await deletionButton().click();
    await page.getByRole('dialog', {name: '暂时无法检查删除条件', exact: true}).waitFor();
    await deleteDialog().getByText('验收：检查暂不可用', {exact: false}).waitFor();
    assert.equal(await deleteDialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
    assert.equal(await deleteDialog().getByRole('button', {name: '重新检查', exact: true}).count(), 0);
    await page.unroute(pattern);
    await page.getByRole('dialog', {name: '确认删除这台设备？', exact: true}).waitFor();
    await cancelDeletion();
  });
  await check('每次点击均重新检查，检查完成前不展示旧的确认按钮', async () => {
    const pattern = `**/api/v1/equipment/${equipment.id}`;
    let release;
    const gate = new Promise(resolve => { release = resolve; });
    await page.route(pattern, async route => { await gate; await route.continue(); });
    try {
      await deletionButton().click();
      await page.getByRole('dialog', {name: '正在检查删除条件', exact: true}).waitFor();
      assert.equal(await deleteDialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
    } finally { release(); }
    await page.getByRole('dialog', {name: '确认删除这台设备？', exact: true}).waitFor();
    await page.unroute(pattern);
    await cancelDeletion();
  });
  await check('页面外新增附件后点击删除会获取新限制，不能沿用旧的允许状态', async () => {
    await attach();
    await openDeletion(1);
    await page.getByRole('button', {name: '管理附件', exact: true}).click();
    await deleteImage();
  });
  await check('确认期间新增关联被服务端拦截，并自动重查限制', async () => {
    await openDeletion();
    const dialog = page.getByRole('dialog', {name: '确认删除这台设备？', exact: true});
    await dialog.getByRole('textbox').fill('临时设备删除验收');
    await attach();
    await dialog.getByRole('button', {name: '确认删除', exact: true}).click();
    await page.getByRole('dialog', {name: '暂时无法删除设备', exact: true}).waitFor();
    await page.getByRole('button', {name: '管理附件', exact: true}).waitFor();
    assert.equal(await deleteDialog().getByRole('button', {name: '确认删除', exact: true}).count(), 0);
    await page.getByRole('button', {name: '管理附件', exact: true}).click();
    await deleteImage();
  });
  await check('清理完成后无需重开页面即可真实删除设备', async () => {
    await openDeletion();
    const dialog = page.getByRole('dialog', {name: '确认删除这台设备？', exact: true});
    await dialog.getByRole('textbox').fill('完成临时设备删除闭环验收');
    const waiting = page.waitForResponse(response => response.request().method() === 'DELETE' && response.url().endsWith('/equipment/' + equipment.id));
    await dialog.getByRole('button', {name: '确认删除', exact: true}).click();
    assert.equal((await waiting).status(), 200);
    await page.locator('.eq-toast').filter({hasText: equipment.name}).waitFor();
    assert.equal((await page.request.get(base + '/equipment/' + equipment.id)).status(), 404);
  });
  report.passed = true;
} finally {
  await writeFile(path.join(out, 'ui-report.json'), JSON.stringify(report, null, 2));
  await browser.close();
  console.log(`${report.checks.length} UI workflow checks completed; fixture IDs recorded for cleanup.`);
}
