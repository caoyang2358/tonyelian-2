#!/usr/bin/env node
/**
 * 截图核对：合并后的页签与库存价值页。
 * 用法：CDP_PORT=9352 node scripts/ui-shot-merge-views.mjs [输出目录]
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
await sleep(2200);

const evaluate = async expression => {
  const result = await send('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
  return result.result?.result?.value;
};

/** 点第 n 个页签（按可见文字找）。 */
const clickTab = async label => evaluate(`(() => {
  const tab = [...document.querySelectorAll('.en-view-tab')].find(el => el.textContent.trim() === ${JSON.stringify(label)});
  if (!tab) return 'not-found';
  tab.click();
  return 'ok';
})()`);

const shot = async name => {
  await sleep(1200);
  const result = await send('Page.captureScreenshot', {format: 'png'});
  writeFileSync(`${OUT}/${name}.png`, Buffer.from(result.result.data, 'base64'));
  return `${OUT}/${name}.png`;
};

// 进入系统二 · 生产与能源统计
const entered = await evaluate(`(() => {
  const card = [...document.querySelectorAll('button, a, [role="button"]')]
    .find(el => (el.textContent || '').includes('生产与能源统计'));
  if (!card) return 'card-not-found';
  card.click();
  return 'ok';
})()`);
console.log('enter:', entered);
await sleep(1600);

const tabs = await evaluate(`[...document.querySelectorAll('.en-view-tab')].map(el => el.textContent.trim())`);
console.log('tabs:', JSON.stringify(tabs));
console.log('saved:', await shot('v-tabs'));

const stock = await clickTab('库存价值');
console.log('stock:', stock);
await sleep(1500);
const headers = await evaluate(`[...document.querySelectorAll('.en-table thead th')].map(el => el.textContent.trim())`);
console.log('stock headers:', JSON.stringify(headers));
const estimate = await evaluate(`document.querySelector('.en-run-tools summary')?.textContent ?? 'none'`);
console.log('estimate block:', estimate);
console.log('saved:', await shot('v-stock'));

const price = await clickTab('能源价格');
console.log('price:', price);
await sleep(1500);
console.log('saved:', await shot('v-price'));

ws.close();
