// 验收：迁移修复后「订单与计划」「生产记录」两页不再出现数据库不可用提示。
// 前置：Chrome --remote-debugging-port=9337；前端 5174、后端 18280 已运行。
import { writeFileSync } from 'node:fs';

const PORT = Number(process.env.CDP_PORT ?? 9337);
const OUT_DIR = process.env.SHOT_DIR ?? 'C:/Users/29514/AppData/Local/Temp';
const sleep = ms => new Promise(r => setTimeout(r, ms));

const targets = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = targets.find(item => item.type === 'page');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => {
  socket.addEventListener('open', resolve, {once: true});
  socket.addEventListener('error', reject, {once: true});
});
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
const evaluate = async expression => {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (result.result?.exceptionDetails) throw new Error(JSON.stringify(result.result.exceptionDetails));
  return result.result?.result?.value;
};
const shot = async name => {
  const {result} = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: true});
  const path = `${OUT_DIR}/${name}.png`;
  writeFileSync(path, Buffer.from(result.data, 'base64'));
  return path;
};

await send('Page.enable');
await send('Runtime.enable');
await send('Emulation.setDeviceMetricsOverride', {width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false});
await send('Page.navigate', {url: 'http://127.0.0.1:5174/'});
await sleep(2500);

const clickNav = async label => {
  const ok = await evaluate(`(() => {
    const btn = [...document.querySelectorAll('nav button')].find(b => b.textContent.trim() === ${JSON.stringify(label)});
    if (!btn) return false;
    btn.click();
    return true;
  })()`);
  if (!ok) throw new Error(`找不到导航：${label}`);
  await sleep(2500);
};

const inspect = async () => evaluate(`(() => {
  const text = document.body.innerText;
  return {
    hasDbError: /数据库连接|读取尚未就绪|读取失败/.test(text),
    hasUnhandled: /接口不存在|请求失败|加载失败/.test(text),
    excerpt: text.replace(/\\s+/g, ' ').slice(0, 160)
  };
})()`);

const results = [];
for (const [label, file] of [['订单与计划', 'after-migration-planning'], ['生产记录', 'after-migration-production']]) {
  await clickNav(label);
  const state = await inspect();
  const path = await shot(file);
  results.push({label, ...state, path});
}

console.log(JSON.stringify(results, null, 2));
socket.close();
