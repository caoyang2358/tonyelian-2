import {useCallback, useState, type ReactNode} from 'react';
import {useResource} from '../../lib/useResource';
import {
  RECORD_TYPES, RECORD_TYPE_LABELS, fetchDayStatus, fetchRecordDetail, fetchRecords,
  fetchTasks, newRequestId, postProduction, type TaskSummary,
  type RecordDetailPayload, type TimelineItem,
} from '../../lib/productionApi';
import {SaveFeedback, errorFeedback, workshopName} from './shared';
import {MATERIAL_LABELS} from './TasksTab';

const today = () => new Date().toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});

/** 默认区间起点：最近 30 天，避免没登记的日期一打开就是空表。 */
const defaultFrom = () => {
  const date = new Date();
  date.setDate(date.getDate() - 29);
  return date.toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});
};

export function RecordsTab() {
  const [actualFrom, setActualFrom] = useState(defaultFrom);
  const [actualTo, setActualTo] = useState(today);
  const [workshopId, setWorkshopId] = useState('');
  const [recordType, setRecordType] = useState('');
  const [source, setSource] = useState('');
  const [expanded, setExpanded] = useState<string | null>(null);
  const [dayCheckOpen, setDayCheckOpen] = useState(false);
  const [page, setPage] = useState(1);

  const load = useCallback((signal: AbortSignal) => fetchRecords({
    actualFrom, actualTo, workshopId: workshopId || undefined,
    recordType: recordType || undefined, source: source || undefined, page,
  }, signal), [actualFrom, actualTo, workshopId, recordType, source, page]);
  const records = useResource(load);

  // 开工停工记录不单独占一行：同一任务、同一实际日已有产出记录时，挂到那行下面当小字。
  const items = records.data?.items ?? [];
  const execByTaskDay = new Map<string, TimelineItem[]>();
  for (const item of items) {
    if (item.recordType !== 'EXECUTION' || !item.taskId) continue;
    const key = `${item.taskId}|${item.actualDate}`;
    execByTaskDay.set(key, [...(execByTaskDay.get(key) ?? []), item]);
  }
  const hasOutputOnSameDay = (item: TimelineItem) => items.some(other =>
    other.recordType !== 'EXECUTION' && other.taskId === item.taskId
    && other.actualDate === item.actualDate);
  const toggle = (key: string) => setExpanded(expanded === key ? null : key);
  const timelineRows: ReactNode[] = [];
  const attached = new Set<string>(); // 同一任务同一天只挂一次，避免多次称重时重复出现
  for (const item of items) {
    const key = `${item.recordType}-${item.recordId}`;
    if (item.recordType === 'EXECUTION' && item.taskId && hasOutputOnSameDay(item)) {
      continue; // 由产出记录行的“类型”格小字展示
    }
    let executions: TimelineItem[] = [];
    if (item.recordType !== 'EXECUTION' && item.taskId) {
      const taskDay = `${item.taskId}|${item.actualDate}`;
      if (!attached.has(taskDay)) {
        const subs = execByTaskDay.get(taskDay) ?? [];
        if (subs.length) {
          attached.add(taskDay);
          executions = subs;
        }
      }
    }
    timelineRows.push(<TimelineRow key={key} item={item} executions={executions}
      expandedKey={expanded} onExecutionToggle={toggle}
      expanded={expanded === key} onToggle={() => toggle(key)}
      onReload={() => {setExpanded(null); records.reload();}}/>);
  }

  return <>
    <section className="panel" aria-label="实际记录查询">
      <div className="panel-heading"><div>
        <h2>实际记录<small className="panel-count">{records.data?.total ?? 0} 条</small></h2>
      </div>
        <div style={{display: 'flex', gap: 8}}>
          <button type="button" className="button" onClick={() => {
            setDayCheckOpen(value => !value);
          }}>核对当日记录</button>
        </div>
      </div>
      <div className="filters" onChange={() => {setPage(1); setExpanded(null);}} style={{paddingBottom: 16}}>
        <label className="select-field">实际日期从
          <input type="date" value={actualFrom} onChange={event => setActualFrom(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field">至
          <input type="date" value={actualTo} onChange={event => setActualTo(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field">车间
          <select value={workshopId} onChange={event => setWorkshopId(event.target.value)}>
            <option value="">全部车间</option>
            <option value="1">车间1 · 铜杆</option>
            <option value="2">车间2 · 铜丝</option>
          </select>
        </label>
        <label className="select-field">类型
          <select value={recordType} onChange={event => setRecordType(event.target.value)}>
            <option value="">全部类型</option>
            {RECORD_TYPES.map(value => <option key={value} value={value}>{RECORD_TYPE_LABELS[value]}</option>)}
          </select>
        </label>
        <label className="select-field">来源
          <select value={source} onChange={event => setSource(event.target.value)}>
            <option value="">全部来源</option>
            <option value="PLANNED">计划内</option>
            <option value="UNPLANNED">计划外</option>
          </select>
        </label>
      </div>
      <div className="table-region"><table>
        <thead><tr>
          <th>类型</th><th>实际日</th><th>录入时间</th><th>车间</th><th>数量</th>
          <th>来源</th><th>经办人</th>
        </tr></thead>
        <tbody>
          {records.loading && <tr><td colSpan={7}>读取中…</td></tr>}
          {records.error && <tr><td colSpan={7}>{records.error}</td></tr>}
          {!records.loading && !records.error && timelineRows}
          {!records.loading && !records.error && !items.length &&
            <tr><td colSpan={7}>所选条件下暂无实际记录。</td></tr>}
        </tbody>
      </table></div>
      <RecordPages page={page} total={records.data?.total ?? 0} loading={records.loading}
        onChange={next => {setPage(next); setExpanded(null);}}/>
    </section>
    {dayCheckOpen && <DayCheckPanel onChanged={() => {setExpanded(null); records.reload();}} onClose={() => setDayCheckOpen(false)}
      workshopId={workshopId} initialDate={actualTo}/>}
  </>;
}

function RecordPages({page, total, loading, onChange}: {
  page: number; total: number; loading: boolean; onChange: (page: number) => void;
}) {
  const pages = Math.ceil(total / 20);
  if (pages <= 1 && page === 1) return null;
  return <nav className="ops-form-actions" aria-label="记录翻页">
    <button className="button" disabled={page === 1 || loading} onClick={() => onChange(page - 1)}>上一页</button>
    <span>第 {page} 页，共 {Math.max(1, pages)} 页</span>
    <button className="button" disabled={page >= pages || loading} onClick={() => onChange(page + 1)}>下一页</button>
  </nav>;
}

function OutputPostingStatus({item}: {item: TimelineItem}) {
  if (item.recordType !== 'ROD_OUTPUT' && item.recordType !== 'WIRE_OUTPUT') return null;
  if (item.voidedAt || item.reviewState === 'VOID') return <span className="ops-tag ops-tag-red">已作废</span>;
  if (item.reviewState === 'CONFIRMED') return <span className="ops-tag ops-tag-blue">已核对入库</span>;
  if (item.reviewState === 'PENDING' || item.pendingReview) return <span className="ops-tag ops-tag-amber">待入库</span>;
  return <span className="ops-tag">入库状态待核实</span>;
}

/** 开工停工小字文本。 */
function executionText(execution: TimelineItem): string {
  const start = execution.startedAt?.slice(11, 16);
  const stop = execution.stoppedAt?.slice(11, 16);
  return start && stop ? `开工 ${start} → 停工 ${stop}`
    : start ? `开工 ${start} · 未停工`
      : stop ? `任务结束 ${stop}` : '未填时间';
}

function TimelineRow({item, executions = [], expandedKey, onExecutionToggle, expanded, onToggle, onReload}:
  {item: TimelineItem; executions?: TimelineItem[]; expandedKey?: string | null;
   onExecutionToggle?: (key: string) => void; expanded: boolean; onToggle: () => void;
   onReload?: () => void}) {
  const quantity: ReactNode = item.recordType === 'EXECUTION' ? <span className="missing-value">—</span>
    : item.recordType === 'ROD_HANDOVER'
      ? `${item.sentQuantityTon ?? '—'} 吨（实收 ${item.receivedQuantityTon ?? '待接收'}）`
      : item.recordType === 'NO_OUTPUT' ? '0.000 吨（明确零）'
        : `${item.quantityTon ?? '—'} 吨`;
  return <>
    <tr onClick={onToggle} style={{cursor: 'pointer'}} className={expanded ? 'ops-selected' : ''}>
      <td>{RECORD_TYPE_LABELS[item.recordType]}
        {executions.map(execution => <div key={execution.recordId}
          onClick={event => {event.stopPropagation();
            onExecutionToggle?.(`${execution.recordType}-${execution.recordId}`);}}
          style={{fontSize: 10, color: '#a0aa95', marginTop: 4, cursor: 'pointer',
            fontVariantNumeric: 'tabular-nums'}}>{executionText(execution)}</div>)}
      </td>
      <td>{item.actualDate}</td>
      <td>{item.recordedAt?.replace('T', ' ').slice(0, 16) ?? '—'}</td>
      <td>{workshopName(item.workshopId)}</td>
      <td>{item.voidedAt ? <span className="ops-tag ops-tag-red">已作废</span>
        : <>{quantity} <OutputPostingStatus item={item}/></>}</td>
      <td>{item.recordType === 'NO_OUTPUT'
        ? <span style={{color: '#9aa294'}}>—</span>
        : <span className={`ops-tag ${item.source === 'UNPLANNED' ? 'ops-tag-amber' : 'ops-tag-blue'}`}>
          {item.source === 'UNPLANNED' ? '计划外' : '计划内'}</span>}</td>
      <td>{item.operatorName}</td>
    </tr>
    {expanded && <tr><td colSpan={7} style={{height: 'auto'}}>
      <RecordDetailInline recordType={item.recordType} recordId={item.recordId} onReload={onReload}/>
    </td></tr>}
    {executions.filter(execution => expandedKey === `${execution.recordType}-${execution.recordId}`)
      .map(execution => <tr key={`detail-${execution.recordId}`}><td colSpan={7} style={{height: 'auto'}}>
        <RecordDetailInline recordType={execution.recordType} recordId={execution.recordId}
          onReload={onReload}/>
      </td></tr>)}
  </>;
}

/** 记录详情字段的中文展示名。 */
const DETAIL_FIELD_LABELS: Record<string, string> = {
  actualDate: '发生日期', inputQuantityTon: '投料数量（吨）', actualQuantityTon: '投料数量（吨）',
  qualifiedQuantityTon: '合格产量（吨）',
  sentQuantityTon: '交出重量（吨）', receivedQuantityTon: '实收重量（吨）',
  sentAt: '交出时间', receivedAt: '接收时间', operatorName: '经办人',
  taskId: '任务编号', orderId: '订单编号', notes: '备注', reason: '原因',
  materialAmountYuan: '材料金额（元）', startedAt: '开工时间', stoppedAt: '停工时间',
  handoverState: '交接状态', errorRate: '误差率', confirmedBy: '确认人',
  workshopId: '车间', materialId: '产品', source: '来源', releaseReason: '放行原因',
};

/** 交接状态的中文展示名。 */
const HANDOVER_STATE_LABELS: Record<string, string> = {
  PENDING_RECEIPT: '待对方接收', CONFIRMED: '已确认接收', RELEASED: '超差放行',
};

/** 详情字段值的中文化（车间、产品等存的是编号）。 */
function detailValue(key: string, value: unknown): string {
  if (key === 'workshopId') return workshopName(String(value));
  if (key === 'materialId') {
    return MATERIAL_LABELS[String(value)] ?? String(value);
  }
  return String(value);
}

function RecordDetailInline({recordType, recordId, onReload}:
  {recordType: string; recordId: string; onReload?: () => void}) {
  const load = useCallback((signal: AbortSignal) => fetchRecordDetail(recordType, recordId, signal),
    [recordType, recordId]);
  const detail = useResource(load);
  if (detail.loading) return <p>读取中…</p>;
  if (detail.error || !detail.data) {
    // 记录被删/作废后列表还是旧的，点开就会 404；这种情况提示刷新，而不是甩一句"不存在"。
    const message = detail.error ?? '';
    if (message && !message.includes('不存在')) return <p>{message}</p>;
    return <p style={{padding: '6px 4px 10px', margin: 0}}>
      该记录已不存在，可能刚被删除或作废，列表已不是最新。
      {onReload && <button type="button" className="button"
        style={{marginLeft: 8, height: 26, padding: '0 10px', fontSize: 11}}
        onClick={onReload}>刷新列表</button>}
    </p>;
  }
  const data = detail.data;
  return <div style={{padding: '6px 4px 10px'}}>
    <dl className="ops-detail" style={{gridTemplateColumns: 'repeat(3, minmax(0,1fr))'}}>
      {Object.entries(data.current ?? {})
        .filter(([key, value]) => value != null && value !== '' && key !== 'recordId' && key !== 'requestId')
        .slice(0, 12)
        .map(([key, value]) => <div key={key}><dt>{DETAIL_FIELD_LABELS[key] ?? key}</dt>
          <dd>{detailValue(key, value)}</dd></div>)}
    </dl>
    {data.allocations?.length ? <p style={{fontSize: 11, color: '#5c6b57', margin: '4px 0'}}>
      订单归属：{data.allocations.map(a => `${a.orderNo} ${a.quantityTon} 吨`).join('、')}
    </p> : null}
    {data.rejectedMovement && <p style={{fontSize: 11, color: '#5c6b57', margin: '4px 0'}}>
      不合格回库：流水 <b>#{data.rejectedMovement.movementId}</b> ·
      {' '}{MATERIAL_LABELS[data.rejectedMovement.materialId ?? ''] ?? '原料'}
      {' '}{Number(data.rejectedMovement.quantityDeltaTon) > 0 ? '+' : ''}
      {data.rejectedMovement.quantityDeltaTon} 吨
      {data.current?.workshopId != null ? ` · ${workshopName(String(data.current.workshopId))}` : ''}
      {' · '}{data.rejectedMovement.businessDate}
    </p>}
    {data.movement && <p style={{fontSize: 11, color: '#5c6b57', margin: '4px 0'}}>
      成品入库：流水 <b>#{data.movement.movementId}</b> ·
      {' '}{MATERIAL_LABELS[data.movement.materialId ?? ''] ?? '成品'}
      {' '}{Number(data.movement.quantityDeltaTon) > 0 ? '+' : ''}
      {data.movement.quantityDeltaTon} 吨 · {data.movement.businessDate}
    </p>}
    {data.handoverState && <p style={{fontSize: 11, color: '#5c6b57', margin: '4px 0'}}>
      交接状态：{HANDOVER_STATE_LABELS[data.handoverState] ?? data.handoverState}
      {data.errorRate ? ` · 误差率 ${(Number(data.errorRate) * 100).toFixed(2)}%` : ''}
    </p>}
    <p style={{fontSize: 10, color: '#9aa294', margin: '8px 0 0'}}>
      更正历史 {data.corrections.length} 条
      {data.corrections.length > 0 && <>　最近：{data.corrections[0].operatorName} ·
        {data.corrections[0].reason ?? '（无原因记录）'}</>}
    </p>
    <HandoverReceiveInline recordId={recordId} version={data.version}
      pending={recordType === 'ROD_HANDOVER' && (data as RecordDetailPayload).handoverState === 'PENDING_RECEIPT'}/>
    {recordType === 'PLATE_INPUT'
      && data.missingItems.some(text => text.includes('材料金额'))
      && <PlateAmountInline recordId={recordId} version={data.version}/>}
  </div>;
}

/** 投料记录缺材料金额时的补登表单（仅金额更正，不影响库存数量）。 */
function PlateAmountInline({recordId, version}: {recordId: string; version: number}) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<SaveFeedback | null>(null);
  return <form className="ops-form" style={{paddingTop: 10}} onSubmit={async event => {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const amount = String(data.get('materialAmountYuan') ?? '').trim();
    const reason = String(data.get('reason') ?? '').trim();
    const operator = String(data.get('operatorName') ?? '').trim();
    if (!amount || !reason) {
      setMessage({ok: false, message: '请填写金额与原因。'});
      return;
    }
    setBusy(true); setMessage(null);
    try {
      await postProduction(`/api/v1/production/plate-inputs/${recordId}/corrections`, {
        requestId: newRequestId(), operatorName: operator || '系统管理员',
        expectedVersion: version, materialAmountYuan: amount, reason,
      });
      setMessage({ok: true, message: '材料金额已补登，成本核算不再缺项。'});
    } catch (error) {
      setMessage(errorFeedback(error));
    } finally {
      setBusy(false);
    }
  }}>
    <div className="ops-form-row">
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>材料金额（元）</span>
        <input name="materialAmountYuan" placeholder="如 28350.00"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>原因</span>
        <input name="reason" defaultValue="补登材料金额"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px', minWidth: 160}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>经办人</span>
        <input name="operatorName" placeholder="默认系统管理员"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
    </div>
    <div className="ops-form-actions">
      <button type="submit" className="button button-primary" disabled={busy}>
        {busy ? '提交中…' : '补登金额'}</button>
      {message && <SaveFeedback feedback={message}/>}
    </div>
  </form>;
}

/** 待接收交接的补录接收入口（S2-R11）。 */
function HandoverReceiveInline({recordId, version, pending}: {
  recordId: string; version: number; pending: boolean;
}) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  if (!pending) return null;
  return <form className="ops-form" style={{paddingTop: 10}} onSubmit={async event => {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    setBusy(true); setMessage(null);
    const reason = String(data.get('reason') ?? '').trim() || '补录接收过磅记录';
    try {
      await postProduction(`/api/v1/production/rod-handovers/${recordId}/corrections`, {
        requestId: newRequestId(), operatorName: String(data.get('operatorName') || '系统管理员'),
        expectedVersion: version,
        receivedQuantityTon: String(data.get('receivedQuantityTon') ?? ''),
        receivedAt: `${data.get('receivedAt')}:00+08:00`,
        reason,
        // 补录实收也可能超差 5%：原因即放行依据，一并提交。
        releaseReason: reason,
        releaseConfirmed: true,
      });
      setMessage('接收已补录。');
    } catch (error) {
      setMessage(error instanceof Error ? error.message : '补录失败。');
    } finally {
      setBusy(false);
    }
  }}>
    <div className="ops-form-row">
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>实收重量（吨）</span>
        <input name="receivedQuantityTon" required
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>接收时间</span>
        <input name="receivedAt" type="datetime-local" required
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>经办人</span>
        <input name="operatorName" defaultValue="系统管理员"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>原因（误差超 5% 时必填）</span>
        <input name="reason" placeholder="如补录过磅记录"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px', minWidth: 200}}/>
      </label>
    </div>
    <div className="ops-form-actions">
      <button type="submit" className="button button-primary" disabled={busy}>
        {busy ? '提交中…' : '补录接收'}</button>
      {message && <small style={{color: '#5c6b57'}}>{message}</small>}
    </div>
  </form>;
}

/**
 * 当日录全核对（S2-R18/R19）。车间取上方筛选；核对日期由面板自己维护，
 * 回看历史日不会把上方记录列表的查询区间改成倒置。
 */
function DayCheckPanel({onClose, workshopId, initialDate, onChanged}:
  {onClose: () => void; workshopId: string; initialDate: string; onChanged: () => void}) {
  const [actualDate, setActualDate] = useState(initialDate);
  // 上方筛选“全部车间”时两个车间各核一次，避免漏掉一边。
  const workshops = workshopId ? [workshopId] : ['1', '2'];
  return <section className="panel" aria-label="核对当日记录">
    <div className="panel-heading"><div>
      <h2>核对当日记录<small className="panel-count">
        {workshopId ? workshopName(workshopId) : '全部车间'} · {actualDate}</small></h2>
    </div>
      <div style={{display: 'flex', gap: 8, alignItems: 'center'}}>
        <label className="select-field">核对日期
          <input type="date" value={actualDate} max={today()}
            onChange={event => setActualDate(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <button type="button" className="button" disabled={actualDate === today()}
          onClick={() => setActualDate(today())}>今天</button>
        <button type="button" className="button" onClick={onClose}>收起</button>
      </div>
    </div>
    {workshops.map(id => <DayCheckBlock key={`${id}-${actualDate}`} workshopId={id}
      actualDate={actualDate} onChanged={onChanged}/>)}
  </section>;
}

/** 一个车间的当日核对：指标 + 当天记录清单 + 补称重 + 确认。 */
function DayCheckBlock({workshopId, actualDate, onChanged}: {workshopId: string; actualDate: string; onChanged: () => void}) {
  const load = useCallback((signal: AbortSignal) => fetchDayStatus(workshopId, actualDate, signal),
    [workshopId, actualDate]);
  const status = useResource(load);
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<SaveFeedback | null>(null);
  const [historyOpen, setHistoryOpen] = useState(false);
  const data = status.data;
  const reviewHistory = data?.reviewHistory ?? [];

  // 当天该车间已登记的记录清单，让人看到系统收到了什么。
  const [recordPage, setRecordPage] = useState(1);
  const dayRecords = useResource(useCallback(
    (signal: AbortSignal) => fetchRecords(
      {actualFrom: actualDate, actualTo: actualDate, workshopId, page: recordPage}, signal),
    [actualDate, workshopId, recordPage]));

  const confirm = useCallback(async () => {
    if (!data) return;
    setBusy(true); setFeedback(null);
    try {
      await postProduction(
        `/api/v1/production/workshops/${workshopId}/days/${actualDate}/record-completions`,
        {requestId: newRequestId(), operatorName: '系统管理员',
          expectedVersion: data.version, expectedSourceRevision: data.sourceRevision});
      setFeedback({ok: true,
        message: '已确认核对完成，产量已入库。'});
      status.reload(); dayRecords.reload(); onChanged();
    } catch (error) {
      setFeedback({ok: false,
        message: error instanceof Error ? error.message : '确认失败。'});
    } finally {
      setBusy(false);
    }
  }, [data, workshopId, actualDate, status, dayRecords, onChanged]);

  return <div style={{borderTop: '1px solid #eef1e9'}}>
    <p style={{padding: '10px 23px 0', margin: 0, fontSize: 12, color: '#354c39'}}>
      <strong>{workshopName(workshopId)}</strong></p>
    {status.loading && <p style={{padding: '0 23px 20px'}}>读取中…</p>}
    {status.error && <p style={{padding: '0 23px 20px'}}>{status.error}</p>}
    {data && <>
      <div className="ops-detail" style={{display: 'grid',
        gridTemplateColumns: 'repeat(6, minmax(0,1fr))', gap: '12px 26px', padding: '4px 23px 0'}}>
        <div><dt>已核对入库</dt><dd><strong>{data.knownQualifiedQuantityTon ?? '0.000'} 吨</strong></dd></div>
        <div><dt>待核对</dt><dd><strong style={{color: data.hasPendingReview ? '#8a6a1f' : undefined}}>
          {data.pendingQualifiedQuantityTon ?? '0.000'} 吨</strong></dd></div>
        <div><dt>不合格回库</dt><dd><strong>{data.rejectedQuantityTon ?? '0.000'} 吨</strong>
          {Number(data.expectedRejectedQuantityTon ?? 0) > 0 && <div style={{fontSize: 11, color: '#8a6a1f'}}>
            待核对预计 {data.expectedRejectedQuantityTon} 吨</div>}</dd></div>
        <div><dt>当日记录条数</dt><dd><strong>
          {dayRecords.data?.total ?? '—'}
        </strong></dd></div>
        <div><dt>核对结果</dt><dd>{data.recordsComplete
          ? <span className="ops-tag ops-tag-green">已核对并入库</span>
          : <span className="ops-tag ops-tag-amber">尚未核对</span>}</dd></div>
        <div><dt>确认人</dt><dd>{data.confirmedBy
          ? `${data.confirmedBy} · ${data.confirmedAt?.replace('T', ' ').slice(0, 16) ?? ''}`
          : '尚未确认'}</dd></div>
      </div>
      {reviewHistory.length > 0 && <div style={{padding: '8px 23px 0'}}>
        <button type="button" className="link-button"
          onClick={() => setHistoryOpen(value => !value)}>
          核对历史 {reviewHistory.length} 次{historyOpen ? '（收起）' : '（展开）'}
        </button>
        {historyOpen && <ul style={{margin: '4px 0 0', paddingLeft: 18, fontSize: 11,
          color: '#5c6b57', lineHeight: 1.7}}>
          {reviewHistory.map(log => <li key={log.sequenceNo}>
            <strong style={{color: '#354c39'}}>第 {log.sequenceNo} 次</strong>
            {' · '}{log.reviewedAt?.replace('T', ' ').slice(0, 16) ?? '—'}
            {' · '}{log.reviewedBy ?? '—'}
            {'：核定 '}{log.qualifiedQuantityTon ?? '0.000'} 吨
            {log.sequenceNo === 1
              ? '（首次核定）'
              : `（相比上次 ${Number(log.changedQuantityTon ?? 0) >= 0 ? '+' : ''}${
                log.changedQuantityTon ?? '0.000'} 吨）`}
            {log.reviewedOutputs > 0 ? ` · 入账 ${log.reviewedOutputs} 条` : ''}
            {Number(log.rejectedQuantityTon ?? 0) > 0
              ? ` · 不合格回库 ${log.rejectedQuantityTon} 吨` : ''}
          </li>)}
        </ul>}
      </div>}
      {(data.inventory ?? []).length > 0 && <p style={{padding: '4px 23px 0', margin: 0,
        fontSize: 11, color: '#5c6b57'}}>
        产出库存：{(data.inventory ?? [])
          .map(item => `${item.materialName} ${item.physicalTon ?? '—'} 吨`).join(' · ')}</p>}
      {dayRecords.loading && <p style={{padding: '10px 23px 0', fontSize: 11, color: '#5c6b57'}}>
        正在读取当天记录…</p>}
      {dayRecords.error && <p role="alert">{dayRecords.error} <button className="button" onClick={dayRecords.reload}>重试</button></p>}
      {!dayRecords.loading && !dayRecords.error && dayRecords.data && <div style={{padding: '10px 23px 0'}}>
        <p style={{fontSize: 12, color: '#354c39', margin: '0 0 6px'}}>
          <strong>当天已登记 {dayRecords.data.total} 条记录</strong></p>
        {dayRecords.data.items.length > 0 && <ul style={{margin: 0, paddingLeft: 18, fontSize: 11}}>
          {dayRecords.data.items.map(item =>
            <DayRecordItem key={`${item.recordType}-${item.recordId}`} item={item}
              onChanged={() => {status.reload(); dayRecords.reload(); onChanged();}}/>)}
        </ul>}
        <RecordPages page={recordPage} total={dayRecords.data.total} loading={dayRecords.loading} onChange={setRecordPage}/>
      </div>}
      <DayWeighInline workshopId={workshopId} actualDate={actualDate}
        onDone={() => {status.reload(); dayRecords.reload(); onChanged();}}/>
      {data.blockingItems.length > 0 && <div style={{padding: '10px 23px 4px'}}>
        {data.blockingItems.map(item =>
          <p key={item.code} style={{fontSize: 11, color: '#a04a34', margin: '4px 0'}}>
            ⚠ {item.message}</p>)}
      </div>}
      {data.blockingItems.some(item => item.code === 'ZERO_CONFIRMATION_MISSING')
        && <DayNoOutputInline workshopId={workshopId} actualDate={actualDate}
          onDone={() => {status.reload(); dayRecords.reload(); onChanged();}}/>}
      {data.missingItems.length > 0 && <div style={{padding: '4px 23px'}}>
        {data.missingItems.map(item =>
          <p key={item.code} style={{fontSize: 11, color: '#8a6a1f', margin: '4px 0'}}>
            {item.message}</p>)}
      </div>}
      <div className="ops-form" style={{paddingTop: 10}}>
        <div className="ops-form-actions">
          <button type="button" className="button button-primary" disabled={busy
            || data.blockingItems.length > 0 || data.recordsComplete}
            onClick={confirm}>
            {busy ? '提交中…' : data.recordsComplete ? '已核对确认' : '核对确认并入库'}
          </button>
          {!data.recordsComplete && data.hasPendingReview && <span style={{fontSize: 11,
            color: '#8a6a1f', marginLeft: 10}}>
            将入库 {data.pendingQualifiedQuantityTon ?? '0.000'} 吨
          </span>}
        </div>
        {feedback && <SaveFeedback feedback={feedback}/>}
      </div>
    </>}
  </div>;
}

function DayRecordItem({item, onChanged}: {item: TimelineItem; onChanged: () => void}) {
  const isOutput = item.recordType === 'ROD_OUTPUT' || item.recordType === 'WIRE_OUTPUT';
  const pending = item.reviewState === 'PENDING' || item.pendingReview === true;
  const quantity = item.quantityTon || item.sentQuantityTon || item.receivedQuantityTon;
  const expectedRejected = item.expectedRejectedQuantityTon ?? (item.inputQuantityTon != null && item.quantityTon != null
    ? Math.max(0, Number(item.inputQuantityTon) - Number(item.quantityTon)).toFixed(3) : null);
  // 零产出确认录错了要能作废再补称重（R13）：作废只标记记录，不产生库存流水。
  const voidable = !item.voidedAt && !item.taskCompleted && item.recordType === 'NO_OUTPUT';
  const [voidOpen, setVoidOpen] = useState(false);
  const [voidReason, setVoidReason] = useState('');
  const [voidBusy, setVoidBusy] = useState(false);
  const [voidFeedback, setVoidFeedback] = useState<SaveFeedback | null>(null);

  const doVoid = async () => {
    if (!voidReason.trim()) {
      setVoidFeedback({ok: false, message: '请填写作废原因。'});
      return;
    }
    setVoidBusy(true); setVoidFeedback(null);
    try {
      const detail = await fetchRecordDetail(item.recordType, item.recordId);
      const version = detail.data?.version;
      if (version == null) throw new Error('读取记录版本失败，请刷新后重试。');
      await postProduction(`/api/v1/production/outputs/${item.recordId}/corrections`, {
        requestId: newRequestId(), operatorName: '系统管理员', expectedVersion: version,
        reason: voidReason.trim(), changes: {voided: true},
      });
      setVoidFeedback({ok: true, message: '已作废。可按实际日期重新补录称重。'});
      setVoidOpen(false); setVoidReason('');
      onChanged();
    } catch (error) {
      setVoidFeedback(errorFeedback(error));
    } finally {
      setVoidBusy(false);
    }
  };

  return <li style={{margin: '2px 0'}}>
    {item.actualDate} · {RECORD_TYPE_LABELS[item.recordType] ?? item.recordType}
    {quantity ? ` · ${isOutput ? '合格 ' : ''}${quantity} 吨` : ''}
    {!pending && !item.voidedAt && item.rejectedQuantityTon && Number(item.rejectedQuantityTon) > 0
      ? `（另有不合格 ${item.rejectedQuantityTon} 吨，已回原料）` : ''}
    {pending && expectedRejected != null && Number(expectedRejected) > 0
      ? `（预计不合格 ${expectedRejected} 吨，核对后回原料）` : ''}
    {item.recordType !== 'NO_OUTPUT' && <> <span className={`ops-tag ${item.source === 'UNPLANNED' ? 'ops-tag-amber' : 'ops-tag-blue'}`}>
      {item.source === 'UNPLANNED' ? '计划外' : '计划内'}</span></>}
    {' '}<OutputPostingStatus item={item}/>
    {!isOutput && item.voidedAt ? '（已作废）' : ''} · {item.operatorName}
    {voidable && <button type="button" className="link-button"
      style={{marginLeft: 8, color: '#b4553f'}}
      onClick={() => {setVoidOpen(value => !value); setVoidFeedback(null);}}>
      {voidOpen ? '收起' : '作废零产出'}</button>}
    {voidOpen && <div className="ops-form-row" style={{marginTop: 6, alignItems: 'flex-end'}}>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>作废原因（必填）</span>
        <input value={voidReason} onChange={event => setVoidReason(event.target.value)}
          placeholder="如误确认，当天实际有产出"
          style={{height: 32, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 9px', width: 240}}/>
      </label>
      <button type="button" className="button" disabled={voidBusy}
        style={{height: 32}} onClick={() => void doVoid()}>
        {voidBusy ? '作废中…' : '确认作废'}</button>
      <span style={{fontSize: 11, color: '#7a8570', paddingBottom: 8}}>
        作废不产生库存流水，作废后可重新补录称重。</span>
    </div>}
    {voidFeedback && <div style={{marginTop: 4}}><SaveFeedback feedback={voidFeedback}/></div>}
  </li>;
}

/** 当天计划内任务的称重登记入口：直接登记实际合格量，不用再去任务页找。 */
function DayWeighInline({workshopId, actualDate, onDone}: {
  workshopId: string; actualDate: string; onDone: () => void;
}) {
  const load = useCallback((signal: AbortSignal) => fetchTasks(
    {from: actualDate, to: actualDate, workshopId, page: 1}, signal), [actualDate, workshopId]);
  const tasks = useResource(load);
  // 已结束的任务不能再称重，明确零产出的也不用再称，其余任务当天都允许继续登记称重。
  const pending = (tasks.data?.items ?? [])
    .filter(task => task.weighingState !== 'CONFIRMED_ZERO' && task.executionState !== 'COMPLETED');
  if (tasks.loading || tasks.error) return null;
  if (!pending.length) {
    return <p style={{padding: '10px 23px 0', fontSize: 12, color: '#5c6b57', margin: 0}}>
      当天无可称重任务，实际生产请用「计划外生产」补录。</p>;
  }
  return <div style={{padding: '10px 23px 0'}}>
    <p style={{fontSize: 12, color: '#354c39', margin: '0 0 2px'}}>
      <strong>计划内任务称重</strong><span style={{color: '#5c6b57'}}>（{pending.length} 个可登记）</span></p>
    <p style={{fontSize: 11, color: '#8a5a1e', margin: '0 0 6px'}}>
      每次称重单独登记。请核实数量，当日确认后按登记量入库。</p>
    {pending.map(task => <DayWeighForm key={task.taskId} task={task} actualDate={actualDate}
      onDone={() => {onDone(); tasks.reload();}}/>)}
  </div>;
}

function DayWeighForm({task, actualDate, onDone}: {
  task: TaskSummary; actualDate: string; onDone: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<SaveFeedback | null>(null);
  const rodWorkshop = task.workshopId === '1';
  return <form className="ops-form" style={{paddingTop: 6}} onSubmit={async event => {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const actualDate2 = String(data.get('actualDate') ?? '').trim();
    const quantity = String(data.get('qualifiedQuantityTon') ?? '').trim();
    const operator = String(data.get('operatorName') ?? '').trim();
    if (!actualDate2 || !quantity) {
      setMessage({ok: false, message: '请填写日期与合格产量。'});
      return;
    }
    setBusy(true); setMessage(null);
    try {
      let warning: string | undefined;
      if (rodWorkshop) {
        const result = await postProduction(`/api/v1/production/tasks/${task.taskId}/rod-outputs`, {
          requestId: newRequestId(), operatorName: operator || '系统管理员',
          actualDate: actualDate2, qualifiedQuantityTon: quantity, expectedVersion: task.version,
        }) as {overPlanWarning?: string} | undefined;
        warning = result?.overPlanWarning;
      } else {
        const result = await postProduction('/api/v1/production/wire-outputs', {
          requestId: newRequestId(), operatorName: operator || '系统管理员',
          taskIds: [task.taskId],
          expectedVersions: {tasks: [{id: task.taskId, version: task.version}]},
          materialId: task.materialId, actualDate: actualDate2,
          qualifiedQuantityTon: quantity, allocations: [],
        }) as {overPlanWarning?: string} | undefined;
        warning = result?.overPlanWarning;
      }
      setMessage({ok: true, message: warning
        ? `已新增一条称重记录，与之前的累加。${warning}`
        : '已新增一条称重记录，与之前的累加（不是覆盖原记录）。'});
      onDone();
    } catch (error) {
      setMessage(errorFeedback(error));
    } finally {
      setBusy(false);
    }
  }}>
    <div className="ops-form-row" style={{alignItems: 'flex-end'}}>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>任务</span>
        <input disabled value={`第 ${task.sequenceNo} 号 · 计划 ${task.plannedQualifiedTon ?? '—'} 吨`
          + (task.actualQualifiedTon != null ? ` · 累计已称 ${task.actualQualifiedTon} 吨` : '')}
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px',
            minWidth: 220, background: '#f4f6f1'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>发生日期</span>
        <input name="actualDate" type="date" required defaultValue={actualDate}
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>本次新增合格产量（吨）</span>
        <input name="qualifiedQuantityTon" required placeholder="如 6.300"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>经办人</span>
        <input name="operatorName" placeholder="默认系统管理员"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
      <button type="submit" className="button button-primary" disabled={busy}
        style={{height: 36}}>{busy ? '提交中…' : '登记称重'}</button>
      {message && <SaveFeedback feedback={message}/>}
    </div>
  </form>;
}

/** 当天确实没有产出时的整日零产出确认（解除核对阻塞）。 */
function DayNoOutputInline({workshopId, actualDate, onDone}: {
  workshopId: string; actualDate: string; onDone: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<SaveFeedback | null>(null);
  return <form className="ops-form" style={{paddingTop: 4}} onSubmit={async event => {
    event.preventDefault();
    const formData = new FormData(event.currentTarget);
    const reason = String(formData.get('reason') ?? '').trim();
    const operator = String(formData.get('operatorName') ?? '').trim();
    if (!reason) {
      setMessage({ok: false, message: '请填写确认原因。'});
      return;
    }
    setBusy(true); setMessage(null);
    try {
      await postProduction('/api/v1/production/no-output-confirmations', {
        requestId: newRequestId(), operatorName: operator || '系统管理员',
        scope: 'WORKSHOP_DAY', workshopId, actualDate, reason,
      });
      setMessage({ok: true, message: '已确认当天无合格产出，阻塞已解除。'});
      onDone();
    } catch (error) {
      setMessage(errorFeedback(error));
    } finally {
      setBusy(false);
    }
  }}>
    <div className="ops-form-row">
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>确认原因</span>
        <input name="reason" required placeholder="如当天检修停工，无生产安排"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px', minWidth: 200}}/>
      </label>
      <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
        <span>经办人</span>
        <input name="operatorName" placeholder="默认系统管理员"
          style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
      </label>
    </div>
    <div className="ops-form-actions">
      <button type="submit" className="button" disabled={busy}>
        {busy ? '提交中…' : '确认当天无合格产出'}</button>
      {message && <SaveFeedback feedback={message}/>}
    </div>
  </form>;
}
