import {useCallback, useEffect, useMemo, useState} from 'react';
import type {FormEvent, ReactNode} from 'react';
import type {IconName, Page} from '../../components/Icon';
import {Icon} from '../../components/Icon';
import {ApiError} from '../../lib/api';
import {businessDate as localDate} from '../../lib/businessDate';
import {planningApi} from './planningApi';
import {OrderProductionProgress} from './OrderProductionProgress';
import type {Capacity, CapacityDay, Inventory, Material, Movement, OpenPlan, Order, PlanTask} from './planningApi';
import './planning.css';
import './planning-plan.css';

type View = 'orders' | 'inventory' | 'capacity' | 'calendar';
const uuid = () => crypto.randomUUID();
const materialLabel = (m: Material) => m.type === 'COPPER_PLATE' ? '铜板' : m.type === 'COPPER_ROD' ? 'Φ8 铜杆' : `成品铜丝 ${m.specification}`;
const resultLabel = (value: string) => ({PENDING: '待处理', COMPLETED: '已完成', PARTIAL: '不足量结束', CANCELLED: '已取消', FULL_DELIVERED: '已足额交付', NORMAL_COMPLETED: '生产已结束', SHORTFALL_COMPLETED: '不足量结束', NO_PRODUCTION: '现货交付', INCOMPLETE: '待补成本', PLANNED: '已计划'}[value] || value);
const movementLabels: Record<string,string> = {OPENING:'期初入库', PLATE_RECEIPT:'铜板到货', PRODUCTION_RECEIPT:'生产入库', PRODUCTION_ISSUE:'生产领料', PURCHASE_RECEIPT:'外购入库', OTHER_RECEIPT:'其他入库', OTHER_ISSUE:'其他出库', DELIVERY:'订单交付', CORRECTION:'库存更正'};
const orderOpen = (o:Order) => o.deliveryResult === 'PENDING' && o.productionResult !== 'CANCELLED';

export function PlanningPage({item, onOpenTask}: {
  item: {id: Exclude<Page, 'equipment'>; label: string}; onOpenTask: (task: PlanTask) => void;
}) {
  const [view, setView] = useState<View>('orders');
  const [materials, setMaterials] = useState<Material[]>([]);
  const [orders, setOrders] = useState<Order[]>([]);
  const [inventory, setInventory] = useState<Inventory[]>([]);
  const [capacities, setCapacities] = useState<Capacity[]>([]);
  const [days, setDays] = useState<CapacityDay[]>([]);
  const [tasks, setTasks] = useState<PlanTask[]>([]);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [orderModal, setOrderModal] = useState(false);
  const [materialModal, setMaterialModal] = useState(false);
  const [detail, setDetail] = useState<Order | null>(null);
  const [planOrder, setPlanOrder] = useState<Order | null>(null);
  const [openPlan,setOpenPlan] = useState<OpenPlan|null>(null);
  const [planLookup,setPlanLookup] = useState<'loading'|'ready'|'error'>('loading');
  const [planActionBusy,setPlanActionBusy] = useState(false);
  const [planActionError,setPlanActionError] = useState('');
  const [cancelPlanRequestId,setCancelPlanRequestId] = useState('');
  const [keyword, setKeyword] = useState('');
  const [activeOnly, setActiveOnly] = useState(false);
  const [spec, setSpec] = useState('');
  const [focusedOrder, setFocusedOrder] = useState('');
  const [range, setRange] = useState(() => ({from:localDate(-30), to:localDate(60)}));
  const [calendarBusy, setCalendarBusy] = useState(true);
  const [calendarError, setCalendarError] = useState('');
  const [refresh, setRefresh] = useState(0);
  const [movements, setMovements] = useState<Movement[]>([]);
  const [operation, setOperation] = useState<{type:string; requestId:string; order?:Order} | null>(null);
  const [operationBusy, setOperationBusy] = useState(false);
  const [operationError, setOperationError] = useState('');

  const load = useCallback(async () => {
    setBusy(true); setError('');
    try {
      const [m, firstOrders, i, c, d, stockMovements] = await Promise.all([
        planningApi.materials(), planningApi.orders({pageSize: '100'}), planningApi.inventory(),
        planningApi.capacities(), planningApi.capacityDays(localDate(), localDate(30)),
        planningApi.movements(),
      ]);
      const allOrders = [...firstOrders.data.items];
      for (let page=2; page<=Math.ceil(firstOrders.data.total / firstOrders.data.pageSize); page++) {
        allOrders.push(...(await planningApi.orders({pageSize:'100',page:String(page)})).data.items);
      }
      setMaterials(m.data.items); setOrders(allOrders); setInventory(i.data);
      setCapacities(c.data); setDays(d.data.items); setMovements(stockMovements.data);
    } catch (e) { setError(e instanceof Error ? e.message : '业务数据读取失败。'); }
    finally { setBusy(false); }
  }, []);
  useEffect(() => { void load(); }, [load]);
  useEffect(()=>{
    setOpenPlan(null);setPlanLookup('loading');setCancelPlanRequestId('');setPlanActionError('');
    if(!planOrder)return;
    const abort=new AbortController();
    void planningApi.openPlan(planOrder.orderId,abort.signal).then(r=>{
      if(!abort.signal.aborted){setOpenPlan(r.data);setPlanLookup('ready');}
    }).catch(()=>{if(!abort.signal.aborted)setPlanLookup('error');});
    return ()=>abort.abort();
  },[planOrder]);
  useEffect(() => {
    const controller = new AbortController();
    setCalendarBusy(true); setCalendarError('');
    void (async () => {
      try {
        const first = (await planningApi.planTasks(range.from, range.to, controller.signal)).data;
        const all = [...first.items];
        for (let page=2; page<=Math.ceil(first.total / first.pageSize); page++) {
          all.push(...(await planningApi.planTasks(range.from, range.to, controller.signal, page)).data.items);
        }
        if (!controller.signal.aborted) setTasks(all);
      } catch (e) {
        if (!controller.signal.aborted) setCalendarError(e instanceof Error ? e.message : '日计划读取失败。');
      } finally { if (!controller.signal.aborted) setCalendarBusy(false); }
    })();
    return () => controller.abort();
  }, [range, refresh]);
  const active = useMemo(() => orders.filter(orderOpen), [orders]);
  const upcoming = [...active].sort((a,b) => a.dueDate.localeCompare(b.dueDate) || a.orderNo.localeCompare(b.orderNo)).find(o => o.dueDate >= localDate());
  const filtered = (activeOnly ? active : orders).filter(o => (!spec || o.wireMaterialId === spec)
    && (!focusedOrder || o.orderId === focusedOrder)
    && `${o.orderNo} ${o.customerName} ${o.wireSpecification}`.toLowerCase().includes(keyword.trim().toLowerCase()));
  const wire = materials.filter(m => m.type !== 'COPPER_PLATE' && m.enabled);
  const isRodOrder = (o:Order) => wire.some(m=>m.materialId===o.wireMaterialId && m.type==='COPPER_ROD');

  const submitOrder = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault(); const fd = new FormData(e.currentTarget);
    try {
      await planningApi.createOrder({requestId: uuid(), orderNo: fd.get('orderNo'), customerName: fd.get('customerName'), wireMaterialId: fd.get('wireMaterialId'), requiredQuantityTon: fd.get('requiredQuantityTon'), dueDate: fd.get('dueDate'), manualPlannedRodTon: fd.get('manualPlannedRodTon') || null, contractAmountYuan: fd.get('contractAmountYuan') || null, amountConfirmed: fd.get('amountConfirmed') === 'on', operatorName: fd.get('operatorName')});
      setOrderModal(false); setNotice('订单已建立；下一步可在订单行编制正式计划。'); await load();
    } catch (x) { setError(x instanceof ApiError ? x.message : '订单保存失败。'); }
  };
  const submitMaterial = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault(); const fd = new FormData(e.currentTarget);
    try {
      await planningApi.createMaterial({requestId: uuid(), code: fd.get('code'), name: fd.get('name'), specification: fd.get('specification'), operatorName: fd.get('operatorName')});
      setMaterialModal(false); setNotice('铜丝规格已新增，实物库存仍为 0。'); await load();
    } catch (x) { setError(x instanceof Error ? x.message : '规格保存失败。'); }
  };
  const submitPlan = async (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault(); if (!planOrder) return; const fd = new FormData(e.currentTarget);
    setPlanActionError('');
    try {
      const result = await planningApi.confirmPlan({requestId: uuid(), orderId: planOrder.orderId, expectedOrderVersion: planOrder.version, manualPlannedRodTon: fd.get('manualPlannedRodTon'), rodStartDate: fd.get('rodStartDate'), wireStartDate: fd.get('wireStartDate'), reason: fd.get('reason'), operatorName: fd.get('operatorName')});
      const warnings = result.data.warnings.length ? ` ${result.data.warnings.join(' ')}` : '';
      setPlanOrder(null); setView('calendar');
      setRange({from: [String(fd.get('rodStartDate')), String(fd.get('wireStartDate') || fd.get('rodStartDate')), result.data.completionDate].sort()[0], to:result.data.completionDate});
      setNotice(`计划 ${result.data.planId} 已生效，共生成 ${result.data.taskIds.length} 项任务，预计 ${result.data.completionDate} 完成。${warnings}`); await load();
    } catch (x) { setPlanActionError(x instanceof Error ? x.message : '计划确认失败。'); }
  };
  async function submitPlanCancellation(e:FormEvent<HTMLFormElement>) {
    e.preventDefault();
    if(!planOrder || !openPlan || !cancelPlanRequestId || planActionBusy)return;
    const fields=Object.fromEntries(new FormData(e.currentTarget));
    setPlanActionBusy(true);setPlanActionError('');
    try {
      const {data}=await planningApi.cancelPlan(planOrder.orderId,{...fields,requestId:cancelPlanRequestId,planId:openPlan.planId,expectedOrderVersion:planOrder.version});
      setPlanOrder(null);setRefresh(n=>n+1);
      setNotice(`计划 ${data.planId} 已取消，释放未使用的预留和产能，订单可重新安排。`);
      await load();
    } catch(e) {setPlanActionError(e instanceof Error ? e.message : '取消计划失败。');}
    finally {setPlanActionBusy(false);}
  }
  function openOperation(type:string, order?:Order) {
    setOperationError(''); setOperation({type,order,requestId:uuid()});
  }
  const submitOperation = async (e:FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    if (!operation || operationBusy) return;
    const fields = Object.fromEntries(new FormData(e.currentTarget));
    setOperationBusy(true); setOperationError('');
    try {
      const payload = {...fields, requestId:operation.requestId};
      if (operation.type === 'DELIVERY' && operation.order) {
        const {data} = await planningApi.deliver(operation.order.orderId, {...payload, expectedVersion:operation.order.version});
        setNotice(`订单 ${operation.order.orderNo} 已一次性交付 ${data.quantityTon} 吨，库存已扣减。`);
      } else if (operation.type === 'ALLOCATE' && operation.order) {
        const {data} = await planningApi.allocateStock(operation.order.orderId,{...payload,expectedVersion:operation.order.version});
        setNotice(`已为订单 ${operation.order.orderNo} 分配 ${data.quantityTon} 吨，实物库存总量不变。`);
      } else {
        await planningApi.move({...payload, movementType:operation.type});
        setNotice('库存流水已登记，实物余额已更新。');
      }
      setOperation(null); setRefresh(x=>x+1); await load();
    } catch (e) { setOperationError(e instanceof Error ? e.message : '登记失败。'); }
    finally { setOperationBusy(false); }
  };

  const orderRows = filtered.map(o => {
    const planned = Number(o.plannedQuantityTon) > 0;
    const shortage = Number(o.shortageTon);
    const open = orderOpen(o);
    const canPlan = open && !o.unfinishedTasks && shortage > 0 && o.productionResult === 'PENDING';
    const hasPlan = open && o.productionResult === 'PENDING'
      && (o.unfinishedTasks || o.stockOnlyPlan);
    const balance = inventory.find(row => row.materialId === o.wireMaterialId);
    const hasStock = balance && Number(balance.physicalQuantityTon) >= Number(o.requiredQuantityTon)
      && Number(balance.availableQuantityTon) >= shortage;
    return <tr key={o.orderId}>
      <td><strong>{o.orderNo}</strong><small>{o.customerName}</small></td><td>{o.wireSpecification}</td>
      <td className="pl-quantity">{o.requiredQuantityTon}</td>
      <td className="pl-quantity">{o.preparedTon}</td>
      <td className={`pl-quantity ${open && shortage>0 ? 'pl-shortage' : ''}`}>{o.productionResult==='CANCELLED' ? '—' : o.shortageTon}</td>
      <td>{o.dueDate}</td>
      <td><div className="pl-statuses"><span>{planned ? `已排 ${o.plannedQuantityTon} t` : resultLabel(o.productionResult)}</span>
        <span>{resultLabel(o.deliveryResult)}{Number(o.deliveredTon)>0 ? ` · ${o.deliveredTon} 吨` : ''}</span></div></td>
      <td><div className="pl-row-actions">
        <button className="pl-plan-button" disabled={!canPlan && !hasPlan} onClick={() => setPlanOrder(o)}>{hasPlan ? '管理计划' : !canPlan ? '无需排产' : planned ? '确认补产' : '编制计划'}</button>
        <button className="pl-plan-button" onClick={() => setDetail(o)}>查看订单</button>
        {open && shortage>0 && <button className="pl-plan-button" disabled={Number(balance?.availableQuantityTon ?? 0)<=0} onClick={()=>openOperation('ALLOCATE',o)}>分配库存</button>}
        {open && <button className="pl-plan-button" disabled={o.unfinishedTasks || !hasStock} title={o.unfinishedTasks ? '请先完成关联生产任务' : hasStock ? '使用本单已备货和可用现货办理交付' : '本单备货与可用现货不足'}
          onClick={() => openOperation('DELIVERY',o)}>交付</button>}
      </div></td></tr>;
  });
  const inventoryRows = inventory.map(i => <tr key={i.materialId}><td><strong>{i.name}</strong><small>{i.code}</small></td><td>{materialLabel({...i, unit: 't', enabled: true} as Material)}</td><td>{i.physicalQuantityTon} t</td><td>{i.orderReservedTon} 吨</td><td>{(Number(i.reservedQuantityTon)-Number(i.orderReservedTon)).toFixed(3)} 吨</td><td><strong className={Number(i.availableQuantityTon) < 0 ? 'negative' : ''}>{i.availableQuantityTon} t</strong></td></tr>);
  const capacityRows = days.map(d => <tr key={`${d.workshopId}-${d.date}`}><td>{d.date}</td><td><strong>{d.workshopName}</strong></td><td>{d.normalCapacityTon} t</td><td>{d.overrideCapacityTon === null ? '—' : `${d.overrideCapacityTon} t`}</td><td>{d.plannedQuantityTon} t</td><td><strong className={Number(d.remainingCapacityTon) < 0 ? 'negative' : ''}>{d.remainingCapacityTon} t</strong></td></tr>);
  const taskRows = tasks.map(t => <tr key={t.taskId}><td><strong>{t.productionDate}</strong><small>当日第 {t.sequenceNo} 项</small></td><td>{t.workshopName}</td><td>{t.materialName} {t.specification}</td><td>{t.orderNumbers ? <><strong>{t.orderNumbers}</strong><small>{t.customerNames}</small></> : <small>{t.specification === 'Φ8' ? '通用铜杆' : '未关联订单'}</small>}</td><td>{t.plannedQualifiedTon} t</td><td><span className="pl-tag">{resultLabel(t.status)}</span><div><button type="button" className="pl-link" onClick={() => onOpenTask(t)}>查看生产任务</button></div></td></tr>);

  return <section className="pl-shell"><header className="pl-head"><div><span className="section-kicker">{item.label}</span><h2>{{orders: '订单管理', inventory: '物料与库存', capacity: '产能日历', calendar: '生效日计划'}[view]}</h2><p>订单需求、现货余额与两车间日能力使用同一套真实业务数据。</p></div><div className="pl-tabs" role="tablist">{([['orders','订单'],['inventory','库存'],['capacity','产能'],['calendar','日计划']] as [View,string][]).map(([id,label]) => <button key={id} className={view === id ? 'active' : ''} onClick={() => setView(id)} role="tab" aria-selected={view === id}>{label}</button>)}</div></header>
    {error && <div className="pl-alert error"><span>{error}</span><button onClick={() => {setError(''); void load();}}>重试</button></div>}{notice && <div className="pl-alert success"><span>{notice}</span><button onClick={() => setNotice('')}>知道了</button></div>}
    {busy ? <div className="pl-loading">正在读取订单与计划数据…</div> : view === 'orders' ? <>
      <div className="pl-summary">
        <Summary icon="clipboard" label="有效订单" value={active.length + ' 单'} pressed={activeOnly} onClick={()=>{setActiveOnly(!activeOnly);setSpec('');setKeyword('');setFocusedOrder('');}}/>
        <Summary icon="calendar" label="最近交期" value={upcoming?.dueDate || '暂无'} pressed={Boolean(focusedOrder)} onClick={upcoming ? ()=>{setFocusedOrder(focusedOrder ? '' : upcoming.orderId);setKeyword('');setSpec('');} : undefined}/>
        <Summary icon="inventory" label="产品规格" value={spec ? wire.find(m=>m.materialId===spec)?.specification || '已选' : wire.length + ' 种'} onClick={()=>{if(spec)setSpec('');else document.getElementById('pl-order-spec')?.focus();}}/>
      </div>
      <div className="pl-toolbar"><label className="pl-search"><Icon name="search" size={16}/><input aria-label="搜索订单" value={keyword} onChange={e=>{setKeyword(e.target.value);setFocusedOrder('');}} placeholder="搜索订单号、客户或规格"/></label>
        <label>产品规格 <select id="pl-order-spec" value={spec} onChange={e=>{setSpec(e.target.value);setFocusedOrder('');}}><option value="">全部规格</option>{wire.map(m=><option key={m.materialId} value={m.materialId}>{m.specification}</option>)}</select></label>
        <div className="pl-row-actions"><button type="button" className="pl-plan-button" onClick={()=>void load()}>刷新订单</button><button className="button" onClick={()=>setOrderModal(true)} disabled={!wire.length}>＋ 新建订单</button></div>
      </div><p className="pl-inventory-note">已备只统计本单尚未出库的成品预留；尚缺 = 需求 − 已备 − 已交付。公共可用库存不自动计入已备。</p><Table empty="当前筛选条件下没有订单。" heads={['订单号 / 客户','规格','需求数量（吨）','已备数量（吨）','尚缺数量（吨）','交期','生产 / 交付','操作']} rows={orderRows}/></>
      : view === 'inventory' ? <><div className="pl-toolbar"><div><strong>物料定义与库存余额</strong><p>公共可用 = 实物库存 − 订单预留 − 生产及其他预留。外购和其他入库默认进入公共库存。</p></div><div className="pl-row-actions">{['PURCHASE_RECEIPT','OTHER_RECEIPT','OTHER_ISSUE'].map(type=><button key={type} className="button" onClick={()=>openOperation(type)}>{movementLabels[type]}</button>)}<button className="button" onClick={()=>setMaterialModal(true)}>新增铜丝规格</button></div></div><Table empty="暂无物料。" heads={['物料','类型 / 规格','实物库存','订单预留','生产及其他预留','公共可用']} rows={inventoryRows}/><h3>最近 100 条库存流水</h3><Table heads={['业务日期','物料','类型','变动 / 吨','过账后 / 吨','登记成本 / 元','订单','经办 / 备注']} empty="暂无库存流水。" rows={movements.map(m=><tr key={m.movementId}><td>{m.businessDate}</td><td>{m.materialName}</td><td>{movementLabels[m.movementType] || m.movementType}</td><td>{m.quantityDeltaTon}</td><td>{m.physicalAfterTon}</td><td>{m.costAmountYuan ?? '—'}</td><td>{m.orderNo || '—'}</td><td>{m.operatorName}<small>{m.reason}</small></td></tr>)}/></>
      : view === 'capacity' ? <><div className="pl-summary">{capacities.map(c => <Summary key={c.workshopId} icon="factory" label={`${c.workshopName}普通产能`} value={`${c.maxDailyOutputTon} t/日`}/>)}</div><Table empty="尚未配置车间产能。" heads={['日期','车间','普通产能','特殊产能','已排产','剩余能力']} rows={capacityRows}/></>
      : <><div className="pl-note"><Icon name="calendar" size={21}/><div><strong>这里只展示已经确认生效的日计划</strong><p>任务确认后会同步出现在“生产记录”模块，实际投料和称重在生产记录中登记。</p></div></div><form className="pl-toolbar" key={range.from + range.to} onSubmit={e=>{e.preventDefault(); const f=new FormData(e.currentTarget); const from=String(f.get('from')); const to=String(f.get('to')); if (from > to) {setCalendarError('结束日期不能早于开始日期。'); return;} setRange({from,to});}}><label>开始日期 <input type="date" name="from" defaultValue={range.from} required/></label><label>结束日期 <input type="date" name="to" defaultValue={range.to} required/></label><div className="pl-row-actions"><button className="button" type="submit">查询日计划</button><button className="pl-link" type="button" onClick={()=>setRange({from:localDate(-30),to:localDate(60)})}>恢复默认范围</button></div></form>{calendarError && <p className="pl-alert error" role="alert">{calendarError}</p>}{calendarBusy ? <p>正在读取日计划…</p> : !calendarError && <Table empty="所选范围内没有已生效的生产任务。" heads={['日期 / 顺序','车间','产品规格','关联订单 / 客户','计划合格量','任务状态']} rows={taskRows}/>}</>}
    {orderModal && <Modal title="新建客户订单" onClose={() => setOrderModal(false)}><form className="pl-form" onSubmit={submitOrder}><Field label="订单编号" name="orderNo" required/><Field label="客户名称" name="customerName" required/><label>产品规格<select name="wireMaterialId" required defaultValue=""><option value="" disabled>请选择</option>{wire.map(m => <option key={m.materialId} value={m.materialId}>{m.specification} · {m.name}</option>)}</select></label><Field label="要求数量（吨）" name="requiredQuantityTon" type="number" step="0.001" min="0.001" required/><Field label="交付日期" name="dueDate" type="date" required/><Field label="人工计划用杆总需求（吨，可后补）" name="manualPlannedRodTon" type="number" step="0.001" min="0"/><Field label="合同金额（元）" required name="contractAmountYuan" type="number" step="0.01" min="0"/><label className="pl-check"><input type="checkbox" name="amountConfirmed"/> 金额已经人工确认</label><Field label="经办人" name="operatorName" required/><FormActions cancel={() => setOrderModal(false)} submit="保存订单"/></form></Modal>}
    {materialModal && <Modal title="新增成品铜丝规格" onClose={() => setMaterialModal(false)}><form className="pl-form" onSubmit={submitMaterial}><Field label="物料编码" name="code" placeholder="如 WIRE-PHI1.82" required/><Field label="物料名称" name="name" placeholder="如 Φ1.82 成品铜丝" required/><Field label="规格" name="specification" placeholder="如 Φ1.82" required/><Field label="经办人" name="operatorName" required/><p className="pl-form-note">新增规格只建立物料定义，不会自动生成期初库存。</p><FormActions cancel={() => setMaterialModal(false)} submit="保存规格"/></form></Modal>}
    {planOrder && <Modal title={`编制计划 · ${planOrder.orderNo}`} onClose={() => {if(!planActionBusy)setPlanOrder(null);}}>{cancelPlanRequestId && openPlan ? <form className="pl-form" onSubmit={submitPlanCancellation}>
      <p className="pl-form-note">确认取消计划 {openPlan.planId} 的 {openPlan.taskCount} 项任务？订单和实物库存不变，未领用预留与产能将释放。</p>
      <Field label="取消原因" name="reason" maxLength={1000} required/><Field label="经办人" name="operatorName" maxLength={100} required/>
      {planActionError && <p className="pl-form-note" role="alert">{planActionError}</p>}
      <div className="pl-form-actions"><button type="button" disabled={planActionBusy} onClick={()=>{setCancelPlanRequestId('');setPlanActionError('');}}>返回</button><button type="submit" className="pl-danger" disabled={planActionBusy}>{planActionBusy ? '正在取消…' : '确认取消生产计划'}</button></div>
    </form> : planLookup !== 'ready' || openPlan || planOrder.unfinishedTasks ? <div className="pl-form">
      <p className="pl-form-note">{planLookup === 'loading' ? '正在读取计划…' : planLookup === 'error' ? '计划读取失败，请关闭窗口后重试。' : openPlan ? '计划已生效。尚未登记投料、领料、开停机或产出的计划可以取消。' : '暂未找到可取消的生效计划。'}</p>
      <div className="pl-form-actions"><button type="button" onClick={()=>setPlanOrder(null)}>关闭</button>{openPlan && <button type="button" className="pl-danger" onClick={()=>{setCancelPlanRequestId(uuid());setPlanActionError('');}}>取消生产计划</button>}</div>
    </div> : <form className="pl-form" onSubmit={submitPlan}><div className="pl-plan-order"><strong>{planOrder.customerName}</strong><span>{planOrder.wireSpecification} · {planOrder.requiredQuantityTon} t · 交期 {planOrder.dueDate}</span></div>{!isRodOrder(planOrder) && <Field label="人工确认本次加工用杆总需求（吨）" name="manualPlannedRodTon" type="number" step="0.001" min="0.001" defaultValue={Number(planOrder.plannedQuantityTon) > 0 ? undefined : planOrder.manualPlannedRodTon || undefined} required/>}<Field label="车间1开始日期" name="rodStartDate" type="date" min={localDate()} defaultValue={localDate()} required/>{!isRodOrder(planOrder) && <Field label="车间2开始日期" name="wireStartDate" type="date" min={localDate()} defaultValue={localDate(1)} required/>}<Field label="排产原因" name="reason" defaultValue={Number(planOrder.plannedQuantityTon) > 0 ? "实际合格量不足，人工确认补产" : "订单首次排产"} required/><Field label="经办人" name="operatorName" required/>{planActionError && <p className="pl-form-note" role="alert">{planActionError}</p>}<p className="pl-form-note">{isRodOrder(planOrder) ? '先锁定可用铜杆现货，短缺部分排入车间一，不经过车间二。' : '拉丝按日接续：可先用现货铜杆，车间一计划产出的铜杆从次日起可供车间二使用。每天按可用铜杆和剩余产能排产，预计超期会提示。'}</p><FormActions cancel={() => setPlanOrder(null)} submit="确认生成正式计划"/></form>}</Modal>}
    {detail && <Modal wide title={`订单 ${detail.orderNo}`} onClose={() => setDetail(null)}><dl className="pl-detail"><div><dt>客户</dt><dd>{detail.customerName}</dd></div><div><dt>产品规格</dt><dd>{detail.wireSpecification}</dd></div><div><dt>需求数量</dt><dd>{detail.requiredQuantityTon} t</dd></div><div><dt>已备数量</dt><dd>{detail.preparedTon} 吨</dd></div><div><dt>尚缺数量</dt><dd>{detail.productionResult==='CANCELLED' ? '不适用' : detail.shortageTon + ' 吨'}</dd></div><div><dt>已交付数量</dt><dd>{detail.deliveredTon} 吨</dd></div><div><dt>交付日期</dt><dd>{detail.dueDate}</dd></div><div><dt>人工计划用杆总需求</dt><dd>{detail.manualPlannedRodTon ? `${detail.manualPlannedRodTon} t` : '待补充'}</dd></div><div><dt>合同金额</dt><dd>{detail.contractAmountYuan ? `¥ ${detail.contractAmountYuan}` : '待补充'}</dd></div><div><dt>生产结果</dt><dd>{resultLabel(detail.productionResult)}</dd></div><div><dt>交付结果</dt><dd>{resultLabel(detail.deliveryResult)}</dd></div></dl><OrderProductionProgress key={detail.orderId} orderId={detail.orderId}/>
      <section className="pl-order-section"><h4>关联日计划</h4>
        <p>{range.from} 至 {range.to}</p>
        {calendarBusy ? <p>正在读取日计划…</p> : calendarError ? <p role="alert">{calendarError}</p> :
          <Table heads={['计划日期','车间','产品','任务计划量']} empty="此区间暂无关联日计划。"
            rows={tasks.filter(task => task.orderNumbers?.split('、').includes(detail.orderNo)).map(task =>
              <tr key={task.taskId}><td>{task.productionDate}</td><td>{task.workshopName}</td><td>{task.materialName}</td><td>{task.plannedQualifiedTon} 吨</td></tr>)}/>}
      </section><p className="pl-order-section pl-inventory-note">订单成本请在「生产与能源统计 → 订单盈亏」查看。</p></Modal>}
    {operation && <Modal title={operation.type === 'DELIVERY' ? '确认一次性交付' : operation.type === 'ALLOCATE' ? '分配公共库存' : movementLabels[operation.type]} onClose={()=>{if(!operationBusy)setOperation(null);}}>
      <form className="pl-form" onSubmit={submitOperation}>
        {operation.order ? <p className="pl-form-note">{operation.order.orderNo} · {operation.order.wireSpecification} · {operation.order.requiredQuantityTon} 吨。{operation.type === 'ALLOCATE' ? '将同规格公共库存转为本单预留，不扣减实物库存。' : '确认后会使用本单已备货和所需公共现货，并扣减实物库存。'}</p> :
          <><label>物料<select name="materialId" required defaultValue=""><option value="" disabled>请选择</option>{materials.filter(m=>m.enabled).map(m=><option key={m.materialId} value={m.materialId}>{m.name} · {m.specification}</option>)}</select></label>
          <Field label="实际重量（吨）" name="quantityTon" type="number" step="0.001" min="0.001" required/>
          {operation.type !== 'OTHER_ISSUE' && <Field label="本笔成本（元，未知可留空）" name="costAmountYuan" type="number" step="0.01" min="0"/>}</>}
        {operation.type==='ALLOCATE' && operation.order && <>
          <Field label="分配重量（吨）" name="quantityTon" type="number" min="0.001" step="0.001" max={Math.min(Number(operation.order.shortageTon), Number(inventory.find(b=>b.materialId===operation.order?.wireMaterialId)?.availableQuantityTon ?? 0))} required/>
          <p className="pl-form-note">本单尚缺 {operation.order.shortageTon} 吨；同规格公共可用 {inventory.find(b=>b.materialId===operation.order?.wireMaterialId)?.availableQuantityTon ?? '0.000'} 吨。</p>
        </>}
        {operation.type!=='ALLOCATE' && <Field label="业务日期" name="businessDate" type="date" defaultValue={localDate()} max={localDate()} required/>}
        <Field label="经办人" name="operatorName" maxLength={100} required/>
        {operation.type!=='ALLOCATE' && <Field label="原因 / 单据依据" name="reason" maxLength={1000} required/>}
        {operationError && <p className="pl-form-note" role="alert">{operationError}</p>}
        <div className="pl-form-actions"><button type="button" disabled={operationBusy} onClick={()=>setOperation(null)}>取消</button><button className="button" type="submit" disabled={operationBusy}>{operationBusy ? '处理中…' : '确认'}</button></div>
      </form></Modal>}
  </section>;
}

function Summary({icon,label,value,onClick,pressed}: {icon:IconName; label:string; value:string; onClick?:()=>void; pressed?:boolean}) {
  const content=<><span><Icon name={icon} size={19}/></span><div><small>{label}</small><strong>{value}</strong></div></>;
  return onClick ? <button type="button" className="pl-summary-card" onClick={onClick} aria-pressed={pressed}>{content}</button> : <div className="pl-summary-card">{content}</div>;
}
function Table({heads, rows, empty}: {heads: string[]; rows: ReactNode[]; empty: string}) { return <div className="pl-table-wrap"><table className="pl-table"><thead><tr>{heads.map(h => <th key={h}>{h}</th>)}</tr></thead><tbody>{rows.length ? rows : <tr><td className="pl-empty" colSpan={heads.length}>{empty}</td></tr>}</tbody></table></div>; }
function Modal({title, onClose, children, wide}: {title: string; onClose: () => void; children: ReactNode; wide?: boolean}) { return <div className="pl-modal-backdrop" onMouseDown={e => {if (e.currentTarget === e.target) onClose();}}><section className={wide ? "pl-modal pl-modal-wide" : "pl-modal"} role="dialog" aria-modal="true"><header><h3>{title}</h3><button onClick={onClose} aria-label="关闭">×</button></header>{children}</section></div>; }
function Field({label, name, ...props}: {label: string; name: string; [key: string]: unknown}) { return <label>{label}<input name={name} {...props}/></label>; }
function FormActions({cancel, submit}: {cancel: () => void; submit: string}) { return <div className="pl-form-actions"><button type="button" onClick={cancel}>取消</button><button className="button" type="submit">{submit}</button></div>; }
