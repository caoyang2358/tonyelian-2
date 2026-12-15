// 验收「新增设备时投用日期默认合理、不能落在未来」：
//  1) 接口层：未来投用日 400，字段错误落到 profile.commissionedOn，且今天/历史日期可保存；
//  2) 界面：新增弹窗打开时投用日期已填今天、日期上限为今天、有说明文字；
//  3) 界面：绕过日历手填未来日期，保存被拒、错误提示挂在投用日期下方、弹窗不关；
//  4) 改成今天可保存，档案数 +1，随后用界面删除清理。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT = process.env.SHOT ?? 'C:/Users/29514/AppData/Local/Temp/equipment-commissioned-date.png';
const BASE = process.env.API_BASE ?? 'http://127.0.0.1:18280/api/v1';
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';

const pad = value => String(value).padStart(2, '0');
const iso = date => `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
const today = new Date();
const todayText = iso(today);
const tomorrowText = iso(new Date(today.getFullYear(), today.getMonth(), today.getDate() + 1));

const sleep = ms => new Promise(r => setTimeout(r, ms));
const report = [];
const check = (name, ok, detail = '') => {
  report.push({name, ok, detail});
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok || !detail ? '' : `  -> ${detail}`}`);
};

async function api(method, pathname, body) {
  const response = await fetch(BASE + pathname, {
    method,
    headers: body ? {'Content-Type': 'application/json'} : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  return {status: response.status, payload: await response.json()};
}

const reference = (await api('GET', '/reference-data')).payload.data;
const workshop = reference.workshops[0];
const type = reference.equipmentTypes[0];
const status = reference.equipmentManagementStatuses[0];
const stamp = Date.now().toString().slice(-6);

function payload(code, commissionedOn) {
  return {
    requestId: crypto.randomUUID(), operatorName: '投用日期验收',
    code, name: `投用日期验收${stamp}`, workshopId: String(workshop.id),
    responsiblePerson: null, enabled: true,
    profile: {
      typeCode: type.code, model: null, processId: null, installationLocation: null,
      manufacturer: null, factorySerialNo: null, purchasedOn: null, commissionedOn,
      expectedLifeYears: null, warrantyExpiresOn: null, managementStatus: status.code,
      technicalParameters: [],
    },
  };
}

console.log(`服务端今天按本机日期核对：${todayText}，未来样本：${tomorrowText}`);

// ---------------------------------------------------------------- 1. 接口层
const future = await api('POST', '/equipment', payload(`FUT-${stamp}`, tomorrowText));
const futureField = future.payload?.data?.fields?.['profile.commissionedOn'] ?? null;
check('接口拒绝未来投用日（400）', future.status === 400, `${future.status} ${JSON.stringify(future.payload).slice(0, 200)}`);
check('字段错误落在 profile.commissionedOn', typeof futureField === 'string' && futureField.includes('不能晚于今天'), String(futureField));

const okToday = await api('POST', '/equipment', payload(`TOD-${stamp}`, todayText));
check('接口接受今天投用（200）', okToday.status === 200, JSON.stringify(okToday.payload).slice(0, 200));
check('服务端保存的投用日就是今天', okToday.payload?.data?.profile?.commissionedOn === todayText, String(okToday.payload?.data?.profile?.commissionedOn));
if (okToday.status === 200) {
  const removed = await api('DELETE', `/equipment/${okToday.payload.data.id}`, {
    requestId: crypto.randomUUID(), operatorName: '投用日期验收',
    expectedVersion: okToday.payload.data.version, reason: '投用日期验收清理', confirmed: true,
  });
  check('接口样本已删除', removed.status === 200, JSON.stringify(removed.payload).slice(0, 120));
}

// ---------------------------------------------------------------- 2-4. 界面
const targets = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = targets.find(item => item.type === 'page');
const socket = new WebSocket(page.webSocketDebuggerUrl);
const pending = new Map();
let nextId = 0;
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  const resolve = pending.get(message.id);
  if (resolve) { pending.delete(message.id); resolve(message); }
});
const send = (method, params = {}) => new Promise((resolve, reject) => {
  const id = ++nextId;
  pending.set(id, resolve);
  socket.send(JSON.stringify({id, method, params}));
  setTimeout(() => reject(new Error(`CDP 超时：${method}`)), 15000);
});
await new Promise(resolve => socket.addEventListener('open', resolve));
await send('Runtime.enable');
await send('Page.enable');

const evaluate = async expression => {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (result.result?.exceptionDetails) throw new Error(JSON.stringify(result.result.exceptionDetails));
  return result.result?.result?.value;
};

await send('Page.navigate', {url: PAGE});
await sleep(3200);

await evaluate(`
  window.__summary = function() {
    const span = [...document.querySelectorAll('.equipment-summary > span')].find(s => s.textContent.includes('设备档案'));
    const match = span?.textContent.match(/(\\d+)/);
    return match ? Number(match[1]) : null;
  };
  window.__field = function(labelText) {
    return [...document.querySelectorAll('.eq-form-field')]
      .find(item => item.querySelector('span')?.textContent.replace('*', '').trim() === labelText) ?? null;
  };
  window.__setField = function(labelText, value, isSelect) {
    const el = window.__field(labelText)?.querySelector(isSelect ? 'select' : 'input');
    if (!el) return 'no-field';
    const proto = isSelect ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, value);
    el.dispatchEvent(new Event(isSelect ? 'change' : 'input', {bubbles: true}));
    return true;
  };
  window.__firstOption = function(labelText) {
    const el = window.__field(labelText)?.querySelector('select');
    return [...(el?.querySelectorAll('option') ?? [])].map(o => o.value).find(v => v) ?? '';
  };
  window.__dialogButton = function(text) {
    return [...document.querySelectorAll('.eq-dialog-foot button')].find(item => item.textContent.trim() === text) ?? null;
  };
  true;
`);

const before = await evaluate(`window.__summary()`);
await evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '新增设备')?.click()`);
await sleep(900);

const defaults = await evaluate(`(() => {
  const field = window.__field('投用日期');
  const input = field?.querySelector('input');
  return {value: input?.value ?? null, max: input?.getAttribute('max') ?? null,
    title: input?.getAttribute('title') ?? null,
    hint: field?.querySelector('.eq-form-hint')?.textContent ?? null};
})()`);
check(`新增弹窗里投用日期默认 ${todayText}`, defaults.value === todayText, JSON.stringify(defaults));
check('日期上限锁到今天（日历里选不到未来）', defaults.max === todayText, String(defaults.max));
check('说明改挂 title，不再占一行小字', defaults.hint === null && Boolean(defaults.title?.includes('不能晚于今天')), JSON.stringify(defaults));

const dialogChrome = await evaluate(`(() => {
  const wrap = document.querySelector('.eq-dialog-wrap');
  return {subtitle: wrap?.querySelector('.eq-dialog-head p')?.textContent ?? null,
    footText: wrap?.querySelector('.eq-dialog-foot')?.textContent ?? '',
    bodyText: wrap?.textContent ?? ''};
})()`);
check('新增弹窗头部只有标题，没有说明句', dialogChrome.subtitle === null, String(dialogChrome.subtitle));
check('底部不再显示请求编号', !dialogChrome.footText.includes('请求编号'), String(dialogChrome.footText));
check('弹窗内不再出现「一次填完…」类填充话', !dialogChrome.bodyText.includes('一次填完'), '');

// 填完必填项，先故意填未来日期
const workshopValue = await evaluate(`window.__firstOption('所属车间')`);
const typeValue = await evaluate(`window.__firstOption('设备类型')`);
const statusValue = await evaluate(`window.__firstOption('管理状态')`);
if (!workshopValue || !typeValue || !statusValue) throw new Error('下拉选项不可用，无法继续');

await evaluate(`window.__setField('设备编码', ${JSON.stringify(`UID-${stamp}`)}, false)`);
await evaluate(`window.__setField('设备名称', ${JSON.stringify(`界面投用日期验收${stamp}`)}, false)`);
await evaluate(`window.__setField('所属车间', ${JSON.stringify(workshopValue)}, true)`);
await evaluate(`window.__setField('设备类型', ${JSON.stringify(typeValue)}, true)`);
await evaluate(`window.__setField('管理状态', ${JSON.stringify(statusValue)}, true)`);
await evaluate(`window.__setField('操作人', '投用日期验收', false)`);
await evaluate(`window.__setField('投用日期', ${JSON.stringify(tomorrowText)}, false)`);
await evaluate(`window.__dialogButton('保存并新增')?.click()`);

let fieldError = null;
for (let i = 0; i < 20; i += 1) {
  await sleep(300);
  fieldError = await evaluate(`window.__field('投用日期')?.querySelector('.eq-form-error')?.textContent ?? null`);
  if (fieldError) break;
}
check('未来投用日被拒并给出字段错误', Boolean(fieldError?.includes('不能晚于今天')), String(fieldError));
check('保存失败时弹窗保持打开', (await evaluate(`Boolean(document.querySelector('.eq-dialog-wrap'))`)) === true);
check('被拒时没有新增档案', (await evaluate(`window.__summary()`)) === before, `before=${before} after=${await evaluate(`window.__summary()`)}`);

// 改成今天再保存
await evaluate(`window.__setField('投用日期', ${JSON.stringify(todayText)}, false)`);
await evaluate(`window.__dialogButton('保存并新增')?.click()`);
let after = null;
for (let i = 0; i < 24; i += 1) {
  await sleep(300);
  after = await evaluate(`window.__summary()`);
  if (after === before + 1) break;
}
check('改成今天后可保存，档案数 +1', after === before + 1, `${before} -> ${after}`);

const capture = await send('Page.captureScreenshot', {format: 'png'});
writeFileSync(OUT, Buffer.from(capture.result.data, 'base64'));

// 界面删除，库回到原值
await sleep(400);
await evaluate(`[...document.querySelectorAll('.eq-drawer-foot button')].find(b => b.textContent.trim() === '删除设备')?.click()`);
await sleep(700);
await evaluate(`window.__setField('删除原因', '投用日期验收清理', false)`);
await evaluate(`[...document.querySelectorAll('.eq-confirm-actions button')].find(b => b.textContent.includes('确认删除'))?.click()`);
let cleaned = null;
for (let i = 0; i < 24; i += 1) {
  await sleep(300);
  cleaned = await evaluate(`window.__summary()`);
  if (cleaned === before) break;
}
check('界面删除后档案数回到原值', cleaned === before, `${after} -> ${cleaned}`);

// 兜底清理
const leftover = (await api('GET', `/equipment?keyword=${encodeURIComponent(`UID-${stamp}`)}`)).payload.data.items;
for (const item of leftover) {
  const detail = (await api('GET', `/equipment/${item.id}`)).payload.data;
  const result = await api('DELETE', `/equipment/${item.id}`, {
    requestId: crypto.randomUUID(), operatorName: '投用日期验收',
    expectedVersion: detail.version, reason: '投用日期验收清理', confirmed: true,
  });
  check(`残留设备 ${item.code} 已清理`, result.status === 200, JSON.stringify(result.payload).slice(0, 120));
}

const failed = report.filter(item => !item.ok);
console.log(`\n通过 ${report.length - failed.length} 项，失败 ${failed.length} 项`);
console.log(`截图：${OUT}`);
socket.close();
process.exit(failed.length === 0 ? 0 : 1);
