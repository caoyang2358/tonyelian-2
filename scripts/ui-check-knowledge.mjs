import assert from "node:assert/strict";
import { writeFileSync } from "node:fs";
const target = await (
  await fetch("http://127.0.0.1:9338/json/new", { method: "PUT" })
).json();
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((r) => ws.addEventListener("open", r));
let seq = 0;
const pending = new Map();
ws.addEventListener("message", (e) => {
  const m = JSON.parse(e.data);
  if (m.id) {
    pending.get(m.id)?.(m);
    pending.delete(m.id);
  }
});
const send = (method, params = {}) =>
  new Promise((r) => {
    const id = ++seq;
    pending.set(id, r);
    ws.send(JSON.stringify({ id, method, params }));
  });
const run = async (expression) => {
  const r = await send("Runtime.evaluate", {
    expression,
    returnByValue: true,
    awaitPromise: true,
  });
  if (r.result.exceptionDetails)
    throw Error(JSON.stringify(r.result.exceptionDetails));
  return r.result.result.value;
};
const wait = () => new Promise((r) => setTimeout(r, 600));
const click = async (text) => {
  assert.ok(
    await run(
      `(()=>{const b=[...document.querySelectorAll('button')].find(b=>(b.textContent.trim()===${JSON.stringify(text)}||b.querySelector('span')?.textContent===${JSON.stringify(text)}));if(!b)return false;b.click();return true})()`,
    ),
    text,
  );
  await wait();
};
await send("Page.navigate", { url: "http://127.0.0.1:5174/" });
await wait();
await click("运维知识库");
assert.ok(await run("document.body.innerText.includes('选择设备和故障')"));
await click("新增知识");
assert.equal(
  await run('document.querySelectorAll(".knowledge-page form").length'),
  1,
);
assert.equal(
  await run(
    'document.querySelectorAll(".knowledge-filters,.knowledge-list, .knowledge-page article").length',
  ),
  0,
  "editor replaces the list and detail",
);
assert.ok(
  await run(
    'document.getElementById("knowledge-view-title").getBoundingClientRect().top < innerHeight',
  ),
  "new article is visible without scrolling",
);
assert.equal(
  await run('document.querySelectorAll(".rich-toolbar select").length'),
  0,
  "editor toolbar no longer exposes heading levels",
);
await send("Page.captureScreenshot", { format: "png" }).then((r) =>
  writeFileSync(
    ".local/knowledge-editor-ui.png",
    Buffer.from(r.result.data, "base64"),
  ),
);
await run(`(()=>{const s=document.querySelector('select[name="category"]');const setter=Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set;setter.call(s,'TROUBLESHOOTING');s.dispatchEvent(new Event('change',{bubbles:true}));})()`);
await wait();
await click("添加步骤");
await click("添加步骤");
assert.equal(
  await run(
    'document.querySelectorAll(".knowledge-page fieldset textarea").length',
  ),
  2,
);
await click("取消编辑");
assert.equal(
  await run('document.querySelectorAll(".knowledge-form").length'),
  0,
);
await click("从已验收工单整理案例");
assert.equal(
  await run(
    'document.querySelectorAll(".knowledge-list,.knowledge-filters").length',
  ),
  0,
  "source picker replaces list",
);
assert.equal(
  await run('document.getElementById("knowledge-view-title").textContent'),
  "整理维修案例",
);
await click("返回知识列表");
await send("Emulation.setDeviceMetricsOverride", {
  width: 1440,
  height: 1000,
  deviceScaleFactor: 1,
  mobile: false,
});
await send("Page.captureScreenshot", { format: "png" }).then((r) =>
  writeFileSync(
    ".local/knowledge-list-ui.png",
    Buffer.from(r.result.data, "base64"),
  ),
);
assert.equal(await run("document.querySelectorAll('.kb-cover').length"), 5);
await run("document.querySelector('[data-category=INTRODUCTION].kb-cover').click()");
await wait();
assert.ok(await run("document.querySelector('[data-category=INTRODUCTION].kb-cover').getAttribute('aria-pressed') === 'true'"));
assert.ok(await run("[...document.querySelectorAll('.kb-card')].every(card => card.dataset.category === 'INTRODUCTION')"));
await click("全部知识");
const firstTitle = await run(
  "document.querySelector('.kb-card-select strong')?.textContent",
);
assert.ok(firstTitle);
assert.equal(await run("document.querySelector('.kb-preview h4')?.textContent"), firstTitle);
await run("document.querySelector('.kb-card [data-article-id]').click()");
await wait();
assert.equal(
  await run('document.querySelectorAll(".knowledge-page article").length'),
  1,
);
// Rich text is sanitized before rendering; unsafe event attributes must never survive.
assert.equal(
  await run(
    'document.querySelectorAll(".knowledge-page article [onerror]").length',
  ),
  0,
);
await send("Page.captureScreenshot", { format: "png" }).then((r) =>
  writeFileSync(
    ".local/knowledge-page.png",
    Buffer.from(r.result.data, "base64"),
  ),
);
await click("设备管理");
assert.ok(await run("document.body.innerText.includes('设备')"));
await click("运维管理");
assert.ok(await run("document.body.innerText.includes('维修')"));
await click("设备组网");
assert.ok(await run("document.body.innerText.includes('车间')"));
await click("运维知识库");
// Force an unavailable list API and verify explicit failure + retry.
await run(
  `window.__originalFetch=window.fetch;window.fetch=(input,init)=>String(input).includes('/knowledge-articles?')?Promise.reject(new TypeError('offline')):window.__originalFetch(input,init)`,
);
await run(
  `(()=>{const input=[...document.querySelectorAll('.knowledge-page input')][0];const setter=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;setter.call(input,'失败测试');input.dispatchEvent(new Event('input',{bubbles:true}));})()`,
);
await wait();
assert.ok(
  await run("document.querySelector('.knowledge-page [role=alert]')!==null"),
);
await run("window.fetch=window.__originalFetch");
await click("重试");
// A temporary response in this tab exercises a missing attachment without writing a test article.
await run(`(()=>{const input=document.querySelector('.knowledge-search-field input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'');input.dispatchEvent(new Event('input',{bubbles:true}));})()`);
await wait();
await run(`
  window.fetch=async (input,init)=>{
    const url=new URL(String(input), location.href);
    if(url.pathname.includes('/attachments/')) throw new TypeError('unavailable');
    const response=await window.__originalFetch(input,init);
    if(!/^\\/api\\/v1\\/knowledge-articles\\/[^/]+$/.test(url.pathname)) return response;
    const body=await response.json();
    body.data.attachmentIds=['10000001'];
    body.data.content='<p>安全文本</p><img src="invalid" onerror="alert(1)">';
    return Response.json(body);
  }`);
await run("document.querySelector('.kb-card [data-article-id]').click()");
await wait();
assert.ok(
  await run(
    "document.querySelector('.knowledge-page article').innerText.includes('不可用')",
  ),
);
assert.ok(
  await run(
    "document.querySelector('.knowledge-page article').innerText.includes('安全文本')",
  ),
);
assert.equal(await run("document.querySelectorAll('.knowledge-page article img,.knowledge-page article [onerror]').length"), 0);
await run("window.fetch=window.__originalFetch");
await send("Emulation.setDeviceMetricsOverride", {
  width: 1440,
  height: 1000,
  deviceScaleFactor: 1,
  mobile: false,
});
await send("Page.captureScreenshot", { format: "png" }).then((r) =>
  writeFileSync(
    ".local/knowledge-page.png",
    Buffer.from(r.result.data, "base64"),
  ),
);
console.log(
  "PASS knowledge browse/detail/form/steps/safe text/API failure/retry and equipment/maintenance/network navigation",
);
ws.close();
