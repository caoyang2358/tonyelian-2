// Verify separate parameter/rule workflows and real sustained alarm behavior on disposable records.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {mkdir, writeFile} from 'node:fs/promises';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {execFileSync} from 'node:child_process';
import {loadDbConfig} from './db-env.mjs';
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const db = loadDbConfig();
assert.equal(db.host, '127.0.0.1', 'Only the local development database is allowed.');
assert.equal(db.name, 'copper_phase2_dev');
function sql(statement) {
  return execFileSync(db.bin, ['--no-defaults', '--default-character-set=utf8mb4', '-h' + db.host, '-P' + db.port,
    '-u' + db.user, db.name, '-N', '-e', statement], {encoding: 'utf8', env: {...process.env, MYSQL_PWD: db.password}}).trim();
}
assert.equal(sql('SELECT 1'), '1');
const out = new URL('../.local/verify/parameter-edit-dialog/', import.meta.url);
await mkdir(out, {recursive: true});
const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
page.setDefaultTimeout(15000);
const base = 'http://127.0.0.1:5174';
const apiBase = process.env.PARAMETER_API_BASE ?? base + '/api/v1';
if (process.env.PARAMETER_API_BASE) {
  await page.route('**/api/v1/**', async route => {
    const request = new URL(route.request().url());
    await route.fulfill({response: await route.fetch({url: apiBase + request.pathname.slice('/api/v1'.length) + request.search})});
  });
}
const tag = randomUUID().slice(0, 8);
const operator = '参数规则拆分验收-' + tag;
const meta = extra => ({requestId: randomUUID(), operatorName: operator, ...extra});
const report = {checks: [], browserErrors: []};
page.on('pageerror', error => report.browserErrors.push(error.message));
await page.addInitScript(name => localStorage.setItem('eq-operator-name', name), operator);
async function api(method, endpoint, data, status = 200) {
  const response = await page.request.fetch(apiBase + endpoint, {method, data});
  const result = await response.json();
  assert.equal(response.status(), status, endpoint + ': ' + JSON.stringify(result));
  return result.data;
}
async function check(label, run) { await run(); report.checks.push(label); console.log('PASS ' + label); }
async function screenshot(name) { await page.screenshot({path: fileURLToPath(new URL(name + '.png', out)), fullPage: true}); }
let equipment, sensor, parameter;
let decimal;
const row = code => page.locator('.eq-sensor-param').filter({hasText: code});
const basic = () => page.getByRole('dialog', {name: '修改参数', exact: true});
const rules = () => page.getByRole('dialog', {name: '告警规则', exact: true});
async function readParameter() { return (await api('GET', '/sensors/' + sensor.sensorId)).parameters.find(p => p.parameterId === parameter.parameterId); }
async function saveDialog(dialog, button, expectedRule) {
  const pending = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith('/sensor-parameters/' + parameter.parameterId + '/configuration'));
  await dialog.getByRole('button', {name: button, exact: true}).click();
  const response = await pending;
  assert.equal(response.status(), 200, await response.text());
  assert.equal(Object.hasOwn(response.request().postDataJSON(), 'processId'), false);
  if (expectedRule === null) assert.equal(response.request().postDataJSON().rule, null);
  parameter = (await response.json()).data;
  await dialog.waitFor({state: 'hidden'});
  return parameter;
}
async function evaluate(value) { return (await api('POST', '/alert-events/evaluate', {parameterId: parameter.parameterId, value})).verdict; }
try {
  equipment = await api('POST', '/equipment', {...meta(), code: 'RULE-EQ-' + tag, name: operator, workshopId: '1',
    responsiblePerson: operator, enabled: true, profile: {typeCode: 'OTHER', model: null, installationLocation: null,
      manufacturer: null, factorySerialNo: null, purchasedOn: null, commissionedOn: null, expectedLifeYears: null,
      warrantyExpiresOn: null, managementStatus: 'IN_USE', technicalParameters: []}});
  sensor = await api('POST', '/sensors', {...meta(), sensorCode: 'RULE-' + tag, name: '临时规则验收测点',
    equipmentId: equipment.id, sensorType: null, location: null, purpose: null, enabled: true});
  await page.goto(base);
  await page.locator('.asset-entry').filter({hasText: operator}).click();
  await page.getByRole('tab', {name: '测点', exact: true}).click();
  await page.locator('.eq-sensor-head').first().click();
  await check('新增参数只显示基本信息，类型切换仍正确控制小数位', async () => {
    await page.getByRole('button', {name: '新增参数', exact: true}).click();
    const form = page.getByRole('dialog', {name: '新增参数', exact: true});
    assert.equal(await form.getByText(/正常上限|报警上限|同时配置告警|归属工序/).count(), 0);
    const type = form.getByRole('combobox', {name: '数据类型', exact: false});
    const places = form.getByRole('spinbutton', {name: '小数位', exact: true});
    for (const value of ['INTEGER', 'BOOLEAN', 'STRING', 'DECIMAL', 'INTEGER']) {
      await type.selectOption(value);
      assert.equal(await places.isDisabled(), value !== 'DECIMAL');
      assert.equal(await places.inputValue(), value === 'DECIMAL' ? '2' : '0');
    }
    await form.getByRole('textbox', {name: '参数编码', exact: false}).fill('INTEGER_TEST');
    await form.getByRole('textbox', {name: '参数名称', exact: false}).fill('整数验收参数');
    await screenshot('new-parameter');
    const saved = page.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/parameters'));
    await form.getByRole('button', {name: '新增参数', exact: true}).click();
    const response = await saved;
    assert.equal(response.status(), 200, await response.text());
    assert.equal(response.request().postDataJSON().rule, null);
    parameter = (await response.json()).data;
    assert.equal(parameter.rule, null); assert.equal(parameter.ruleVersionId, null); assert.equal(parameter.decimalPlaces, 0);
    await form.waitFor({state: 'hidden'});
  });
  await check('未配规则的参数可直接修改名称，仍不创建任何规则版本', async () => {
    await row('INTEGER_TEST').getByRole('button', {name: '编辑参数', exact: true}).click();
    const form = basic();
    assert.equal(await form.getByRole('textbox', {name: /报警|正常/}).count(), 0);
    assert.equal(await form.getByRole('textbox', {name: '参数编码', exact: true}).isDisabled(), true);
    assert.equal(await form.getByRole('spinbutton', {name: '小数位', exact: true}).isDisabled(), true);
    await form.getByText('参数编码用于数据采集对接，创建后不可修改。如需更换，请停用后新建参数。', {exact: true}).waitFor();
    await form.getByRole('textbox', {name: '参数名称', exact: false}).fill('更新后的整数参数');
    await saveDialog(form, '保存配置', null);
    assert.equal(parameter.rule, null);
    assert.equal((await api('GET', '/sensor-parameters/' + parameter.parameterId + '/rule-versions')).total, 0);
  });
  await check('独立告警规则入口只显示报警限值，空限值启用会被拦截', async () => {
    await row('INTEGER_TEST').getByRole('button', {name: '告警规则', exact: true}).click();
    const form = rules();
    assert.equal(await form.getByRole('textbox', {name: /正常/}).count(), 0);
    assert.equal(await form.getByRole('textbox', {name: '参数名称', exact: false}).count(), 0);
    assert.equal(await form.getByRole('spinbutton', {name: '持续异常秒数', exact: true}).count(), 0);
    await form.getByRole('button', {name: '保存规则', exact: true}).click();
    await form.getByText('启用告警时，请至少填写一个报警限值。', {exact: true}).waitFor();
    await form.getByRole('textbox', {name: '报警上限', exact: true}).fill('100');
    await screenshot('rule-desktop');
    await page.setViewportSize({width: 390, height: 844});
    assert.equal(await form.evaluate(el => el.scrollWidth <= el.clientWidth), true);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await screenshot('rule-mobile');
    await page.setViewportSize({width: 1440, height: 1000});
    await saveDialog(form, '保存规则');
    assert.equal(parameter.rule.triggerMode, 'IMMEDIATE');
    assert.equal(parameter.rule.alarmUpper, '100');
  });
  await check('仅修改参数名称不会改动已有规则或增加规则版本', async () => {
    const originalVersion = parameter.ruleVersionId;
    await row('INTEGER_TEST').getByRole('button', {name: '编辑参数', exact: true}).click();
    await basic().getByRole('textbox', {name: '参数名称', exact: false}).fill('仅更新基础名称');
    await saveDialog(basic(), '保存配置', null);
    assert.equal(parameter.ruleVersionId, originalVersion);
    assert.equal(Number(parameter.rule.alarmUpper), 100);
  });
  await check('立即触发实际创建事件，重复超限不重复创建，恢复后自然结束', async () => {
    assert.equal(await evaluate('150'), 'TRIGGERED');
    assert.equal(await evaluate('160'), 'ALREADY_ACTIVE');
    assert.equal(await evaluate('50'), 'RECOVERED');
    assert.equal(sql('SELECT COUNT(*) FROM p2_alert_event WHERE parameter_id=' + parameter.parameterId), '1');
  });
  await check('独立停用规则后停止告警，历史规则和事件均保留', async () => {
    await row('INTEGER_TEST').getByRole('button', {name: '告警规则', exact: true}).click();
    await rules().getByRole('checkbox', {name: /^启用告警/}).uncheck();
    await saveDialog(rules(), '保存规则');
    assert.equal(await evaluate('150'), 'NO_RULE');
    assert.equal((await api('GET', '/sensor-parameters/' + parameter.parameterId + '/rule-versions')).total, 2);
  });
  await check('持续异常需达到配置时长，短暂超限恢复后重新计时', async () => {
    await row('INTEGER_TEST').getByRole('button', {name: '告警规则', exact: true}).click();
    await rules().getByRole('checkbox', {name: /^启用告警/}).check();
    await rules().getByRole('combobox', {name: '触发方式', exact: true}).selectOption('SUSTAINED');
    await rules().getByRole('spinbutton', {name: '持续异常秒数', exact: true}).fill('2');
    await saveDialog(rules(), '保存规则');
    assert.equal(await evaluate('150'), 'PENDING');
    assert.equal(await evaluate('50'), 'NORMAL');
    await new Promise(resolve => setTimeout(resolve, 2100));
    assert.equal(await evaluate('150'), 'PENDING');
    assert.equal(sql('SELECT COUNT(*) FROM p2_alert_event WHERE parameter_id=' + parameter.parameterId), '1');
    let verdict;
    for (let index = 0; index < 5; index++) {
      await new Promise(resolve => setTimeout(resolve, 550));
      verdict = await evaluate('150');
      if (verdict === 'TRIGGERED') break;
      assert.equal(verdict, 'PENDING');
    }
    assert.equal(verdict, 'TRIGGERED');
    assert.equal(sql('SELECT COUNT(*) FROM p2_alert_event WHERE parameter_id=' + parameter.parameterId), '2');
    assert.equal(sql('SELECT TIMESTAMPDIFF(MICROSECOND,started_at,triggered_at)>=2000000 FROM p2_alert_event WHERE parameter_id=' + parameter.parameterId + ' ORDER BY event_id DESC LIMIT 1'), '1');
    assert.equal(await evaluate('50'), 'RECOVERED');
  });
  await check('DECIMAL 基础配置可改精度且保留历史正常范围及告警规则', async () => {
    decimal = await api('POST', '/sensors/' + sensor.sensorId + '/parameters', {...meta(), parameterCode: 'DECIMAL_TEST', name: '小数验收参数',
      dataType: 'DECIMAL', decimalPlaces: 2, unitCode: null, samplingIntervalSeconds: null, enabled: true,
      rule: {normalLower: '0', normalUpper: '80', alarmLower: null, alarmUpper: '100', unitCode: null, triggerMode: 'IMMEDIATE', durationSeconds: null, enabled: true}});
    await page.getByRole('button', {name: '新增参数', exact: true}).click();
    await page.getByRole('dialog', {name: '新增参数', exact: true}).getByRole('button', {name: '取消', exact: true}).click();
    // Re-open the sensor to read the API-created parameter through the normal detail loader.
    await page.locator('.eq-sensor-head').first().click();
    await page.locator('.eq-sensor-head').first().click();
    await row('DECIMAL_TEST').getByRole('button', {name: '编辑参数', exact: true}).click();
    await basic().getByRole('spinbutton', {name: '小数位', exact: true}).fill('4');
    const integer = parameter;
    parameter = decimal;
    await saveDialog(basic(), '保存配置', null);
    assert.equal(parameter.decimalPlaces, 4);
    assert.equal(parameter.ruleVersionId, decimal.ruleVersionId);
    assert.equal(Number(parameter.rule.normalUpper), 80);
    parameter = integer;
  });
  await check('窄屏参数行的独立操作入口无横向溢出，历史记录仍可查看', async () => {
    await page.setViewportSize({width: 390, height: 844});
    assert.equal(await row('INTEGER_TEST').evaluate(el => el.scrollWidth <= el.clientWidth), true);
    await screenshot('parameter-actions-mobile');
    await row('INTEGER_TEST').getByRole('button', {name: '读数历史', exact: true}).click();
    await page.getByRole('dialog', {name: '参数读数与规则', exact: true}).getByRole('tab', {name: '规则版本', exact: true}).click();
    await page.getByRole('dialog', {name: '参数读数与规则', exact: true}).getByText('v3', {exact: true}).waitFor();
  });
  assert.deepEqual(report.browserErrors, []);
  report.passed = true;
} finally {
  if (!report.passed) await screenshot('failure').catch(() => {});
  try {
    if (sensor) {
      const detail = await api('GET', '/sensors/' + sensor.sensorId);
      assert.equal(detail.sensorCode, 'RULE-' + tag);
      for (const item of detail.parameters) {
        assert.match(String(item.parameterId), /^\d+$/);
        sql('DELETE FROM p2_alert_event WHERE parameter_id=' + item.parameterId);
      }
      await api('DELETE', '/sensors/' + sensor.sensorId, {...meta(), expectedVersion: detail.version, reason: '临时规则验收结束', confirmed: true});
    }
    if (equipment) {
      const detail = await api('GET', '/equipment/' + equipment.id);
      assert.equal(detail.code, 'RULE-EQ-' + tag);
      await api('DELETE', '/equipment/' + equipment.id, {...meta(), expectedVersion: detail.version, reason: '临时规则验收结束', confirmed: true});
    }
    report.cleaned = true;
  } finally {
    await writeFile(new URL('report.json', out), JSON.stringify(report, null, 2));
    await browser.close();
    console.log(report.checks.length + ' parameter/rule workflow checks completed.');
  }
}
