// 验收设备管理页的「设备名称模糊检索」：
//  1) 名称中间片段即可命中（含中文与编码片段）；
//  2) 多词用空格分开，需全部命中（含全角空格）；
//  3) % _ 按字面处理，不会变成通配符把全部设备搜出来；
//  4) 无结果给空状态，清除筛选后恢复全部。
// 前置：headless Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT = process.env.SHOT ?? 'C:/Users/29514/AppData/Local/Temp/equipment-keyword-search.png';
const BASE = process.env.API_BASE ?? 'http://127.0.0.1:18280/api/v1';
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';

const sleep = ms => new Promise(r => setTimeout(r, ms));
const report = [];
const check = (name, ok, detail = '') => {
  report.push({name, ok, detail});
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${ok || !detail ? '' : `  -> ${detail}`}`);
};

const all = (await (await fetch(`${BASE}/equipment`)).json()).data.items;
const total = all.length;
console.log(`库内生产设备 ${total} 台：${all.map(item => item.name).join('、')}`);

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

/** 在搜索框里输入（走 React 的受控输入路径），等防抖结束后读结果。 */
async function search(text) {
  await evaluate(`(() => {
    const input = document.querySelector('.search-field input');
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, ${JSON.stringify(text)});
    input.dispatchEvent(new Event('input', {bubbles: true}));
  })()`);
  await sleep(900);
  return evaluate(`(() => ({
    entries: [...document.querySelectorAll('.asset-entry')].map(el => el.innerText.split('\\n')[0].trim()),
    empty: document.querySelector('.empty-state h3')?.textContent ?? null,
    footer: document.querySelector('.table-footer')?.innerText.match(/共 (\\d+) 台/)?.[1] ?? null,
    resetVisible: [...document.querySelectorAll('button')].some(el => el.textContent.trim() === '清除筛选'),
  }))()`);
}

const cases = [
  {keyword: '结晶', expect: ['1#结晶牵引机'], why: '名称中间片段'},
  {keyword: '牵引机', expect: ['1#结晶牵引机'], why: '名称后缀片段'},
  {keyword: '牵引 机', expect: ['1#结晶牵引机'], why: '两个词都命中'},
  {keyword: '牵引\u3000机', expect: ['1#结晶牵引机'], why: '全角空格分词'},
  {keyword: 'HOLD', expect: ['1#保温炉'], why: '编码片段（不分大小写）'},
  {keyword: '结晶 牵引 机', expect: ['1#结晶牵引机'], why: '三个词同时命中'},
  {keyword: '炉', expect: ['1#保温炉', '1#熔化炉'], why: '一个词命中多台'},
  {keyword: '%', expect: [], why: '通配符按字面处理'},
  {keyword: '_', expect: [], why: '单字通配符按字面处理'},
  {keyword: '牵引 炉', expect: [], why: '两个词无法同时命中'},
];

for (const item of cases) {
  const result = await search(item.keyword);
  const names = [...result.entries].sort();
  const expected = [...item.expect].sort();
  check(`「${item.keyword}」→ ${expected.length} 台（${item.why}）`,
    JSON.stringify(names) === JSON.stringify(expected) && String(result.entries.length) === String(expected.length),
    JSON.stringify(result));
  if (expected.length === 0) check(`「${item.keyword}」给出空状态而不是旧结果`, result.empty === '没有匹配的设备', String(result.empty));
  if (result.footer !== null) check(`「${item.keyword}」合计与结果条数一致`, Number(result.footer) === expected.length, `${result.footer} vs ${expected.length}`);
}

const empty = await search('不存在的设备名');
check('无结果时出现「清除筛选」入口', empty.resetVisible === true, JSON.stringify(empty));
await evaluate(`[...document.querySelectorAll('button')].find(el => el.textContent.trim() === '清除筛选')?.click()`);
await sleep(900);
const restored = await evaluate(`(() => ({
  entries: document.querySelectorAll('.asset-entry').length,
  keyword: document.querySelector('.search-field input').value,
}))()`);
check('清除筛选后恢复全部设备并清空搜索框', restored.entries === total && restored.keyword === '', JSON.stringify(restored));

// 留一张"多词检索命中"的截图
await search('牵引 机');
const capture = await send('Page.captureScreenshot', {format: 'png'});
writeFileSync(OUT, Buffer.from(capture.result.data, 'base64'));

const failed = report.filter(item => !item.ok);
console.log(`\n通过 ${report.length - failed.length} 项，失败 ${failed.length} 项`);
console.log(`截图：${OUT}`);
socket.close();
process.exit(failed.length === 0 ? 0 : 1);
