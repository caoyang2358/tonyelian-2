#!/usr/bin/env node
/**
 * 截图核对：总量统计的四张卡片（产量卡的口径说明）。
 *
 * 用法：先启动前端与带 --remote-debugging-port 的 Chrome，
 *   CDP_PORT=9352 node scripts/ui-shot-totals.mjs [from] [to] [输出目录]
 */
import {writeFileSync} from 'node:fs';

const PORT = process.env.CDP_PORT || '9352';
const APP = process.env.APP_URL || 'http://127.0.0.1:5174/';
const FROM = process.argv[2] || '2026-12-06';
const TO = process.argv[3] || FROM;
const OUT = process.argv[4] || 'C:/Users/29514/AppData/Local/Temp';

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
await send('Emulation.setDeviceMetricsOverride', {width: 1440, height: 900, deviceScaleFactor: 1, mobile: false});
await send('Page.navigate', {url: APP + '?v=' + Date.now()});
await sleep(3000);
await evaluate(`(() => { const i = [...document.querySelectorAll('.sidebar a,.sidebar button,nav *')].find(el => el.textContent?.trim() === '生产与能源统计'); i?.click(); return 1; })()`);
await sleep(2500);

await evaluate(`(() => {
  const dates = [...document.querySelectorAll('input[type="date"]')];
  const hours = [...document.querySelectorAll('select')].filter(el => /^\\d{2}:00$/.test(el.value));
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
  const put = (el, v) => { setter.call(el, v); el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); };
  const pick = (el, v) => { el.value = v; el.dispatchEvent(new Event('change', {bubbles:true})); };
  put(dates[0], '${FROM}'); put(dates[1], '${TO}');
  if (hours[0]) pick(hours[0], '${process.argv[5] || "00:00"}');
  if (hours[1]) pick(hours[1], '${process.argv[6] || "18:00"}');
  [...document.querySelectorAll('button')].find(b => b.textContent?.trim() === '刷新')?.click();
  return 1;
})()`);
await sleep(2500);

console.log(await evaluate(`(() => {
  const cards = [...document.querySelectorAll('.en-quantity')].map(c => c.textContent.replace(/\\s+/g, ' ').trim());
  return JSON.stringify(cards, null, 1);
})()`));

const rect = await evaluate(`(() => {
  const grid = document.querySelector('.en-quantity-grid') || document.querySelector('.en-quantity').parentElement;
  const r = grid.getBoundingClientRect();
  return JSON.stringify({x: r.x + window.scrollX, y: r.y + window.scrollY, w: r.width, h: r.height});
})()`);
const box = JSON.parse(rect);
const shot = await send('Page.captureScreenshot', {format: 'png', clip: {x: box.x - 6, y: box.y - 6, width: box.w + 12, height: box.h + 12, scale: 2}});
writeFileSync(`${OUT}/totals-cards.png`, Buffer.from(shot.result.data, 'base64'));
console.log('saved:', `${OUT}/totals-cards.png`);
ws.close();
