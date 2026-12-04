#!/usr/bin/env node
/**
 * 截图核对：当日能源费用结算单抽屉。
 *
 * 用法：先启动前端（默认 5174）与带 --remote-debugging-port 的 Chrome，
 *   CDP_PORT=9352 node scripts/ui-shot-day-detail.mjs [输出目录]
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

// 默认区间是「当前时刻往前」，业务数据只到 11-19，先把开始时间拨回去再刷新
const range = await evaluate(`(() => {
  const dates = [...document.querySelectorAll('input[type="date"]')];
  if (dates.length < 2) return 'no-input';
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
  const put = (el, value) => {
    setter.call(el, value);
    el.dispatchEvent(new Event('input', {bubbles: true}));
    el.dispatchEvent(new Event('change', {bubbles: true}));
  };
  put(dates[0], '2026-11-19');
  put(dates[1], '2026-11-20');
  return dates.map(el => el.value).join(' → ');
})()`);
console.log('range:', range);
await sleep(400);
await evaluate(`(() => {
  const btn = [...document.querySelectorAll('button')].find(el => el.textContent?.trim() === '刷新');
  if (btn) btn.click();
  return true;
})()`);
await sleep(2500);

// 点开某个车间的某一天
const clicked = await evaluate(`(() => {
  const cells = [...document.querySelectorAll('table button.en-link')]
    .filter(el => el.textContent?.trim() === '2026-11-19');
  if (cells.length === 0) return 'no-row';
  cells[0].scrollIntoView({block: 'center'});
  cells[0].click();
  return 'ok:' + cells.length;
})()`);
console.log('row:', clicked);
await sleep(1800);

const probe = await evaluate(`(() => {
  const card = document.querySelector('.en-summary');
  const basis = document.querySelector('.en-summary-basis');
  const facts = document.querySelector('.en-summary-facts');
  const rect = el => el ? {top: Math.round(el.getBoundingClientRect().top), h: Math.round(el.getBoundingClientRect().height)} : null;
  return JSON.stringify({
    drawer: !!document.querySelector('.en-sheet'),
    card: rect(card),
    basis: basis ? {rect: rect(basis), text: basis.textContent.trim()} : null,
    legacyFacts: !!facts,
    bodyText: card ? card.textContent.replace(/\\s+/g, ' ').trim() : null,
  });
})()`);
console.log('probe:', probe);

const shot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: false});
writeFileSync(`${OUT}/day-detail.png`, Buffer.from(shot.result.data, 'base64'));
console.log('saved:', `${OUT}/day-detail.png`);
ws.close();
