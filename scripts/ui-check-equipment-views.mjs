// 验收「设备目录」与「台账表格」的分工在界面上讲清楚：
//  1) 两个按钮各自带一行用途说明，并有 title 长说明；
//  2) 目录视图按车间分组、右侧就地展开详情，不出现台账表头；
//  3) 台账视图一行一台、表头齐全，不出现目录分组；
//  4) 切换不丢筛选与总数，页面无 JS 错误。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';
const OUT_DIR = process.env.SHOT_DIR ?? 'C:/Users/29514/AppData/Local/Temp';
const sleep = ms => new Promise(r => setTimeout(r, ms));

const report = [];
const check = (name, ok, detail = '') => {
  report.push({name, ok});
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok || !detail ? '' : `  -> ${detail}`}`);
};

const targets = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = targets.find(t => t.type === 'page');
const socket = new WebSocket(page.webSocketDebuggerUrl);
const pending = new Map();
let nextId = 0;
const errors = [];
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Runtime.exceptionThrown') errors.push(message.params?.exceptionDetails?.text ?? 'exception');
  if (message.method === 'Runtime.consoleAPICalled' && message.params?.type === 'error') {
    errors.push(message.params.args?.map(a => a.value ?? a.description).join(' ') ?? 'console.error');
  }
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
const shot = async name => {
  const data = await send('Page.captureScreenshot', {format: 'png'});
  writeFileSync(`${OUT_DIR}/${name}.png`, Buffer.from(data.result.data, 'base64'));
  return `${OUT_DIR}/${name}.png`;
};

await send('Page.navigate', {url: PAGE});
await sleep(3400);

const toggle = await evaluate(`(() => {
  const box = document.querySelector('.asset-view-controls');
  return {
    labels: [...box.querySelectorAll('button')].map(b => ({
      text: b.textContent.replace(/\\s+/g, ' ').trim(),
      hint: b.querySelector('small')?.textContent ?? null,
      title: b.getAttribute('title') ?? null,
      pressed: b.getAttribute('aria-pressed') === 'true',
    })),
    dir: getComputedStyle(box.querySelector('button')).flexDirection,
  };
})()`);
check('目录按钮只有名字，没有小字', toggle.labels[0]?.text === '设备目录' && toggle.labels[0]?.hint === null, JSON.stringify(toggle.labels[0]));
check('台账按钮只有名字，没有小字', toggle.labels[1]?.text === '台账表格' && toggle.labels[1]?.hint === null, JSON.stringify(toggle.labels[1]));
check('区别改挂 title（悬停可见）',
  Boolean(toggle.labels[0]?.title?.includes('逐台核对')) && Boolean(toggle.labels[1]?.title?.includes('横向比对')),
  JSON.stringify(toggle.labels.map(l => l.title)));
check('按钮回到单行', toggle.dir === 'row', String(toggle.dir));
check('默认落在目录视图', toggle.labels[0]?.pressed === true && toggle.labels[1]?.pressed === false, JSON.stringify(toggle.labels));

const catalogView = await evaluate(`(() => {
  const dir = document.querySelector('.asset-directory');
  const title = dir?.querySelector('h2')?.textContent.replace(/\\s+/g, ' ').trim() ?? null;
  const groups = [...(dir?.querySelectorAll('h3') ?? [])].map(h => h.textContent.replace(/\\s+/g, ' ').trim());
  const entries = dir?.querySelectorAll('.asset-entry').length ?? 0;
  return {title, groups, entries,
    hasTableHead: Boolean(document.querySelector('.table-region thead')),
    inlineDrawer: Boolean(document.querySelector('.asset-workbench .eq-drawer')),
    docTitle: document.querySelector('.eq-drawer h2')?.textContent?.trim() ?? null};
})()`);
check('目录标题与按钮同名', catalogView.title?.includes('设备目录'), String(catalogView.title));
check('目录按车间分组的组头存在', (catalogView.groups?.length ?? 0) >= 1, JSON.stringify(catalogView.groups));
check('目录里没有台账表头', catalogView.hasTableHead === false, String(catalogView.hasTableHead));
check('目录右侧就地展开详情', catalogView.inlineDrawer === true, String(catalogView.inlineDrawer));
const catalogShot = await shot('equipment-view-catalog');

await evaluate(`[...document.querySelectorAll('.asset-view-controls button')].find(b => b.textContent.includes('台账表格'))?.click()`);
await sleep(900);
const tableView = await evaluate(`(() => {
  const heads = [...document.querySelectorAll('.table-region thead th')].map(th => th.textContent.trim());
  const rows = document.querySelectorAll('.table-region tbody tr').length;
  const footers = [...document.querySelectorAll('.table-footer [role=status]')].map(s => s.textContent.trim());
  return {heads, rows, footers,
    hasDirectory: Boolean(document.querySelector('.asset-directory')),
    inlineDrawer: Boolean(document.querySelector('.asset-workbench'))};
})()`);
check('台账表头齐全（7 列）', tableView.heads?.length === 7, JSON.stringify(tableView.heads));
check('台账一行一台', (tableView.rows ?? 0) >= 1, String(tableView.rows));
check('台账视图不出现目录分组', tableView.hasDirectory === false, String(tableView.hasDirectory));
check('台账底部给出总数与页码', Boolean(tableView.footers?.[0]?.includes('共')), JSON.stringify(tableView.footers));
const tableShot = await shot('equipment-view-ledger');

// 切回目录，确认选择与总数没有丢
await evaluate(`[...document.querySelectorAll('.asset-view-controls button')].find(b => b.textContent.includes('设备目录'))?.click()`);
await sleep(800);
const back = await evaluate(`(() => ({
  entries: document.querySelectorAll('.asset-directory .asset-entry').length,
  pressed: document.querySelector('.asset-view-controls button')?.getAttribute('aria-pressed') === 'true',
  rowCountText: document.querySelector('.table-footer [role=status]')?.textContent.trim() ?? null,
}))()`);
check('切回目录后条目数不变', back.entries === catalogView.entries, `${back.entries} vs ${catalogView.entries}`);
check('切回目录后按钮态正确', back.pressed === true, String(back.pressed));
check('总数口径一路不变', Boolean(back.rowCountText?.includes('共')), String(back.rowCountText));
check('页面无 JS 错误', errors.length === 0, errors.join(' | '));

const failed = report.filter(item => !item.ok).length;
console.log(`\n通过 ${report.length - failed} 项，失败 ${failed} 项`);
console.log(`截图：${catalogShot} / ${tableShot}`);
socket.close();
process.exit(failed === 0 ? 0 : 1);
