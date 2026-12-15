// 用 CDP 驱动无头 Chrome，验收设备管理页的两件事：
//  1) 新增/删除成功后，顶部档案统计自动刷新（不需点「刷新数据」）；
//  2) 操作结果改为右下角轻提示（toast），自动收起，不再在页面上长期占一行。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT = process.env.SHOT ?? 'C:/Users/29514/AppData/Local/Temp/equipment-create-refresh.png';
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
const code = `UI-EQP-${stamp}`;
const name = `验收设备${stamp}`;

const before = (await api('GET', '/bootstrap/overview')).payload.data.counts;
console.log(`新增前：设备档案 ${before.productionEquipment} 台、测点 ${before.sensors} 个、车间 ${before.workshops} 个`);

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

await send('Page.navigate', {url: PAGE});
await sleep(3500);

await evaluate(`
  window.__summary = function(label) {
    const span = [...document.querySelectorAll('.asset-summary > span')].find(item => item.textContent.includes(label));
    const match = span?.textContent.match(/(\\d+)/);
    return match ? Number(match[1]) : null;
  };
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
  window.__toast = function() {
    const el = document.querySelector('.eq-toast');
    if (!el) return null;
    const style = getComputedStyle(el);
    return {position: style.position, text: el.innerText, zIndex: style.zIndex, right: style.right, bottom: style.bottom};
  };
  true;
`);

const summaryBefore = await evaluate(`window.__summary('设备档案')`);
const filtersTopBefore = await evaluate(`Math.round(document.querySelector('.filters')?.getBoundingClientRect().top ?? -1)`);
check('页面初始读到了设备档案数', summaryBefore === before.productionEquipment, `${summaryBefore} vs ${before.productionEquipment}`);

// ---------------------------------------------------------------- 新增
await evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '新增设备')?.click()`);
await sleep(900);
check('新增弹窗已打开', (await evaluate(`Boolean(document.querySelector('.eq-dialog-wrap'))`)) === true);

const workshop = await evaluate(`window.__firstOption('所属车间')`);
const typeCode = await evaluate(`window.__firstOption('设备类型')`);
const managementStatus = await evaluate(`window.__firstOption('管理状态')`);
if (!workshop || !typeCode || !managementStatus) {
  await evaluate(`window.__dialogButton('取消')?.click()`);
  socket.close();
  throw new Error('下拉选项不可用，无法继续');
}

await evaluate(`window.__setField('设备编码', ${JSON.stringify(code)}, false)`);
await evaluate(`window.__setField('设备名称', ${JSON.stringify(name)}, false)`);
await evaluate(`window.__setField('所属车间', ${JSON.stringify(workshop)}, true)`);
await evaluate(`window.__setField('设备类型', ${JSON.stringify(typeCode)}, true)`);
await evaluate(`window.__setField('管理状态', ${JSON.stringify(managementStatus)}, true)`);
await evaluate(`window.__setField('操作人', '界面验收', false)`);
await evaluate(`window.__dialogButton('保存并新增')?.click()`);

let summaryAfter = null;
for (let i = 0; i < 20; i += 1) {
  await sleep(400);
  summaryAfter = await evaluate(`window.__summary('设备档案')`);
  if (summaryAfter === before.productionEquipment + 1) break;
}
check('保存后档案数自动 +1（未点刷新数据）', summaryAfter === before.productionEquipment + 1, `${before.productionEquipment} -> ${summaryAfter}`);
check('弹窗已关闭', (await evaluate(`Boolean(document.querySelector('.eq-dialog-wrap'))`)) === false);

// 轻提示：浮层、不占版面、无旧提示行
const toastAfterCreate = await evaluate(`window.__toast()`);
check('新增后出现轻提示', Boolean(toastAfterCreate?.text?.includes('已新增')), JSON.stringify(toastAfterCreate));
check('提示是浮层（position: fixed）', toastAfterCreate?.position === 'fixed', String(toastAfterCreate?.position));
check('旧的常驻提示行已不存在', (await evaluate(`Boolean(document.querySelector('.eq-alert.is-warn'))`)) === false);
const filtersTopAfter = await evaluate(`Math.round(document.querySelector('.filters')?.getBoundingClientRect().top ?? -1)`);
check('提示出现没有把列表往下挤', filtersTopAfter === filtersTopBefore, `${filtersTopBefore} -> ${filtersTopAfter}`);

// 自动收起
await sleep(5200);
check('轻提示 4.5 秒后自动消失', (await evaluate(`Boolean(document.querySelector('.eq-toast'))`)) === false);

// ---------------------------------------------------------------- 删除（覆盖截图里的场景）
const drawerReady = await evaluate(`Boolean(document.querySelector('.eq-drawer-foot'))`);
check('新增后详情抽屉已打开', drawerReady === true);
await evaluate(`[...document.querySelectorAll('.eq-drawer-foot button')].find(b => b.textContent.trim() === '删除设备')?.click()`);
await sleep(700);
check('删除确认卡已弹出', (await evaluate(`Boolean(document.querySelector('.eq-confirm-card'))`)) === true);
await evaluate(`window.__setField('删除原因', '界面验收结束清理', false)`);
await evaluate(`[...document.querySelectorAll('.eq-confirm-actions button')].find(b => b.textContent.includes('确认删除'))?.click()`);

let summaryDeleted = null;
for (let i = 0; i < 20; i += 1) {
  await sleep(400);
  summaryDeleted = await evaluate(`window.__summary('设备档案')`);
  if (summaryDeleted === before.productionEquipment) break;
}
check('删除后档案数自动回到原值', summaryDeleted === before.productionEquipment, `${summaryAfter} -> ${summaryDeleted}`);

const toastAfterDelete = await evaluate(`window.__toast()`);
check('删除后出现轻提示', Boolean(toastAfterDelete?.text?.includes('已删除')), JSON.stringify(toastAfterDelete));
await shot();
await sleep(5200);
check('删除提示也会自动消失', (await evaluate(`Boolean(document.querySelector('.eq-toast'))`)) === false);

// ---------------------------------------------------------------- 兜底清理
const leftover = (await api('GET', `/equipment?keyword=${encodeURIComponent(code)}`)).payload.data.items.find(item => item.code === code);
if (leftover) {
  const detail = (await api('GET', `/equipment/${leftover.id}`)).payload.data;
  const removed = await api('DELETE', `/equipment/${leftover.id}`, {
    requestId: crypto.randomUUID(), operatorName: '界面验收',
    expectedVersion: detail.version, reason: '界面验收结束清理', confirmed: true,
  });
  check('残留验收设备已清理', removed.status === 200, JSON.stringify(removed.payload).slice(0, 120));
} else {
  check('验收设备已由界面删除，无需兜底', true);
}

const failed = report.filter(item => !item.ok);
console.log(`\n通过 ${report.length - failed.length} 项，失败 ${failed.length} 项`);
console.log(`截图：${OUT}`);
socket.close();
process.exit(failed.length === 0 ? 0 : 1);
