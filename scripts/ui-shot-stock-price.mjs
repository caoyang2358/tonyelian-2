#!/usr/bin/env node
/**
 * 截图核对：库存价值页两列金额（账面 / 按物料价估值）、手输铜价试算、物料单价抽屉。
 * 用法：CDP_PORT=9352 node scripts/ui-shot-stock-price.mjs [输出目录]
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

await send('Page.enable');
await send('Runtime.enable');
await send('Page.navigate', {url: APP});
await sleep(2400);

const evaluate = async expression => {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  return result.result?.result?.value;
};

const shot = async name => {
  await sleep(1300);
  const result = await send('Page.captureScreenshot', {format: 'png'});
  writeFileSync(`${OUT}/${name}.png`, Buffer.from(result.result.data, 'base64'));
  return `${OUT}/${name}.png`;
};

await evaluate(`(() => {
  const card = [...document.querySelectorAll('button, a, [role="button"]')]
    .find(el => (el.textContent || '').includes('生产与能源统计'));
  if (card) card.click();
})()`);
await sleep(1800);

await evaluate(`(() => {
  const tab = [...document.querySelectorAll('.en-view-tab')].find(el => el.textContent.trim() === '库存价值');
  if (tab) tab.click();
})()`);
await sleep(1600);

const headers = await evaluate(`[...document.querySelectorAll('.en-table thead th')].map(el => el.textContent.trim())`);
console.log('stock headers:', JSON.stringify(headers));

const rows = await evaluate(`[...document.querySelectorAll('.en-table tbody tr')].map(tr =>
  [...tr.querySelectorAll('td')].map(td => td.innerText.replace(/\\n/g, ' ').trim()))`);
console.log('stock rows:', JSON.stringify(rows, null, 1));

const total = await evaluate(`(() => {
  const row = document.querySelector('.en-sum-row');
  return row ? [...row.querySelectorAll('td')].map(td => td.innerText.trim()) : null;
})()`);
console.log('total row:', JSON.stringify(total));

const hint = await evaluate(`document.querySelector('.en-stock-relation')?.innerText ?? 'none'`);
console.log('relation hint:', JSON.stringify(hint));
console.log('saved:', await shot('p-stock'));

// 展开「按参考铜价估算库存」，手输 70000 看试算
const foldOpened = await evaluate(`(() => {
  const details = [...document.querySelectorAll('details.en-run-tools')]
    .find(el => (el.querySelector('summary')?.textContent || '').includes('按参考铜价估算库存'));
  if (!details) return 'not-found';
  details.open = true;
  details.dispatchEvent(new Event('toggle'));
  return 'ok';
})()`);
console.log('open estimate fold:', foldOpened);
await sleep(1200);
await evaluate(`(() => {
  const input = document.querySelector('section[aria-label="参考铜价试算"] input[type="number"]');
  if (!input) return 'no-input';
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
  setter.call(input, '70000');
  input.dispatchEvent(new Event('input', {bubbles: true}));
  return 'ok';
})()`);
await sleep(900);
const estimateRows = await evaluate(`[...document.querySelectorAll('section[aria-label="参考铜价试算"] tbody tr')].map(tr =>
  [...tr.querySelectorAll('td')].map(td => td.innerText.replace(/\\n/g, ' ').trim()))`);
console.log('estimate rows @70000:', JSON.stringify(estimateRows));
console.log('saved:', await shot('p-estimate'));

// 打开「维护单价」抽屉
const opened = await evaluate(`(() => {
  const btn = [...document.querySelectorAll('button')].find(el => el.textContent.trim() === '维护单价');
  if (!btn) return 'not-found';
  btn.click();
  return 'ok';
})()`);
console.log('open price drawer:', opened);
await sleep(1600);

const options = await evaluate(`[...document.querySelectorAll('.en-price-form select option')].map(o => o.textContent.trim())`);
console.log('material options:', JSON.stringify(options));
const currentRows = await evaluate(`[...document.querySelectorAll('.en-price-current tbody tr')].map(tr =>
  [...tr.querySelectorAll('td')].map(td => td.innerText.replace(/\\n/g, ' ').trim()))`);
console.log('current prices:', JSON.stringify(currentRows));
const drawerHints = await evaluate(`[...document.querySelectorAll('.en-price-current .en-hint')].map(el => el.innerText.trim())`);
console.log('drawer hints:', JSON.stringify(drawerHints, null, 1));
console.log('saved:', await shot('p-price-drawer'));

ws.close();
