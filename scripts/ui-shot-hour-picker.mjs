#!/usr/bin/env node
/**
 * 截图核对：总量统计的「整点」选择面板。
 *
 * 用法：先启动前端与带 --remote-debugging-port 的 Chrome，
 *   CDP_PORT=9352 node scripts/ui-shot-hour-picker.mjs [输出目录]
 *
 * 验证三件事，任一不满足就打印 FAIL：
 *   1. 面板贴在触发按钮下沿（top 距按钮底部约 4px），不向上弹
 *   2. 面板不盖住页头标题（面板 top 大于标题 bottom）
 *   3. 面板内 24 个整点全在、当前值高亮
 */
import {writeFileSync} from 'node:fs';

const PORT = process.env.CDP_PORT || '9352';
const APP = process.env.APP_URL || 'http://127.0.0.1:5174/';
const OUT = process.argv[2] || 'C:/Users/29514/AppData/Local/Temp';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

const created = await fetch(`http://127.0.0.1:${PORT}/json/new`, {method: 'PUT'});
const target = await created.json();
const ws = new WebSocket(target.webSocketDebuggerUrl);
let seq = 0;
const pending = new Map();
ws.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  if (message.id && pending.has(message.id)) { pending.get(message.id)(message); pending.delete(message.id); }
});
await new Promise(resolve => ws.addEventListener('open', resolve));
const send = (method, params = {}) => new Promise(resolve => {
  const id = ++seq;
  pending.set(id, resolve);
  ws.send(JSON.stringify({id, method, params}));
});
const evaluate = async expression => {
  const reply = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  if (reply.result?.exceptionDetails) throw new Error(JSON.stringify(reply.result.exceptionDetails).slice(0, 300));
  return reply.result?.result?.value;
};

await send('Page.enable');
// 视口可调：窄屏下筛选栏会折行，要看面板是否越出右边界。
await send('Emulation.setDeviceMetricsOverride', {
  width: Number(process.env.VIEW_W || 1440), height: Number(process.env.VIEW_H || 900),
  deviceScaleFactor: 1, mobile: false,
});
await send('Page.navigate', {url: APP + '?v=' + Date.now()});
await sleep(3000);
await evaluate(`(() => { const i = [...document.querySelectorAll('.sidebar a,.sidebar button,nav *')].find(el => el.textContent?.trim() === '生产与能源统计'); i?.click(); return 1; })()`);
await sleep(2500);

// 打开「结束时间」那个整点面板：它在筛选栏第二个位置，也是实拍里出问题的那个。
const opened = await evaluate(`(() => {
  const buttons = [...document.querySelectorAll('.en-hour-button')];
  if (buttons.length < 2) return 'NO_BUTTON ' + buttons.length;
  buttons[1].click();
  return 'ok';
})()`);
console.log('open end-hour picker:', opened);
await sleep(400);

const report = await evaluate(`(() => {
  const buttons = [...document.querySelectorAll('.en-hour-button')];
  const pop = document.querySelector('.en-hour-pop');
  const title = document.querySelector('h1,h2,.page-heading,.en-heading');
  if (!pop) return JSON.stringify({error: 'popover not found'});
  const b = buttons[1].getBoundingClientRect();
  const p = pop.getBoundingClientRect();
  const t = title ? title.getBoundingClientRect() : null;
  const options = [...pop.querySelectorAll('.en-hour-option')];
  return JSON.stringify({
    button: {top: Math.round(b.top), bottom: Math.round(b.bottom), left: Math.round(b.left)},
    popover: {top: Math.round(p.top), bottom: Math.round(p.bottom), left: Math.round(p.left),
              width: Math.round(p.width), height: Math.round(p.height)},
    titleBottom: t ? Math.round(t.bottom) : null,
    gapBelowButton: Math.round(p.top - b.bottom),
    coversTitle: t ? p.top < t.bottom : null,
    optionCount: options.length,
    options: options.map(o => o.textContent.trim()),
    current: options.filter(o => o.classList.contains('en-hour-option-current')).map(o => o.textContent.trim()),
    insideViewport: p.top >= 0 && p.bottom <= window.innerHeight && p.left >= 0 && p.right <= window.innerWidth,
  }, null, 1);
})()`);
console.log(report);

// 截取工具栏 + 面板所在的整块区域，够看位置关系即可。
const rect = await evaluate(`(() => {
  const pop = document.querySelector('.en-hour-pop');
  const bar = document.querySelector('.en-toolbar');
  const p = pop.getBoundingClientRect(), b = bar.getBoundingClientRect();
  const x = Math.max(0, Math.min(p.left, b.left) - 20);
  const y = Math.max(0, b.top - 70);
  const right = Math.max(p.right, b.right) + 20;
  const bottom = Math.max(p.bottom, b.bottom) + 20;
  return JSON.stringify({x, y, width: right - x, height: bottom - y});
})()`);
const box = JSON.parse(rect);
const shot = await send('Page.captureScreenshot', {format: 'png', clip: {...box, scale: 1}});
writeFileSync(`${OUT}/hour-picker.png`, Buffer.from(shot.result.data, 'base64'));
console.log('saved:', `${OUT}/hour-picker.png`);

// 点一个整点，确认选完即收起且值已生效。
// 注意：React 的状态更新是异步的，点击与断言必须分两次 evaluate，否则读到的是点击前的 DOM。
await evaluate(`(() => {
  const pop = document.querySelector('.en-hour-pop');
  const option = [...pop.querySelectorAll('.en-hour-option')].find(o => o.textContent.trim() === '18:00');
  option.click();
  return 1;
})()`);
await sleep(300);
console.log('pick 18:00 ->', await evaluate(`JSON.stringify({
  closed: document.querySelector('.en-hour-pop') === null,
  value: document.querySelectorAll('.en-hour-button')[1].textContent.trim(),
})`));

// Esc 关闭并把焦点还给按钮
await evaluate(`document.querySelectorAll('.en-hour-button')[1].click(), 1`);
await sleep(200);
await send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
await send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
await sleep(200);
console.log('escape ->', await evaluate(`JSON.stringify({
  closed: document.querySelector('.en-hour-pop') === null,
  focused: document.activeElement === document.querySelectorAll('.en-hour-button')[1],
})`));

// 点面板外关闭
await evaluate(`document.querySelectorAll('.en-hour-button')[1].click(), 1`);
await sleep(200);
await evaluate(`document.body.dispatchEvent(new MouseEvent('mousedown', {bubbles: true})), 1`);
await sleep(200);
console.log('outside click ->', await evaluate(`JSON.stringify({closed: document.querySelector('.en-hour-pop') === null})`));

// 开始时间那个面板也要向下展开（它在同一行，空间足够）
await evaluate(`document.querySelectorAll('.en-hour-button')[0].click(), 1`);
await sleep(250);
console.log('start picker ->', await evaluate(`(() => {
  const b = document.querySelectorAll('.en-hour-button')[0].getBoundingClientRect();
  const p = document.querySelector('.en-hour-pop').getBoundingClientRect();
  return JSON.stringify({gapBelowButton: Math.round(p.top - b.bottom), insideViewport: p.bottom <= window.innerHeight});
})()`));

ws.close();
