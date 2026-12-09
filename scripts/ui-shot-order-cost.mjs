#!/usr/bin/env node
/**
 * 截图核对：订单盈亏抽屉里的成本构成。
 *
 * 用法：先启动前端（默认 5174）与带 --remote-debugging-port 的 Chrome，
 *   CDP_PORT=9352 node scripts/ui-shot-order-cost.mjs [输出目录]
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
await send('Emulation.setDeviceMetricsOverride', {width: 1440, height: 900, deviceScaleFactor: 2, mobile: false});
await send('Page.navigate', {url: APP + '?v=' + Date.now()});
await sleep(3000);

// 左栏进「生产与能源统计」
const opened = await evaluate(`(() => {
  const item = [...document.querySelectorAll('.sidebar a, .sidebar button, .nav-item, nav *')]
    .find(el => el.textContent?.trim() === '生产与能源统计');
  if (!item) return 'no-nav';
  item.click();
  return 'ok';
})()`);
console.log('nav:', opened);
await sleep(2500);

// 切到「订单盈亏」
const tab = await evaluate(`(() => {
  const item = [...document.querySelectorAll('button, [role="tab"], a')]
    .find(el => el.textContent?.trim() === '订单盈亏');
  if (!item) return 'no-tab';
  item.click();
  return 'ok';
})()`);
console.log('tab:', tab);
await sleep(2500);

// 先留一张列表整页，「一张单一行、四种来源并列」的总体样子也要能核对。
if (process.env.LIST_SHOT) {
  const listShot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: true});
  writeFileSync(`${OUT}/order-list.png`, Buffer.from(listShot.result.data, 'base64'));
  console.log('saved:', `${OUT}/order-list.png`);
}

// 点某张单的「测算依据」。默认第一行；ORDER_NO 指定时就找那一行——
// 三种材料来源（自产 / 外购 / 混合）必须分别看，不能只截第一行。
const orderNo = process.env.ORDER_NO || '';
const detail = await evaluate(`(() => {
  const wanted = ${JSON.stringify(orderNo)};
  const rows = [...document.querySelectorAll('tr')];
  const row = wanted ? rows.find(tr => tr.textContent?.includes(wanted)) : rows.find(tr => tr.querySelector('button'));
  if (!row) return 'no-row';
  const link = [...row.querySelectorAll('button')].find(el => el.textContent?.trim() === '测算依据')
    || [...document.querySelectorAll('button')].find(el => el.textContent?.trim() === '测算依据');
  if (!link) return 'no-link';
  link.click();
  return 'ok';
})()`);
console.log('detail:', detail);
await sleep(2000);

const box = JSON.parse(await evaluate(`(() => {
  const drawer = document.querySelector('.en-order-sheet');
  if (!drawer) return JSON.stringify(null);
  const r = drawer.getBoundingClientRect();
  return JSON.stringify({x: r.x, y: r.y, w: r.width, h: r.height});
})()`));
if (!box) {
  console.log('drawer not found');
  process.exit(1);
}
const shot = await send('Page.captureScreenshot', {
  format: 'png',
  clip: {x: box.x, y: box.y, width: box.w, height: Math.min(box.h, 900), scale: 2},
});
const path = `${OUT}/order-cost${orderNo ? '-' + orderNo.replace(/[^0-9A-Za-z]+/g, '') : ''}.png`;
writeFileSync(path, Buffer.from(shot.result.data, 'base64'));
console.log('saved:', path);
ws.close();
