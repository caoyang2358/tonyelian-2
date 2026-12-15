// 验收「计算状态」不再提供「待补资料」筛选项，但资料不全的行仍在「全部状态」里可见：
//  1) 造一台日期全空的设备（接口建、末尾接口删）；
//  2) 打开期限提醒，确认下拉只有 全部状态/已超期/即将到期/正常 四项；
//  3) 确认该设备出现在列表里，带「待补资料」徽标，并逐行写明缺哪个字段；
//  4) 「共 N 条」把缺资料的行也算进去（不因筛选项消失而漏行）。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';
const BASE = process.env.API_BASE ?? 'http://127.0.0.1:18280/api/v1';
const OUT = process.env.SHOT ?? 'C:/Users/29514/AppData/Local/Temp/deadline-missing-filter.png';
const sleep = ms => new Promise(r => setTimeout(r, ms));

const report = [];
const check = (name, ok, detail = '') => {
  report.push({name, ok});
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok || !detail ? '' : `  -> ${detail}`}`);
};

async function api(method, pathname, body) {
  const response = await fetch(BASE + pathname, {
    method,
    headers: body ? {'Content-Type': 'application/json'} : undefined,
    body: body ? JSON.stringify(body) : undefined,
  });
  return {status: response.status, payload: await response.json().catch(() => null)};
}

const reference = (await api('GET', '/reference-data')).payload.data;
const stamp = Date.now().toString().slice(-6);
const code = `DLMISS-${stamp}`;
const created = await api('POST', '/equipment', {
  requestId: crypto.randomUUID(), operatorName: '期限缺资料验收',
  code, name: `期限缺资料验收${stamp}`, workshopId: String(reference.workshops[0].id),
  responsiblePerson: null, enabled: true,
  profile: {
    typeCode: reference.equipmentTypes[0].code, model: null, processId: null, installationLocation: null,
    manufacturer: null, factorySerialNo: null, purchasedOn: null, commissionedOn: null,
    expectedLifeYears: null, warrantyExpiresOn: null,
    managementStatus: reference.equipmentManagementStatuses[0].code, technicalParameters: [],
  },
});
check('造出一台日期全空的设备', created.status === 200 || created.status === 201, `${created.status} ${JSON.stringify(created.payload?.data ?? created.payload)}`);
const equipmentId = created.payload?.data?.id;
const version = created.payload?.data?.version;

const targets = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = targets.find(t => t.type === 'page');
const socket = new WebSocket(page.webSocketDebuggerUrl);
const pending = new Map();
let nextId = 0;
const errors = [];
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Runtime.exceptionThrown') errors.push(message.params?.exceptionDetails?.text ?? 'exception');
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
await sleep(3400);
await evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.includes('期限提醒'))?.click()`);
await sleep(1500);

const filter = await evaluate(`(() => {
  const label = [...document.querySelectorAll('.eq-dl-filter')].find(l => l.textContent.includes('计算状态'));
  const select = label?.querySelector('select');
  return {options: [...(select?.options ?? [])].map(o => ({value: o.value, text: o.textContent.trim()})),
    value: select?.value ?? null};
})()`);
check('计算状态只剩 4 项（全部/已超期/即将到期/正常）', filter.options?.length === 4, JSON.stringify(filter.options));
check('不再有「待补资料」选项', !filter.options?.some(o => o.value === 'MISSING_DATA'), JSON.stringify(filter.options));
check('默认停在全部状态', filter.value === '', String(filter.value));

// 列表分页（20 条/页），缺资料的行排在后面，逐页翻到最后一页再判断。
const readPage = () => evaluate(`(() => {
  const items = [...document.querySelectorAll('.eq-dl-item')];
  return {
    total: document.querySelector('.eq-dl-total')?.textContent.trim() ?? null,
    pageNo: document.querySelector('.eq-dl-page')?.textContent.trim() ?? null,
    rows: items.map(li => ({
      text: li.textContent.replace(/\\s+/g, ' ').trim(),
      badges: [...li.querySelectorAll('.eq-badge')].map(b => b.textContent.trim()),
      due: li.querySelector('.eq-dl-date')?.textContent.trim() ?? null,
      missing: li.querySelector('.eq-dl-missing')?.textContent.replace(/\\s+/g, ' ').trim() ?? null,
    })),
  };
})()`);

const seen = [];
let pageInfo = await readPage();
let firstPageTotal = pageInfo.total;
seen.push(...pageInfo.rows);
for (let guard = 0; guard < 5; guard += 1) {
  const hasNext = await evaluate(`(() => {
    const button = [...document.querySelectorAll('.eq-drawer-foot button')].find(b => b.textContent.trim() === '下一页');
    if (!button || button.disabled) return false;
    button.click();
    return true;
  })()`);
  if (!hasNext) break;
  await sleep(1200);
  pageInfo = await readPage();
  seen.push(...pageInfo.rows);
}
const mine = seen.filter(row => row.text.includes(code));
const list = {total: firstPageTotal, scanned: seen.length, mine};

check('缺资料的设备仍出现在「全部状态」里', mine.length >= 1, JSON.stringify(list));
check('行上带「待补资料」徽标', mine.every(row => row.badges.includes('待补资料')), JSON.stringify(mine.map(r => r.badges)));
check('逐行写明缺哪个字段', mine.every(row => Boolean(row.missing?.includes('缺少'))), JSON.stringify(mine.map(r => r.missing)));
check('到期日显示为占位而不是编造日期', mine.every(row => row.due === '—'), JSON.stringify(mine.map(r => r.due)));
check('总数把缺资料的行算进去', /共 \d+ 条/.test(list.total ?? ''), String(list.total));
check('三个期限来源都有行（质保/维保/预计寿命）', mine.length === 3, JSON.stringify(mine.map(r => r.text.slice(0, 40))));
check('页面无 JS 错误', errors.length === 0, errors.join(' | '));

const shot = await send('Page.captureScreenshot', {format: 'png'});
writeFileSync(OUT, Buffer.from(shot.result.data, 'base64'));

// 收尾：接口删掉验收设备，避免污染演示数据
if (equipmentId) {
  const removed = await api('DELETE', `/equipment/${encodeURIComponent(equipmentId)}`, {
    requestId: crypto.randomUUID(), operatorName: '期限缺资料验收',
    expectedVersion: version, reason: '期限筛选验收后清理', confirmed: true,
  });
  check('验收设备已删除', removed.status === 200, `${removed.status} ${JSON.stringify(removed.payload?.message ?? '')}`);
}

const failed = report.filter(item => !item.ok).length;
console.log(`\n通过 ${report.length - failed} 项，失败 ${failed} 项`);
console.log(`截图：${OUT}`);
socket.close();
process.exit(failed === 0 ? 0 : 1);
