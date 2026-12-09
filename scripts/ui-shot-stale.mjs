#!/usr/bin/env node
/**
 * 截图核对：页首「账已过期」条（S2-K07）与点开后的重算表单。
 *
 * 用法：
 *   1) 后端 18280、前端 5174 已起；
 *   2) Chrome 带 --remote-debugging-port=9352 起（临时 profile）；
 *   3) CDP_PORT=9352 node scripts/ui-shot-stale.mjs [输出目录]
 *
 * 前提：库里要有一条「核算之后才录入」的流水，否则账是新的、条不会出现。
 * 造法见 .local/（临时改 recorded_at 再还原），不要用真业务数据验证这件事。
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

const opened = await evaluate(`(() => {
  const item = [...document.querySelectorAll('.sidebar a, .sidebar button, .nav-item, nav *')]
    .find(el => el.textContent?.trim() === '生产与能源统计');
  if (!item) return 'no-nav';
  item.click();
  return 'ok';
})()`);
console.log('nav:', opened);
await sleep(2500);

const bannerText = await evaluate(`(() => {
  const el = document.querySelector('.en-stale');
  return el ? el.innerText.replace(/\\s+/g, ' ').trim() : null;
})()`);
console.log('banner:', bannerText);

const shot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: true});
writeFileSync(`${OUT}/stale-banner.png`, Buffer.from(shot.result.data, 'base64'));
console.log('saved:', `${OUT}/stale-banner.png`);

// 展开重算表单再截一张：这一步要能看到「经办人 / 重算原因」两个必填项。
const asked = await evaluate(`(() => {
  const el = [...document.querySelectorAll('.en-stale button')]
    .find(node => node.textContent?.trim() === '重新核算');
  if (!el) return 'no-button';
  el.click();
  return 'ok';
})()`);
console.log('open form:', asked);
await sleep(1200);

const formShot = await send('Page.captureScreenshot', {format: 'png', captureBeyondViewport: true});
writeFileSync(`${OUT}/stale-form.png`, Buffer.from(formShot.result.data, 'base64'));
console.log('saved:', `${OUT}/stale-form.png`);

ws.close();
