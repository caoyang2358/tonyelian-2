// UI regression: intercept writes so supplier and contract relationships remain unchanged.
import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/relationship-dialogs');
await mkdir(out, {recursive: true});
const base = 'http://127.0.0.1:5174';
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH
  ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
page.setDefaultTimeout(10000);
const results = [];
const errors = [];
page.on('pageerror', error => errors.push(error.message));
page.on('dialog', async dialog => { errors.push(`Unexpected native dialog: ${dialog.message()}`); await dialog.dismiss(); });
async function check(label, action) { await action(); results.push(label); console.log(`PASS ${label}`); }
const envelope = data => ({code: 'OK', message: '成功', data, timestamp: new Date().toISOString()});
try {
  await page.goto(base);
  const equipmentData = await (await page.request.get(`${base}/api/v1/equipment?pageSize=100`)).json();
  let equipment;
  for (const candidate of equipmentData.data.items) {
    const [suppliers, contracts] = await Promise.all(['suppliers', 'maintenance-contracts'].map(async endpoint =>
      (await (await page.request.get(`${base}/api/v1/${endpoint}?equipmentId=${candidate.id}&pageSize=100`)).json()).data.items));
    if (suppliers.length && contracts.length) { equipment = candidate; break; }
  }
  const fallbackListings = new Map();
  if (!equipment) {
    // Existing data may have been unbound by the user. Display read-only fixtures without changing it.
    equipment = equipmentData.data.items[0];
    for (const endpoint of ['suppliers', 'maintenance-contracts']) {
      const global = await (await page.request.get(`${base}/api/v1/${endpoint}?pageSize=100`)).json();
      assert.ok(global.data.items.length, `需要一条${endpoint}档案用于拦截式验收`);
      const listing = envelope({items: [global.data.items[0]], page: 1, pageSize: 100, total: 1});
      fallbackListings.set(endpoint, listing);
      await page.route(`**/api/v1/${endpoint}?**`, route => route.fulfill({json: listing}));
    }
  }
  const equipmentId = String(equipment.id);
  await page.locator('.asset-entry').filter({hasText: equipment.name}).first().click();
  for (const kind of ['supplier', 'contract']) {
    const supplier = kind === 'supplier';
    const endpoint = supplier ? 'suppliers' : 'maintenance-contracts';
    const tab = supplier ? '供应商' : '维保合同';
    const label = supplier ? '解除关联' : '移出本设备';
    const title = supplier ? '解除供应商关联' : '移出合同覆盖';
    await page.getByRole('tab', {name: tab, exact: true}).click();
    const trigger = () => page.getByRole('button', {name: label, exact: true}).first();
    await trigger().waitFor();
    const listing = fallbackListings.get(endpoint)
      ?? await (await page.request.get(`${base}/api/v1/${endpoint}?equipmentId=${equipmentId}&pageSize=100`)).json();
    const row = listing.data.items[0];
    const id = String(supplier ? row.supplierId : row.contractId);
    const realDetail = (await (await page.request.get(`${base}/api/v1/${endpoint}/${id}`)).json()).data;
    // An extra relationship verifies that the existing whole-list update keeps other equipment.
    const originalIds = [...new Set([...realDetail.equipmentIds, equipmentId, '3'])];
    const detail = {...realDetail, equipmentIds: originalIds};
    let writes = 0;
    let mode = 'failure';
    let completed = false;
    let release;
    const gate = new Promise(resolve => { release = resolve; });
    const routePattern = `**/api/v1/${endpoint}**`;
    const handler = async route => {
      const request = route.request();
      const url = new URL(request.url());
      if (request.method() === 'PUT') {
        assert.equal(url.pathname, `/api/v1/${endpoint}/${id}`);
        writes += 1;
        const body = request.postDataJSON();
        assert.deepEqual(body.equipmentIds, originalIds.filter(value => value !== equipmentId));
        assert.equal(body.expectedVersion, detail.version);
        for (const key of supplier ? ['name', 'contactName', 'phone', 'remark']
          : ['serviceOrganization', 'contractNumber', 'startDate', 'endDate', 'remark']) {
          assert.equal(body[key], detail[key]);
        }
        if (mode === 'failure') return route.fulfill({status: 503, json: {
          code: 'DATABASE_UNAVAILABLE', message: '暂时无法保存，请稍后重试。', data: null}});
        await gate;
        completed = true;
        return route.fulfill({json: envelope({...detail, ...body, version: detail.version + 1})});
      }
      if (url.pathname === `/api/v1/${endpoint}/${id}`) return route.fulfill({json: envelope(detail)});
      if (completed && url.pathname === `/api/v1/${endpoint}`) {
        return route.fulfill({json: envelope({...listing.data,
          items: listing.data.items.filter(item => String(supplier ? item.supplierId : item.contractId) !== id),
          total: listing.data.total - 1})});
      }
      return route.continue();
    };
    await page.route(routePattern, handler);
    await trigger().click();
    const dialog = page.getByRole('dialog', {name: title, exact: true});
    await check(`${tab}：显示对象与当前设备信息，取消按钮默认聚焦`, async () => {
      await dialog.waitFor();
      assert.ok((await dialog.innerText()).includes(equipment.name));
      assert.ok((await dialog.innerText()).includes(supplier ? row.name : row.serviceOrganization));
      assert.equal(await dialog.getByRole('button', {name: '取消', exact: true}).evaluate(el => el === document.activeElement), true);
      assert.equal(writes, 0);
    });
    await page.screenshot({path: path.join(out, `${kind}-desktop.png`)});
    await check(`${tab}：键盘焦点保留在弹窗内`, async () => {
      for (let i = 0; i < 9; i++) {
        await page.keyboard.press('Tab');
        assert.equal(await dialog.evaluate(el => el.contains(document.activeElement)), true);
      }
    });
    await check(`${tab}：取消及 Escape 均关闭弹窗且不提交`, async () => {
      await dialog.getByRole('button', {name: '取消', exact: true}).click();
      await dialog.waitFor({state: 'hidden'});
      assert.equal(await trigger().evaluate(el => el === document.activeElement), true);
      await trigger().click(); await page.keyboard.press('Escape');
      await dialog.waitFor({state: 'hidden'}); assert.equal(writes, 0);
      assert.equal(await page.getByRole('tab', {name: tab, exact: true}).isVisible(), true);
    });
    await check(`${tab}：关闭按钮及遮罩均能取消`, async () => {
      await trigger().click(); await dialog.getByRole('button', {name: '关闭确认窗口'}).click();
      await dialog.waitFor({state: 'hidden'});
      await trigger().click(); await page.mouse.click(5, 5);
      await dialog.waitFor({state: 'hidden'}); assert.equal(writes, 0);
    });
    await trigger().click();
    await check(`${tab}：手机窄屏内容与按钮完整可见`, async () => {
      await page.setViewportSize({width: 390, height: 844});
      const rect = await dialog.boundingBox();
      assert.ok(rect.x >= 0 && rect.x + rect.width <= 390);
      assert.ok(rect.y >= 0 && rect.y + rect.height <= 844);
      await page.screenshot({path: path.join(out, `${kind}-mobile.png`)});
      await page.setViewportSize({width: 1440, height: 1000});
    });
    await check(`${tab}：失败保留弹窗并提示，可再次确认`, async () => {
      await dialog.getByRole('button', {name: /^确认/}).click();
      await dialog.getByRole('alert').waitFor();
      assert.equal(await dialog.isVisible(), true); assert.equal(writes, 1);
      assert.equal(await dialog.getByRole('button', {name: /^确认/}).isEnabled(), true);
    });
    mode = 'success';
    await check(`${tab}：处理中防重复提交，阻止关闭并保留其他设备关联`, async () => {
      await dialog.getByRole('button', {name: /^确认/}).evaluate(el => { el.click(); el.click(); });
      await dialog.getByRole('button', {name: '正在处理…'}).waitFor();
      await page.keyboard.press('Escape');
      assert.equal(await dialog.isVisible(), true);
      assert.equal(await dialog.getByRole('button', {name: '取消', exact: true}).isDisabled(), true);
      assert.equal(await dialog.getByRole('button', {name: '关闭确认窗口'}).isDisabled(), true);
      release();
      await dialog.waitFor({state: 'hidden'});
      assert.equal(writes, 2);
      await page.getByRole('status').filter({hasText: supplier ? '已解除' : '已移出'}).waitFor();
    });
    await page.unroute(routePattern, handler);
  }
  // Table opens a non-inline equipment drawer: Esc must only close its nested confirmation.
  await page.reload();
  await page.getByRole('button', {name: '台账表格', exact: true}).click();
  await page.locator('tbody tr').filter({hasText: equipment.name}).locator('.eq-row-link').first().click();
  const drawer = page.getByRole('dialog', {name: equipment.name, exact: true});
  await drawer.getByRole('tab', {name: '供应商', exact: true}).click();
  await drawer.getByRole('button', {name: '解除关联', exact: true}).first().click();
  await check('台账抽屉：Escape 仅关闭关联确认，不关闭设备详情', async () => {
    await page.keyboard.press('Escape');
    await page.getByRole('dialog', {name: '解除供应商关联', exact: true}).waitFor({state: 'hidden'});
    assert.equal(await drawer.isVisible(), true);
  });
  assert.deepEqual(errors, []);
} finally {
  await writeFile(path.join(out, 'report.json'), JSON.stringify({checks: results, errors}, null, 2));
  await browser.close();
  console.log(`${results.length} checks completed; no real relationships were changed.`);
}
