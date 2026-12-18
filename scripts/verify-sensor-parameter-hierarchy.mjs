// Real local API/UI acceptance on disposable sensor records; existing business records remain untouched.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {mkdir,writeFile} from 'node:fs/promises';
import {fileURLToPath,pathToFileURL} from 'node:url';
import {loadDbConfig} from './db-env.mjs';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : 'playwright');
const db=loadDbConfig();
assert.equal(db.host,'127.0.0.1'); assert.equal(db.name,'copper_phase2_dev');
const sql=statement=>execFileSync(db.bin,['--no-defaults','--default-character-set=utf8mb4','-h'+db.host,'-P'+db.port,'-u'+db.user,db.name,'-N','-e',statement],
  {encoding:'utf8',env:{...process.env,MYSQL_PWD:db.password}}).trim();
const apiBase=process.env.SENSOR_HIERARCHY_API_BASE || 'http://127.0.0.1:5174/api/v1';
const out=new URL('../.local/verify/sensor-parameter-hierarchy/',import.meta.url); await mkdir(out,{recursive:true});
const browser=await chromium.launch({headless:true,executablePath:process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
const page=await browser.newPage({viewport:{width:1440,height:1000}});page.setDefaultTimeout(15000);
if(process.env.SENSOR_HIERARCHY_API_BASE) await page.route('**/api/v1/**',async route=>{
  const url=new URL(route.request().url());await route.fulfill({response:await route.fetch({url:apiBase+url.pathname.slice('/api/v1'.length)+url.search})});
});
const tag=randomUUID().slice(0,8), operator='测点参数层级验收-'+tag;
const meta=extra=>({requestId:randomUUID(),operatorName:operator,...extra});
await page.addInitScript(name=>localStorage.setItem('eq-operator-name',name),operator);
const report={checks:[],browserErrors:[]};page.on('pageerror',error=>report.browserErrors.push(error.message));
async function api(method,path,body,status=200){
 const response=await page.request.fetch(apiBase+path,{method,data:body});const json=await response.json();
 assert.equal(response.status(),status,`${method} ${path}: ${JSON.stringify(json)}`);return json.data;
}
async function check(name,run){await run();report.checks.push(name);console.log('PASS '+name);}
async function shot(name){await page.screenshot({path:fileURLToPath(new URL(name+'.png',out)),fullPage:true});}
let equipment,sensor;const parameters=[];
const sensorDetail=()=>api('GET','/sensors/'+sensor.sensorId);
const row=code=>page.locator('.eq-sensor-param').filter({hasText:code});
const find=async id=>(await sensorDetail()).parameters.find(p=>p.parameterId===id);
async function create(code){
 const p=await api('POST',`/sensors/${sensor.sensorId}/parameters`,{...meta(),parameterCode:code,name:code+'压力',
  dataType:'DECIMAL',unitCode:'Pa',decimalPlaces:2,samplingIntervalSeconds:5,enabled:true,rule:null});parameters.push(p.parameterId);return p;
}
async function config(p,extra){return api('PUT',`/sensor-parameters/${p.parameterId}/configuration`,{...meta({expectedVersion:p.version}),
 name:p.name,unitCode:p.unitCode,decimalPlaces:p.decimalPlaces,samplingIntervalSeconds:p.samplingIntervalSeconds,enabled:p.enabled,rule:null,...extra});}
try {
 equipment=await api('POST','/equipment',{...meta(),code:'HIER-EQ-'+tag,name:operator,workshopId:'1',responsiblePerson:operator,enabled:true,
  profile:{typeCode:'OTHER',model:null,installationLocation:null,manufacturer:null,factorySerialNo:null,purchasedOn:null,commissionedOn:null,
   expectedLifeYears:null,warrantyExpiresOn:null,managementStatus:'IN_USE',technicalParameters:[]}});
 sensor=await api('POST','/sensors',{...meta(),sensorCode:'HIER-'+tag,name:'验收测点',equipmentId:equipment.id,
  sensorType:'压力',location:'出口侧',purpose:'出口压力监测',enabled:true});
 let clean=await create('CLEAN'), history=await create('HISTORY');
 const rule={normalLower:null,normalUpper:null,alarmLower:null,alarmUpper:'90',unitCode:'Pa',triggerMode:'IMMEDIATE',durationSeconds:null,enabled:true};
 clean=await config(clean,{rule}); clean=await config(clean,{rule:{...rule,alarmUpper:'95'}});
 await check('多版规则本身不锁死误建参数，未使用参数可删除',async()=>{
  const checked=await api('GET',`/sensor-parameters/${clean.parameterId}/deletion-check`);assert.equal(checked.allowed,true);
 });
 await page.goto('http://127.0.0.1:5174');await page.locator('.asset-entry').filter({hasText:operator}).click();
 await page.getByRole('tab',{name:'测点',exact:true}).click();await page.locator('.eq-sensor-head').filter({hasText:sensor.sensorCode}).click();
 await check('测点与参数分区，操作明确指向各自对象，无重复缺数警告',async()=>{
  await row('CLEAN').waitFor();
  assert.equal(await page.getByRole('button',{name:'编辑测点',exact:true}).count(),1);
  assert.equal(await page.getByRole('button',{name:'删除测点',exact:true}).count(),1);
  assert.equal(await page.getByRole('button',{name:'新增参数',exact:true}).count(),1);
  assert.equal(await row('CLEAN').getByRole('button',{name:'编辑参数',exact:true}).count(),1);
  assert.equal(await row('CLEAN').getByRole('button',{name:'删除参数',exact:true}).count(),1);
  assert.equal(await page.getByRole('button',{name:/^(修改|删除)$/}).count(),0);
  const text=await page.locator('.eq-sensor-item').innerText();
  assert(!text.includes('缺参数或缺采集来源'));assert(!text.includes('暂无原始采集记录'));assert(text.includes('尚无读数'));
  await shot('desktop');
 });
 await check('编辑参数正确归属且说明采样用途，编辑测点入口独立',async()=>{
  await row('CLEAN').getByRole('button',{name:'编辑参数',exact:true}).click();
  const form=page.getByRole('dialog',{name:'修改参数',exact:true});
  assert((await form.innerText()).includes('CLEAN'));assert((await form.innerText()).includes('现场采集频率由采集端配置'));
  await form.getByRole('button',{name:'取消',exact:true}).click();
  await page.getByRole('button',{name:'编辑测点',exact:true}).click();
  assert.equal(await page.getByRole('dialog',{name:'修改测点',exact:true}).count(),1);
  await page.getByRole('dialog',{name:'修改测点',exact:true}).getByRole('button',{name:'取消',exact:true}).click();
 });
 await check('窄屏层级与操作可见，删除取消不改数据',async()=>{
  await page.setViewportSize({width:390,height:844});await shot('mobile');
  assert(await row('CLEAN').getByRole('button',{name:'删除参数',exact:true}).isVisible());
  const button=row('CLEAN').getByRole('button',{name:'删除参数',exact:true});await button.click();
  const dialog=page.getByRole('dialog',{name:'删除参数',exact:true});await dialog.getByPlaceholder('如：误建参数，重复配置').waitFor();
  await shot('delete-mobile');await page.keyboard.press('Escape');await dialog.waitFor({state:'hidden'});
  assert.equal((await find(clean.parameterId)).parameterCode,'CLEAN');
  assert.equal(await button.evaluate(el=>el===document.activeElement),true);
  await page.setViewportSize({width:1440,height:1000});
 });
 await check('真实删除参数清理多版规则，所属测点及其他参数保留，重复请求幂等',async()=>{
  await row('CLEAN').getByRole('button',{name:'删除参数',exact:true}).click();const dialog=page.getByRole('dialog',{name:'删除参数',exact:true});
  await dialog.getByPlaceholder('如：误建参数，重复配置').fill('误建参数，层级验收');
  const pending=page.waitForResponse(r=>r.request().method()==='DELETE'&&r.url().endsWith('/sensor-parameters/'+clean.parameterId));
  await dialog.getByRole('button',{name:'确认删除参数',exact:true}).click();const response=await pending;assert.equal(response.status(),200,await response.text());
  await row('CLEAN').waitFor({state:'hidden'});assert.equal((await sensorDetail()).parameterCount,1);
  await api('DELETE','/sensor-parameters/'+clean.parameterId,response.request().postDataJSON());
  assert.equal(sql('SELECT COUNT(*) FROM p2_alert_rule_version WHERE parameter_id='+clean.parameterId),'0');
  assert.equal(sql("SELECT COUNT(*) FROM p2_change_log WHERE object_type='SENSOR_PARAMETER' AND action='DELETE' AND object_id='"+clean.parameterId+"'"),'1');
 });
 await check('原始历史（含软删除）阻止删除，页面引导停用并保留原始记录',async()=>{
  sql(`INSERT INTO ods_sensor_data(source_system,source_record_id,sensor_code,parameter_code,collect_time,value_num,source_unit,quality_code,is_deleted)
       VALUES('HIERARCHY-VERIFY','${tag}','${sensor.sensorCode}','HISTORY',NOW(),2,'Pa','GOOD',1)`);
  const checked=await api('GET',`/sensor-parameters/${history.parameterId}/deletion-check`);assert.equal(checked.allowed,false);
  assert(checked.blockers.some(b=>b.type==='COLLECTION_DATA'));
  await api('DELETE',`/sensor-parameters/${history.parameterId}`,{...meta({expectedVersion:history.version}),confirmed:true,reason:'验收阻塞'},409);
  await row('HISTORY').getByRole('button',{name:'删除参数',exact:true}).click();const dialog=page.getByRole('dialog',{name:'删除参数',exact:true});
  await dialog.getByRole('button',{name:'前往停用参数',exact:true}).waitFor();await shot('history-protection');
  await dialog.getByRole('button',{name:'前往停用参数',exact:true}).click();
  const form=page.getByRole('dialog',{name:'修改参数',exact:true});await form.getByRole('checkbox').uncheck();
  await form.getByRole('button',{name:'保存配置',exact:true}).click();await form.waitFor({state:'hidden'});
  assert.equal((await find(history.parameterId)).enabled,false);
  assert.equal(sql(`SELECT COUNT(*) FROM ods_sensor_data WHERE source_system='HIERARCHY-VERIFY' AND source_record_id='${tag}'`),'1');
 });
 await check('监测快照和告警事件分别保护参数，不允许绕过前端',async()=>{
  let monitor=await create('MONITOR');
  sql(`INSERT INTO ads_parameter_monitor(sensor_id,parameter_id,workshop_id,equipment_id,unit_code,latest_value,quality_status,limit_status,latest_collect_time,refresh_time)
   VALUES(${sensor.sensorId},${monitor.parameterId},1,${equipment.id},'Pa',2,'GOOD','NORMAL',NOW(),NOW())`);
  assert((await api('GET',`/sensor-parameters/${monitor.parameterId}/deletion-check`)).blockers.some(b=>b.type==='MONITOR'));
  await api('DELETE',`/sensor-parameters/${monitor.parameterId}`,{...meta({expectedVersion:monitor.version}),confirmed:true,reason:'保护验收'},409);
  let event=await create('EVENT');event=await config(event,{rule});
  assert.equal((await api('POST','/alert-events/evaluate',{parameterId:event.parameterId,value:'100'})).verdict,'TRIGGERED');
  assert((await api('GET',`/sensor-parameters/${event.parameterId}/deletion-check`)).blockers.some(b=>b.type==='ALERT_EVENT'));
  await api('DELETE',`/sensor-parameters/${event.parameterId}`,{...meta({expectedVersion:event.version}),confirmed:true,reason:'保护验收'},409);
 });
 await check('版本冲突保护并发修改，更新版本后可正常删除',async()=>{
  let stale=await create('VERSION');const previous=stale.version;stale=await config(stale,{name:'更正后的名称'});
  await api('DELETE',`/sensor-parameters/${stale.parameterId}`,{...meta({expectedVersion:previous}),confirmed:true,reason:'并发验收'},409);
  assert.equal((await find(stale.parameterId)).name,'更正后的名称');
  await api('DELETE',`/sensor-parameters/${stale.parameterId}`,{...meta({expectedVersion:stale.version}),confirmed:true,reason:'误建清理'});
 });
 assert.deepEqual(report.browserErrors,[]);
} finally {
 try {
  if(sensor){
   // Only disposable records with this unique sensor identity are eligible for direct fixture cleanup.
   assert.equal(sql(`SELECT sensor_code FROM dim_sensor WHERE sensor_id=${sensor.sensorId}`),sensor.sensorCode);
   sql(`DELETE FROM p2_alert_event WHERE sensor_id=${sensor.sensorId}; DELETE FROM ads_parameter_monitor WHERE sensor_id=${sensor.sensorId};
        DELETE FROM ods_sensor_data WHERE source_system='HIERARCHY-VERIFY' AND sensor_code='${sensor.sensorCode}';`);
   const current=await sensorDetail();await api('DELETE','/sensors/'+sensor.sensorId,{...meta({expectedVersion:current.version}),reason:'临时验收测点清理',confirmed:true});
  }
  if(equipment){const current=await api('GET','/equipment/'+equipment.id);await api('DELETE','/equipment/'+equipment.id,{...meta({expectedVersion:current.version}),reason:'临时验收设备清理',confirmed:true});}
 } finally {await writeFile(new URL('report.json',out),JSON.stringify(report,null,2));await browser.close();}
}
