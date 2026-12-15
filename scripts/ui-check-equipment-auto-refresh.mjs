// 验收「页首不再有『刷新数据』按钮，数据改为自动更新」：
//  1) 页首统计条只剩三项统计，按钮已移除、不占位；
//  2) 本页新增/删除后统计立即跟上（回归原有行为）；
//  3) 别处（直接调用接口）新增设备后，窗口重新获得焦点，统计与列表自动对齐（10 秒节流已满足）；
//  4) 从其他页面回到设备管理时，统计自动对齐。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT = process.env.SHOT ?? 'C:/Users/29514/AppData/Local/Temp/equipment-auto-refresh.png';
const BASE = process.env.API_BASE ?? 'http://127.0.0.1:18280/api/v1';
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';

async function api(method, pathname, body) {
  const response = await fetch(BASE + pathname, {
    method,
    headers: body ? {'Content-Type': 'application/json'} : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  return {status: response.status, payload: await response.json()};
}

async function waitForTargets() {
  for (let i = 0; i < 40; i += 1) {
    try {
      const targets = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
      const page = targets.find(item => item.type === 'page');
      if (page) return page;
    } catch { /* 浏览器还没起来 */ }
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new Error('未找到可调试页面');
}

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const report = [];
const check = (name, ok, detail = '') => {
  report.push({name, ok, detail});
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok || !detail ? '' : `  -> ${detail}`}`);
};

const stamp = Date.now().toString().slice(-6);
const created = [];

/** 直接走接口建档，模拟"别的模块/别的用户"改了数据，本页没有经过任何本页操作。 */
async function createViaApi(code, name) {
  const reference = (await api('GET', '/reference-data')).payload.data;
  const workshop = reference.workshops[0];
  const type = reference.equipmentTypes[0];
  const status = reference.equipmentManagementStatuses[0];
  const body = {
    requestId: crypto.randomUUID(),
    operatorName: '自动刷新验收',
    code, name,
    workshopId: String(workshop.id),
    responsiblePerson: null,
    enabled: true,
    profile: {
      typeCode: type.code, model: null, processId: null, installationLocation: null,
      manufacturer: null, factorySerialNo: null, purchasedOn: null, commissionedOn: null,
      expectedLifeYears: null, warrantyExpiresOn: null, managementStatus: status.code,
      technicalParameters: [],
    },
  };
  const result = await api('POST', '/equipment', body);
  if (result.status !== 200) throw new Error(`接口建档失败 ${result.status} ${JSON.stringify(result.payload).slice(0, 200)}`);
  created.push({id: result.payload.data.id, code});
  return result.payload.data;
}

const before = (await api('GET', '/bootstrap/overview')).payload.data.counts;
console.log(`基线：设备档案 ${before.productionEquipment} 台、测点 ${before.sensors} 个、车间 ${before.workshops} 个`);

const page = await waitForTargets();
const socket = new WebSocket(page.webSocketDebuggerUrl);
const pending = new Map();
let nextId = 0;
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  const resolve = pending.get(message.id);
  if (resolve) { pending.delete(message.id); resolve(message); }
});
function send(method, params = {}) {
  return new Promise((resolve, reject) => {
    const id = ++nextId;
    pending.set(id, resolve);
    socket.send(JSON.stringify({id, method, params}));
    setTimeout(() => reject(new Error(`CDP 超时：${method}`)), 20000);
  });
}
await new Promise(resolve => socket.addEventListener('open', resolve));
await send('Runtime.enable');
await send('Page.enable');

async function evaluate(expression) {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (result.result?.exceptionDetails) throw new Error(JSON.stringify(result.result.exceptionDetails));
  return result.result?.result?.value;
}

const shot = async () => {
  const capture = await send('Page.captureScreenshot', {format: 'png'});
  writeFileSync(OUT, Buffer.from(capture.result.data, 'base64'));
};

const navigateTo = async label => {
  await evaluate(`[...document.querySelectorAll('.navigation-item')].find(b => b.textContent.trim() === ${JSON.stringify(label)})?.click()`);
  await sleep(1600);
};

await send('Page.navigate', {url: PAGE});
await sleep(3500);
const mountedAt = Date.now();

await evaluate(`
  window.__summary = function(label) {
    const span = [...document.querySelectorAll('.equipment-summary > span')].find(item => item.textContent.includes(label));
    const match = span?.textContent.match(/(\\d+)/);
    return match ? Number(match[1]) : null;
  };
  window.__entries = function() { return document.querySelectorAll('.asset-entry').length; };
  window.__setField = function(labelText, value, isSelect) {
    const field = [...document.querySelectorAll('.eq-form-field')]
      .find(item => item.querySelector('span')?.textContent.replace('*', '').trim() === labelText);
    const el = field?.querySelector(isSelect ? 'select' : 'input');
    if (!el) return 'no-field';
    const proto = isSelect ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, value);
    el.dispatchEvent(new Event(isSelect ? 'change' : 'input', {bubbles: true}));
    return true;
  };
  window.__dialogButton = function(text) {
    return [...document.querySelectorAll('.eq-dialog-foot button')].find(item => item.textContent.trim() === text) ?? null;
  };
  window.__firstOption = function(labelText) {
    const field = [...document.querySelectorAll('.eq-form-field')]
      .find(item => item.querySelector('span')?.textContent.replace('*', '').trim() === labelText);
    return [...(field?.querySelectorAll('option') ?? [])].map(o => o.value).find(v => v) ?? '';
  };
  true;
`);

// ---------------------------------------------------------------- 1. 按钮已移除
const refreshButtons = await evaluate(`[...document.querySelectorAll('button')].filter(b => b.textContent.includes('刷新数据')).length`);
check('页面上没有「刷新数据」按钮', refreshButtons === 0, `仍找到 ${refreshButtons} 个`);
const summaryShape = await evaluate(`(() => {
  const box = document.querySelector('.equipment-summary');
  if (!box) return null;
  const spans = [...box.querySelectorAll(':scope > span')];
  const last = spans[spans.length - 1];
  const style = getComputedStyle(last);
  const boxRect = box.getBoundingClientRect(), lastRect = last.getBoundingClientRect();
  return {spans: spans.length, labels: spans.map(s => s.textContent.trim().slice(0, 4)),
    borderRight: style.borderRightWidth, paddingRight: style.paddingRight,
    rightGap: Math.round(boxRect.right - lastRect.right),
    width: Math.round(boxRect.width), spanWidth: Math.round(spans[0].getBoundingClientRect().width)};
})()`);
check('统计条只剩三项统计', summaryShape?.spans === 3, JSON.stringify(summaryShape));
check('末项没有悬空的右侧竖线', summaryShape?.borderRight === '0px', String(summaryShape?.borderRight));
check('三项统计铺满整行（按钮位置没有留下空白）',
  summaryShape?.rightGap !== null && summaryShape.rightGap <= 20 && summaryShape.spanWidth * 3 + 40 >= summaryShape.width,
  JSON.stringify(summaryShape));
const summaryInit = await evaluate(`window.__summary('设备档案')`);
check('初始统计与接口一致', summaryInit === before.productionEquipment, `${summaryInit} vs ${before.productionEquipment}`);

// ---------------------------------------------------------------- 2. 本页新增/删除仍即时更新
const code = `AUTO-EQP-${stamp}`;
const name = `自动刷新验收设备${stamp}`;
await evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '新增设备')?.click()`);
await sleep(900);
const workshop = await evaluate(`window.__firstOption('所属车间')`);
const typeCode = await evaluate(`window.__firstOption('设备类型')`);
const managementStatus = await evaluate(`window.__firstOption('管理状态')`);
if (!workshop || !typeCode || !managementStatus) throw new Error('下拉选项不可用，无法继续');
await evaluate(`window.__setField('设备编码', ${JSON.stringify(code)}, false)`);
await evaluate(`window.__setField('设备名称', ${JSON.stringify(name)}, false)`);
await evaluate(`window.__setField('所属车间', ${JSON.stringify(workshop)}, true)`);
await evaluate(`window.__setField('设备类型', ${JSON.stringify(typeCode)}, true)`);
await evaluate(`window.__setField('管理状态', ${JSON.stringify(managementStatus)}, true)`);
await evaluate(`window.__setField('操作人', '自动刷新验收', false)`);
await evaluate(`window.__dialogButton('保存并新增')?.click()`);

let afterCreate = null;
for (let i = 0; i < 20; i += 1) {
  await sleep(300);
  afterCreate = await evaluate(`window.__summary('设备档案')`);
  if (afterCreate === before.productionEquipment + 1) break;
}
check('本页新增后档案数自动 +1', afterCreate === before.productionEquipment + 1, `${before.productionEquipment} -> ${afterCreate}`);

await evaluate(`[...document.querySelectorAll('.eq-drawer-foot button')].find(b => b.textContent.trim() === '删除设备')?.click()`);
await sleep(700);
await evaluate(`window.__setField('删除原因', '自动刷新验收清理', false)`);
await evaluate(`[...document.querySelectorAll('.eq-confirm-actions button')].find(b => b.textContent.includes('确认删除'))?.click()`);
let afterDelete = null;
for (let i = 0; i < 20; i += 1) {
  await sleep(300);
  afterDelete = await evaluate(`window.__summary('设备档案')`);
  if (afterDelete === before.productionEquipment) break;
}
check('本页删除后档案数自动回到原值', afterDelete === before.productionEquipment, `${afterCreate} -> ${afterDelete}`);

// ---------------------------------------------------------------- 3. 别处改动 + 窗口重新获得焦点
const wait = 11_000 - (Date.now() - mountedAt);
if (wait > 0) await sleep(wait); // 让自动刷新的 10 秒节流窗口过去，模拟"离开一阵子再回来"
const entriesBefore = await evaluate(`window.__entries()`);
await createViaApi(`AUTO-EXT-${stamp}`, `外部新增设备${stamp}`);
check('接口建档成功（本页未参与）', true);

await evaluate(`window.dispatchEvent(new Event('focus'))`);
let afterFocus = null;
let entriesAfter = entriesBefore;
for (let i = 0; i < 24; i += 1) {
  await sleep(300);
  afterFocus = await evaluate(`window.__summary('设备档案')`);
  entriesAfter = await evaluate(`window.__entries()`);
  if (afterFocus === before.productionEquipment + 1 && entriesAfter === entriesBefore + 1) break;
}
check('窗口获得焦点后档案数自动 +1（未点任何按钮）', afterFocus === before.productionEquipment + 1, `${before.productionEquipment} -> ${afterFocus}`);
check('设备列表同步出现新设备', entriesAfter === entriesBefore + 1, `${entriesBefore} -> ${entriesAfter}`);

// ---------------------------------------------------------------- 4. 从其他页面回到设备管理
await navigateTo('订单与计划');
const external = created[created.length - 1];
const removed = await api('DELETE', `/equipment/${external.id}`, {
  requestId: crypto.randomUUID(), operatorName: '自动刷新验收',
  expectedVersion: (await api('GET', `/equipment/${external.id}`)).payload.data.version,
  reason: '自动刷新验收清理', confirmed: true,
});
check('外部设备已通过接口删除', removed.status === 200, JSON.stringify(removed.payload).slice(0, 120));
created.pop();
await navigateTo('设备管理');
let afterReturn = null;
for (let i = 0; i < 16; i += 1) {
  await sleep(300);
  afterReturn = await evaluate(`window.__summary('设备档案')`);
  if (afterReturn === before.productionEquipment) break;
}
check('回到设备管理页统计自动对齐', afterReturn === before.productionEquipment, `${afterFocus} -> ${afterReturn}`);

await shot();

// ---------------------------------------------------------------- 兜底清理
for (const item of created.splice(0)) {
  const detail = (await api('GET', `/equipment/${item.id}`)).payload.data;
  const result = await api('DELETE', `/equipment/${item.id}`, {
    requestId: crypto.randomUUID(), operatorName: '自动刷新验收',
    expectedVersion: detail.version, reason: '自动刷新验收清理', confirmed: true,
  });
  check(`残留设备 ${item.code} 已清理`, result.status === 200, JSON.stringify(result.payload).slice(0, 120));
}

const failed = report.filter(item => !item.ok);
console.log(`\n通过 ${report.length - failed.length} 项，失败 ${failed.length} 项`);
console.log(`截图：${OUT}`);
socket.close();
process.exit(failed.length === 0 ? 0 : 1);
