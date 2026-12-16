// 验收：详情抽屉出现「维保到期」，新增弹窗在未选车间时提示「请先选择车间」。
// 前置：Chrome 以 --remote-debugging-port=9337 启动；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT_DIR = process.env.SHOT_DIR ?? 'C:/Users/29514/AppData/Local/Temp';
const PAGE = process.env.PAGE_URL ?? 'http://127.0.0.1:5174/';
const sleep = ms => new Promise(r => setTimeout(r, ms));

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
  setTimeout(() => reject(new Error(`CDP 超时：${method}`)), 20000);
});
await new Promise(resolve => socket.addEventListener('open', resolve));
await send('Runtime.enable');
await send('Page.enable');
await send('Log.enable');
const errors = [];
socket.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Runtime.exceptionThrown') errors.push(message.params.exceptionDetails?.text ?? 'error');
  if (message.method === 'Log.entryAdded' && message.params.entry.level === 'error') errors.push(message.params.entry.text);
});
const evaluate = async expression => {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (result.result?.exceptionDetails) throw new Error(JSON.stringify(result.result.exceptionDetails));
  return result.result?.result?.value;
};
const shot = async name => {
  const data = await send('Page.captureScreenshot', {format: 'png'});
  const path = `${OUT_DIR}/${name}.png`;
  writeFileSync(path, Buffer.from(data.result.data, 'base64'));
  return path;
};

await send('Page.navigate', {url: PAGE});
await sleep(3800);

// 1) 打开第一台设备的详情抽屉
await evaluate(`document.querySelector('.asset-entry')?.click()`);
await sleep(1200);
const drawer = await evaluate(`(() => {
  const fields = [...document.querySelectorAll('.eq-drawer .eq-field')].map(f => ({
    label: f.querySelector('dt')?.textContent.trim(),
    value: f.querySelector('dd')?.textContent.replace(/\\s+/g, ' ').trim(),
  }));
  const due = fields.find(f => f.label === '维保到期');
  return {labels: fields.map(f => f.label), due,
    warranty: fields.find(f => f.label === '质保到期日')};
})()`);
const dueShot = await shot('equipment-drawer-maintenance-due');

// 2) 打开新增设备弹窗，检查工序占位文案
await evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '新增设备')?.click()`);
await sleep(900);
const form = await evaluate(`(() => {
  const labels = [...document.querySelectorAll('.eq-dialog .eq-form-field')];
  const processField = labels.find(l => l.querySelector('span')?.textContent.trim() === '所属工序');
  const select = processField?.querySelector('select');
  return {
    workshop: labels.find(l => l.querySelector('span')?.textContent.trim() === '所属车间')?.querySelector('select')?.value,
    processText: select?.selectedOptions?.[0]?.textContent.trim() ?? null,
    disabled: select?.disabled ?? null,
  };
})()`);
const formShot = await shot('equipment-form-process-empty');

console.log(JSON.stringify({drawer, form, errors}, null, 2));
console.log(`截图：${dueShot} / ${formShot}`);
socket.close();
