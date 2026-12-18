// Verify the requested business copy and its real API behavior using a disposable equipment/sensor.
import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {randomUUID} from 'node:crypto';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const out = path.join(root, '.local/verify/sensor-form-copy');
await mkdir(out, {recursive: true});
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
page.setDefaultTimeout(15000);
const base = process.env.SENSOR_FORM_API_BASE ?? 'http://127.0.0.1:5174/api/v1';
if (process.env.SENSOR_FORM_API_BASE) {
  await page.route('**/api/v1/**', async route => {
    const request = new URL(route.request().url());
    await route.fulfill({response: await route.fetch({url: base + request.pathname.slice('/api/v1'.length) + request.search})});
  });
}
const tag = randomUUID().slice(0, 8);
const operator = '新增测点参数文案验收-' + tag;
const meta = extra => ({requestId: randomUUID(), operatorName: operator, ...extra});
const report = {checks: [], ids: {}, browserErrors: []};
page.on('pageerror', error => report.browserErrors.push(error.message));
await page.addInitScript(name => localStorage.setItem('eq-operator-name', name), operator);
async function api(method, endpoint, data, expected = 200, apiBase = base) {
  const response = await page.request.fetch(apiBase + endpoint, {method, data});
  const result = await response.json();
  assert.equal(response.status(), expected, endpoint + ': ' + JSON.stringify(result));
  return result.data;
}
async function check(label, run) { await run(); report.checks.push(label); console.log('PASS ' + label); }
const sensorCode = 'COPY-' + tag;
const rule = {normalLower: '0', normalUpper: '80', alarmLower: null, alarmUpper: '100', unitCode: null,
  triggerMode: 'IMMEDIATE', durationSeconds: null, enabled: true};
let equipment;
let sensor;
let parameterId;
async function configure(enabled, configuredRule = rule) {
  const detail = await api('GET', '/sensors/' + sensor.sensorId);
  const parameter = detail.parameters.find(item => item.parameterId === parameterId);
  return api('PUT', '/sensor-parameters/' + parameterId + '/configuration', {...meta(), expectedVersion: parameter.version,
    name: parameter.name, unitCode: null, decimalPlaces: 2, samplingIntervalSeconds: null, enabled, rule: configuredRule});
}
async function sensorEnabled(enabled) {
  const detail = await api('GET', '/sensors/' + sensor.sensorId);
  return api('PUT', '/sensors/' + sensor.sensorId, {...meta(), expectedVersion: detail.version, reason: '临时验收启停用',
    sensorCode, name: detail.name, equipmentId: equipment.id, sensorType: detail.sensorType, location: detail.location, purpose: detail.purpose, enabled});
}
async function evaluate(value) {
  return (await api('POST', '/alert-events/evaluate', {parameterId, value}, 200, process.env.SENSOR_EVALUATION_BASE ?? base)).verdict;
}
try {
  equipment = await api('POST', '/equipment', {...meta(), code: 'COPY-EQ-' + tag, name: operator,
    workshopId: '1', responsiblePerson: operator, enabled: true, profile: {typeCode: 'OTHER', model: null, 
      installationLocation: null, manufacturer: null, factorySerialNo: null, purchasedOn: null, commissionedOn: null,
      expectedLifeYears: null, warrantyExpiresOn: null, managementStatus: 'IN_USE', technicalParameters: []}});
  report.ids.equipment = equipment.id;
  await page.goto('http://127.0.0.1:5174/');
  await page.locator('.asset-entry').filter({hasText: operator}).click();
  await page.getByRole('tab', {name: '测点', exact: true}).click();
  await page.getByRole('button', {name: '新增测点', exact: true}).click();
  const sensorForm = page.getByRole('dialog', {name: '新增测点', exact: true});
  await check('新增测点的副标题、编码、类型、监测用途和启用说明符合要求', async () => {
    await sensorForm.getByText('保存后可添加监测参数；接入采集来源后查看读数。', {exact: true}).waitFor();
    assert.equal(await sensorForm.getByPlaceholder('如 TEMP-011（编码不可重复）').isVisible(), true);
    assert.equal(await sensorForm.getByPlaceholder('如：温度 / 压力 / 速度').isVisible(), true);
    assert.equal(await sensorForm.getByRole('textbox', {name: '监测用途', exact: true}).isVisible(), true);
    assert.equal(await sensorForm.getByRole('checkbox', {name: '启用（取消勾选即停用，历史数据保留）', exact: true}).isChecked(), true);
    await page.screenshot({path: path.join(out, 'new-sensor-desktop.png'), fullPage: true});
  });
  await check('新增测点窄屏显示完整且无横向溢出', async () => {
    await page.setViewportSize({width: 390, height: 844});
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({path: path.join(out, 'new-sensor-mobile.png'), fullPage: true});
    await page.setViewportSize({width: 1440, height: 1000});
  });
  await check('实际新增测点后处于待配置，不虚构数据源', async () => {
    await sensorForm.getByPlaceholder('如 TEMP-011（编码不可重复）').fill(sensorCode);
    await sensorForm.getByRole('textbox', {name: '测点名称', exact: false}).fill('文案验收温度测点');
    await sensorForm.getByRole('textbox', {name: '监测用途', exact: true}).fill('监测温度变化');
    const saved = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/sensors'));
    await sensorForm.getByRole('button', {name: '新增测点', exact: true}).click();
    const response = await saved;
    assert.equal(response.status(), 200);
    sensor = (await response.json()).data;
    report.ids.sensor = sensor.sensorId;
    assert.equal(sensor.configurationState, 'PENDING');
    assert.equal(sensor.dataSource, null);
    assert.equal(sensor.parameterCount, 0);
    assert.equal(sensor.purpose, '监测温度变化');
    await sensorForm.waitFor({state: 'hidden'});
  });
  await check('后端拒绝重复测点编码', async () => {
    await api('POST', '/sensors', {...meta(), sensorCode, name: '重复编码验收', equipmentId: equipment.id,
      sensorType: null, location: null, purpose: null, enabled: true}, 409);
  });
  await page.locator('.eq-sensor-head').first().click();
  await page.getByRole('button', {name: '新增参数', exact: true}).click();
  const parameterForm = page.getByRole('dialog', {name: '新增参数', exact: true});
  await check('新增参数的副标题使用实际测点编码，所有字段说明符合要求', async () => {
    await parameterForm.getByText(`所属测点：${sensorCode} · 保存后可被采集映射引用`, {exact: true}).waitFor();
    assert.equal(await parameterForm.getByPlaceholder('如 PRESSURE（编码不可重复）').isVisible(), true);
    assert.equal(await parameterForm.getByRole('combobox', {name: '数据类型', exact: false}).locator('option:checked').innerText(), '数值（DECIMAL）');
    assert.equal(await parameterForm.getByPlaceholder('留空表示不设固定周期').isVisible(), true);
    assert.equal(await parameterForm.getByRole('combobox', {name: /归属工序|所属工序/}).count(), 0);
    assert.equal(await parameterForm.getByRole('checkbox', {name: '启用（停用后不再参与后续判断，历史读数保留）', exact: true}).isChecked(), true);
    assert.equal(await parameterForm.getByRole('checkbox', {name: /配置告警规则/}).count(), 0);
    assert.equal(await parameterForm.getByRole('textbox', {name: /报警上限|正常上限/}).count(), 0);
    await page.screenshot({path: path.join(out, 'new-parameter-desktop.png'), fullPage: true});
  });
  await check('新增参数窄屏显示完整且无横向溢出', async () => {
    await page.setViewportSize({width: 390, height: 844});
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({path: path.join(out, 'new-parameter-mobile.png'), fullPage: true});
    await page.setViewportSize({width: 1440, height: 1000});
  });
  await check('不指定采样周期和规则时，后端实际保存为 null 且不生成规则', async () => {
    await parameterForm.getByPlaceholder('如 PRESSURE（编码不可重复）').fill('PRESSURE');
    await parameterForm.getByRole('textbox', {name: '参数名称', exact: false}).fill('出口压力');
    const saved = page.waitForResponse(response => response.request().method() === 'POST' && response.url().endsWith('/parameters'));
    await parameterForm.getByRole('button', {name: '新增参数', exact: true}).click();
    const response = await saved;
    assert.equal(response.status(), 200, await response.text());
    const parameter = (await response.json()).data;
    parameterId = parameter.parameterId;
    report.ids.parameter = parameterId;
    assert.equal(parameter.dataType, 'DECIMAL');
    assert.equal(parameter.samplingIntervalSeconds, null);
    assert.equal(Object.hasOwn(parameter, 'processId'), false);
    assert.equal(parameter.rule, null);
    assert.equal(parameter.ruleVersionId, null);
    await parameterForm.waitFor({state: 'hidden'});
    const detail = await api('GET', '/sensors/' + sensor.sensorId);
    assert.equal(detail.configurationState, 'PENDING');
    assert.equal(detail.parameters[0].ruleConfigured, false);
    assert.equal((await api('GET', '/sensor-parameters/' + parameterId + '/rule-versions')).total, 0);
    assert.equal(await evaluate('150'), 'NO_RULE');
  });
  await check('重复参数编码返回 409，不重复创建参数', async () => {
    await api('POST', '/sensors/' + sensor.sensorId + '/parameters', {...meta(), parameterCode: 'PRESSURE', name: '重复参数',
      dataType: 'DECIMAL', unitCode: null, decimalPlaces: 2, samplingIntervalSeconds: null, enabled: true, rule: null}, 409);
    assert.equal((await api('GET', '/sensors/' + sensor.sensorId)).parameterCount, 1);
  });
  if (process.env.SENSOR_FORM_UI_ONLY !== 'true') {
  await check('参数停用后超限读数和正常读数均不参与告警判断', async () => {
    await configure(false);
    assert.equal(await evaluate('150'), 'NO_RULE');
    assert.equal(await evaluate('50'), 'NO_RULE');
  });
  await check('测点停用后，其启用参数同样不参与告警判断', async () => {
    await configure(true);
    assert.equal(await evaluate('50'), 'NORMAL');
    await sensorEnabled(false);
    assert.equal(await evaluate('150'), 'NO_RULE');
    assert.equal(await evaluate('50'), 'NO_RULE');
  });
  await check('重新启用后可按规则判断；规则停用时不回退到旧规则', async () => {
    await sensorEnabled(true);
    assert.equal(await evaluate('50'), 'NORMAL');
    await configure(true, {...rule, enabled: false});
    assert.equal(await evaluate('150'), 'NO_RULE');
    const versions = await api('GET', '/sensor-parameters/' + parameterId + '/rule-versions');
    assert.equal(versions.total, 2);
    assert.equal(versions.items[0].rule.enabled, false);
  });
  } else { report.runtimeChecksSkipped = true; }
  assert.deepEqual(report.browserErrors, []);
  report.passed = true;
} finally {
  try {
    if (sensor) {
      const detail = await api('GET', '/sensors/' + sensor.sensorId);
      assert.equal(detail.sensorCode, sensorCode);
      await api('DELETE', '/sensors/' + sensor.sensorId, {...meta(), expectedVersion: detail.version, reason: '临时文案验收结束', confirmed: true});
    }
    if (equipment) {
      const detail = await api('GET', '/equipment/' + equipment.id);
      assert.equal(detail.code, 'COPY-EQ-' + tag);
      await api('DELETE', '/equipment/' + equipment.id, {...meta(), expectedVersion: detail.version, reason: '临时文案验收结束', confirmed: true});
    }
    report.cleaned = true;
  } finally {
    if (!report.passed) await page.screenshot({path: path.join(out, 'failure.png'), fullPage: true}).catch(() => {});
    await writeFile(path.join(out, 'report.json'), JSON.stringify(report, null, 2));
    await browser.close();
    console.log(report.checks.length + ' form copy and API checks completed.');
  }
}
