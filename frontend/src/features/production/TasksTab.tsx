import {useCallback, useEffect, useState} from 'react';
import {useResource} from '../../lib/useResource';
import {ApiError} from '../../lib/api';
import {
  EXECUTION_STATE_LABELS, RECORD_TYPE_LABELS, WEIGHING_STATE_LABELS,
  fetchRecords, fetchTaskDetail, fetchTasks, newRequestId, postProduction,
  type RecordType, type TaskSummary,
} from '../../lib/productionApi';
import {FormRow, SaveFeedback, workshopName} from './shared';
import {UnplannedPanel} from './UnplannedPanel';
import {UnplannedTaskPanel, type UnplannedPrefill} from './UnplannedTaskPanel';

const today = () => new Date().toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});

/**
 * 默认区间起点：最近 30 天。
 * 只查当天时，没排产的日期打开就是空表，容易被误当成"系统没数据"，
 * 所以默认给一个能覆盖近期生产的时间窗；要单日看有「只看今天」按钮。
 */
const defaultFrom = () => {
  const date = new Date();
  date.setDate(date.getDate() - 29);
  return date.toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});
};

export function TasksTab() {
  // 默认查最近 30 天，可改成任意起止区间（整周、整个计划期）。
  const [from, setFrom] = useState(defaultFrom);
  const [to, setTo] = useState(today);
  const [workshopId, setWorkshopId] = useState('');
  const [executionState, setExecutionState] = useState('');
  const [selected, setSelected] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const [unplannedOpen, setUnplannedOpen] = useState(false);
  const [unplannedTaskOpen, setUnplannedTaskOpen] = useState(false);
  // 从欠产任务点「补产」时带过来的预填值；key 用来强制重建表单，避免残留上一条的输入。
  const [prefill, setPrefill] = useState<{data: UnplannedPrefill; key: number} | null>(null);

  /** 区间兜底：起止填反了自动对调，避免查出空列表让人以为没数据。 */
  const rangeFrom = from && to && from > to ? to : from;
  const rangeTo = from && to && from > to ? from : to;

  // 改筛选条件回到第一页，否则会停在一个已经不存在的页码上看到空表。
  useEffect(() => { setPage(1); }, [rangeFrom, rangeTo, workshopId, executionState]);

  const load = useCallback((signal: AbortSignal) => fetchTasks(
    {from: rangeFrom || undefined, to: rangeTo || undefined,
      workshopId: workshopId || undefined, executionState: executionState || undefined, page}, signal),
  [rangeFrom, rangeTo, workshopId, executionState, page]);
  const tasks = useResource(load);

  const total = tasks.data?.total ?? 0;
  const pageSize = 20;
  const totalPages = Math.max(1, Math.ceil(total / pageSize));

  // 总数变少（筛选变严、任务被删）时把页码收回到最后一页，避免停在空白页。
  useEffect(() => { if (page > totalPages) setPage(totalPages); }, [page, totalPages]);

  /** 计划外生产：与计划任务同一区间、同一车间筛选，来源固定标「计划外」。 */
  const loadUnplanned = useCallback((signal: AbortSignal) => fetchRecords({
    actualFrom: rangeFrom || undefined, actualTo: rangeTo || undefined,
    workshopId: workshopId || undefined, source: 'UNPLANNED',
  }, signal), [rangeFrom, rangeTo, workshopId]);
  const unplanned = useResource(loadUnplanned);

  const list = tasks.data?.items ?? [];
  const shortfall = tasks.data?.shortfall ?? null;

  /** 欠产任务一键补产：把车间和缺口带到计划外任务表单，补哪天由排产人定。 */
  const startShortfallMaking = (task: TaskSummary) => {
    const shortage = Math.abs(Number(task.varianceTon ?? 0)).toFixed(3);
    const label = task.origin === 'UNPLANNED' ? '计划外任务' : `第${task.sequenceNo}号任务`;
    const day = task.plannedDate?.slice(5) ?? '';
    setPrefill({key: Date.now(), data: {
      workshopId: task.workshopId,
      plannedTon: shortage,
      reason: `补 ${day} ${label}欠产`,
      hint: `${day} ${label}（${task.materialName ?? '—'}）欠产 ${shortage} 吨`,
    }});
    setUnplannedOpen(false);
    setUnplannedTaskOpen(true);
    // 表单在页面下方，等它渲染出来再滚过去，否则 scrollIntoView 找不到节点。
    window.setTimeout(() => document.querySelector('[aria-label="新建计划外任务"]')
      ?.scrollIntoView({block: 'start', behavior: 'smooth'}), 80);
  };

  return <>
    <section className="panel" aria-label="生产任务查询">
      <div className="panel-heading"><div>
        <h2>生产任务<small className="panel-count">
          {rangeFrom && rangeTo ? (rangeFrom === rangeTo ? rangeFrom : `${rangeFrom} ~ ${rangeTo}`)
            : '全部日期'}</small></h2>
      </div></div>
      <div className="filters" style={{paddingBottom: 16}}>
        <label className="select-field">计划起始日
          <input type="date" value={from} onChange={event => setFrom(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field">计划截止日
          <input type="date" value={to} onChange={event => setTo(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <button type="button" className="button" onClick={() => {setFrom(today()); setTo(today());}}>
          只看今天
        </button>
        <label className="select-field">车间
          <select value={workshopId} onChange={event => setWorkshopId(event.target.value)}>
            <option value="">全部车间</option>
            <option value="1">车间1 · 铜杆</option>
            <option value="2">车间2 · 铜丝</option>
          </select>
        </label>
        <label className="select-field">执行状态
          <select value={executionState} onChange={event => setExecutionState(event.target.value)}>
            <option value="">全部状态</option>
            {Object.entries(EXECUTION_STATE_LABELS).map(([value, label]) =>
              <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <button type="button" className="reset-filter" onClick={() => {
          setFrom(defaultFrom()); setTo(today()); setWorkshopId(''); setExecutionState('');
        }}>清除筛选</button>
      </div>
      {shortfall && shortfall.shortfallTaskCount > 0 && <div style={{margin: '0 0 10px',
        padding: '8px 12px', borderRadius: 5, background: '#fdf6ec', border: '1px solid #f0dfc0',
        fontSize: 12, color: '#8a5a1f', display: 'flex', gap: 16, flexWrap: 'wrap',
        alignItems: 'baseline'}}>
        <span>本区间 <b style={{fontVariantNumeric: 'tabular-nums'}}>{shortfall.shortfallTaskCount}</b>
          {' '}个任务欠产，合计 <b style={{fontVariantNumeric: 'tabular-nums'}}>{shortfall.shortfallTon}</b> 吨</span>
        <span style={{color: '#a08050'}}>可在下方差额处点「补产」，按缺口新建计划外任务</span>
        {shortfall.pendingTaskCount > 0 && <span style={{color: '#5c6b57'}}>
          另有 {shortfall.pendingTaskCount} 个任务待统计（尚未核对产量）</span>}
      </div>}
      <div className="table-region"><table style={{minWidth: 820}}>
        <thead><tr>
          <th>车间</th><th>计划日期</th><th>计划产品</th><th>关联订单</th>
          <th>计划合格量</th><th>实际合格量 / 差额</th><th>完成进度</th><th>状态</th>
        </tr></thead>
        <tbody>
          {tasks.loading && <tr><td colSpan={8}>读取中…</td></tr>}
          {tasks.error && <tr><td colSpan={8}>{tasks.error}</td></tr>}
          {!tasks.loading && !tasks.error && list.map(task =>
            <tr key={task.taskId}
              className={selected === task.taskId ? 'ops-selected' : ''}
              onClick={() => setSelected(task.taskId)}
              style={{cursor: 'pointer'}}>
              <td style={{whiteSpace: 'nowrap'}}>{workshopName(task.workshopId).split(' · ')[0]}</td>
              <td style={{whiteSpace: 'nowrap'}} title={task.plannedDate}>{task.plannedDate?.slice(5) ?? '—'}
                <div style={{fontSize: 11, color: '#5c6b57'}}>
                  {task.origin === 'UNPLANNED'
                    ? <span className="ops-tag ops-tag-amber">计划外</span>
                    : `第${task.sequenceNo}号`}
                </div></td>
              <td style={{whiteSpace: 'nowrap'}}>{task.materialName ?? MATERIAL_LABELS[task.materialId] ?? '—'}
                {task.materialSpec && <div style={{fontSize: 11, color: '#5c6b57'}}>
                  规格 {task.materialSpec}</div>}</td>
              <td style={{whiteSpace: 'nowrap'}}>{(task.orderNos?.length ? task.orderNos : task.orderIds).join('、')
                || <span className="missing-value">无</span>}</td>
              <td style={{whiteSpace: 'nowrap'}}>{task.plannedQualifiedTon} 吨</td>
              <td style={{whiteSpace: 'nowrap'}}>{task.actualQualifiedTon == null
                ? <span className="missing-value">待统计</span>
                : `${task.actualQualifiedTon} 吨`}
                {task.hasPendingReview && <div style={{fontSize: 11, color: '#8a6a1f'}}
                  title="这些产量还没核对，确认后才计入实际合格量">
                  待核对 {task.pendingQualifiedTon} 吨
                  {(task.pendingDates ?? []).length > 0 && <span style={{color: '#a08050'}}>
                    {' '}（{(task.pendingDates ?? []).map(value => value.slice(5)).join('、')}）
                  </span>}
                </div>}
                {!task.hasPendingReview && task.varianceTon != null &&
                  <div style={{fontSize: 11, color: Number(task.varianceTon) < 0 ? '#a5451f' : '#3d6b46'}}
                    title="实际合格量 − 计划合格量">
                    差额 {Number(task.varianceTon) > 0 ? '+' : ''}{task.varianceTon} 吨
                    {Number(task.varianceTon) < 0 && <button type="button" className="link-button"
                      style={{marginLeft: 6}} title="按这个缺口新建计划外任务补产"
                      onClick={event => {event.stopPropagation(); startShortfallMaking(task);}}>补产</button>}
                  </div>}</td>
              <td style={{whiteSpace: 'nowrap'}}>{task.completedPercent == null
                ? <span className="missing-value">待统计</span>
                : <div className="progress-cell">
                    <span className={`progress-value${Number(task.completedPercent) >= 100 ? ' is-done' : ''}`}>
                      {task.completedPercent}%</span>
                    <span className="progress-bar">
                      <i style={{width: `${Math.min(100, Math.max(0, Number(task.completedPercent)))}%`}}/>
                    </span>
                  </div>}
                {task.hasPendingReview && <div style={{fontSize: 11, color: '#8a6a1f'}}>待核对</div>}</td>
              <td><span className={`ops-tag ${stateTag(task)}`}>
                {EXECUTION_STATE_LABELS[task.executionState]} · {WEIGHING_STATE_LABELS[task.weighingState]}
              </span></td>
            </tr>)}
          {!tasks.loading && !tasks.error && !tasks.data?.items.length &&
            <tr><td colSpan={8}>该区间暂无计划任务。</td></tr>}
        </tbody>
      </table></div>
      {total > 0 && <div className="ops-pager">
        <span className="ops-pager-range">共 {total} 条 · 每页 {pageSize} 条</span>
        <div className="ops-pager-controls">
          <button type="button" className="button" disabled={page <= 1}
            onClick={() => setPage(value => Math.max(1, value - 1))}>上一页</button>
          <span className="ops-pager-num">{page} / {totalPages}</span>
          <button type="button" className="button" disabled={page >= totalPages}
            onClick={() => setPage(value => Math.min(totalPages, value + 1))}>下一页</button>
        </div>
      </div>}
    </section>
    <section className="panel" aria-label="计划外生产">
      <div className="panel-heading"><div>
        <h2>计划外生产<small className="panel-count">{unplanned.data?.total ?? 0} 条历史补录</small></h2>
      </div>
        <div style={{display: 'flex', gap: 8}}>
          <button type="button" className="button button-primary"
            onClick={() => {setUnplannedTaskOpen(value => !value); setUnplannedOpen(false); setPrefill(null);}}>
            新建计划外任务</button>
          <button type="button" className="button"
            onClick={() => {setUnplannedOpen(value => !value); setUnplannedTaskOpen(false);}}>
            {unplannedOpen ? '收起补录' : '历史补录'}</button>
        </div>
      </div>
      <div className="table-region"><table>
        <thead><tr>
          <th>类型</th><th>实际日</th><th>车间</th><th>数量</th><th>不合格量</th><th>核对状态</th><th>来源</th><th>经办人</th>
        </tr></thead>
        <tbody>
          {unplanned.loading && <tr><td colSpan={8}>读取中…</td></tr>}
          {unplanned.error && <tr><td colSpan={8}>{unplanned.error}</td></tr>}
          {!unplanned.loading && !unplanned.error && (unplanned.data?.items ?? []).map(item =>
            <tr key={`${item.recordType}-${item.recordId}`}>
              <td>{RECORD_TYPE_LABELS[item.recordType as RecordType] ?? item.recordType}</td>
              <td>{item.actualDate}</td>
              <td>{workshopName(item.workshopId)}</td>
              <td>{item.quantityTon
                ? `${item.quantityTon} 吨`
                : <span className="missing-value">—</span>}</td>
              <td>{item.rejectedQuantityTon && Number(item.rejectedQuantityTon) > 0
                ? <span className="ops-tag ops-tag-amber">{item.rejectedQuantityTon} 吨</span>
                : <span className="missing-value">—</span>}</td>
              <td>{item.reviewState == null
                ? <span className="missing-value">—</span>
                : <span className={`ops-tag ${item.pendingReview ? 'ops-tag-amber' : 'ops-tag-green'}`}>
                    {item.pendingReview ? '待核对' : '已核对入库'}</span>}</td>
              <td><span className="ops-tag ops-tag-amber">计划外</span></td>
              <td>{item.operatorName || '—'}</td>
            </tr>)}
          {!unplanned.loading && !unplanned.error && !(unplanned.data?.items ?? []).length &&
            <tr><td colSpan={8}>该区间没有计划外生产记录。</td></tr>}
        </tbody>
      </table></div>
    </section>
    {unplannedTaskOpen && <UnplannedTaskPanel key={prefill?.key ?? 'manual'} prefill={prefill?.data}
      onClose={() => {setUnplannedTaskOpen(false); setPrefill(null);}}
      onSaved={() => {unplanned.reload(); tasks.reload();}}/>}
    {unplannedOpen && <UnplannedPanel onClose={() => setUnplannedOpen(false)}
      onSaved={() => {setUnplannedOpen(false); unplanned.reload(); tasks.reload();}}/>}
    {selected && <TaskDetailPanel taskId={selected}
      onClose={() => setSelected(null)} onChanged={() => tasks.reload()}/>}
  </>;
}

function stateTag(task: TaskSummary): string {
  if (task.weighingState === 'CONFIRMED_ZERO') return 'ops-tag-gray';
  if (task.executionState === 'COMPLETED') return 'ops-tag-green';
  if (task.weighingState === 'RECORDED') return 'ops-tag-blue';
  return 'ops-tag-amber';
}

export function TaskDetailPanel({taskId, onClose, onChanged}: {
  taskId: string; onClose: () => void; onChanged: () => void;
}) {
  const load = useCallback((signal: AbortSignal) => fetchTaskDetail(taskId, signal), [taskId]);
  const detail = useResource(load);
  const [openForm, setOpenForm] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<SaveFeedback | null>(null);
  const [busy, setBusy] = useState(false);

  const task = detail.data;
  const isRodWorkshop = task?.workshopId === '1';
  // 按用途分组：登记实际 / 任务收尾 / 可选作业时间，避免一排放一堆看不懂的按钮。
  const RECORD_ACTIONS = ['PLATE_INPUT', 'ROD_OUTPUT', 'ROD_HANDOVER', 'WIRE_OUTPUT'];
  const recordActions = (task?.availableActions ?? []).filter(action => RECORD_ACTIONS.includes(action));
  const closingActions = (task?.availableActions ?? [])
    .filter(action => action === 'TASK_COMPLETION' || action === 'NO_OUTPUT_CONFIRMATION');
  const canExecution = (task?.availableActions ?? []).includes('EXECUTION_RECORD');

  const submit = useCallback(async (path: string, body: Record<string, unknown>) => {
    setBusy(true); setFeedback(null);
    try {
      const payload = {...body};
      if (!payload.operatorName) payload.operatorName = '系统管理员';
      const result = await postProduction(path, {requestId: newRequestId(), ...payload}) as
        {overPlanWarning?: string} | undefined;
      setFeedback({ok: true,
        message: result?.overPlanWarning ? `保存成功。${result.overPlanWarning}` : '保存成功。'});
      detail.reload(); onChanged();
      setOpenForm(null);
    } catch (error) {
      const fields = error instanceof ApiError ? error.fields : {};
      const extra = error instanceof ApiError && error.detail
        && typeof error.detail.conflicts !== 'undefined' ? '（冲突详情见控制台/接口文档）' : '';
      setFeedback({ok: false, message: (error instanceof Error ? error.message : '保存失败。') + extra,
        fields});
    } finally {
      setBusy(false);
    }
  }, [detail, onChanged]);

  return <section className="panel" aria-label="任务详情">
    <div className="panel-heading"><div>
      <h2>任务详情<small className="panel-count">{task?.plannedDate}</small></h2>
    </div>
      <button type="button" className="button" onClick={onClose}>收起</button>
    </div>
    {detail.loading && <p style={{padding: '0 23px 20px'}}>读取中…</p>}
    {detail.error && <p style={{padding: '0 23px 20px'}}>{detail.error}</p>}
    {task && <>
      <div className="ops-detail ops-detail-padded" style={{display: 'grid',
        gridTemplateColumns: 'repeat(3, minmax(0,1fr))', gap: '12px 26px'}}>
        <div><dt>任务顺序</dt><dd>{task.origin === 'UNPLANNED'
          ? '计划外任务（不计入计划序列）' : `当日第 ${task.sequenceNo} 号`}</dd></div>
        <div><dt>车间 / 产品</dt><dd>{workshopName(task.workshopId).split(' · ')[0]} ·
          {(task.materialName ?? '').startsWith('Φ')
            ? (task.materialName as string).replace(/^Φ([\d.]+)/, '直径 $1mm ')
            : (task.materialName ?? '—')}</dd></div>
        <div><dt>计划日期</dt><dd>{task.plannedDate}</dd></div>
        <div><dt>计划合格量</dt><dd><strong>{task.plannedQualifiedTon} 吨</strong></dd></div>
        <div><dt>实际合格量</dt><dd>{task.actualQualifiedTon == null
          ? <span className="missing-value">待统计</span>
          : <strong>{task.actualQualifiedTon} 吨</strong>}</dd></div>
        <div><dt>差额</dt><dd>{task.varianceTon == null ? '待统计' : `${task.varianceTon} 吨`}</dd></div>
        {isRodWorkshop ? <>
          <div><dt>计划投料</dt><dd>{task.plannedPlateTon == null
            ? <span className="missing-value">未安排投料</span>
            : `${task.plannedPlateTon} 吨`}</dd></div>
          <div><dt>已录投料</dt><dd>{task.plateInputSummaryTon ?? '无'} 吨（{task.plateInputCount} 笔）</dd></div>
          <div><dt>铜板库存</dt><dd>{task.inventory?.physicalTon ?? '—'} 吨</dd></div>
        </> : <>
          <div><dt>铜杆交接</dt><dd>{task.handoverCount ? `${task.handoverCount} 笔` : '尚无交接'}</dd></div>
        </>}
        <div><dt>本任务预留</dt><dd>{task.reservations.length
          ? task.reservations.map(r => `${r.reservedTon} 吨`).join('、')
          : <span className="missing-value">无</span>}</dd></div>
        <div><dt>关联订单</dt><dd>{task.orders.length
          ? task.orders.map(o => `${o.orderNo}（${o.customerName}${o.quantityTon ? ` · ${o.quantityTon} 吨` : ''}）`).join('、')
          : <span className="missing-value">无</span>}</dd></div>
        <div><dt>待补事项</dt><dd>{task.missingItems.length
          ? <span className="ops-tag ops-tag-amber">{task.missingItems.join('；')}</span>
          : '无'}</dd></div>
      </div>

      <div className="ops-form" style={{paddingTop: 6}}>
        {recordActions.length > 0 && <>
          <div className="action-row">
            <span className="action-row-title">登记生产实际</span>
            <div className="ops-form-actions" style={{margin: 0}}>
              {recordActions.map(action =>
                <button key={action} type="button"
                  className={`button ${openForm === action ? 'button-primary' : ''}`}
                  onClick={() => {setOpenForm(openForm === action ? null : action); setFeedback(null);}}>
                  {ACTION_LABELS[action] ?? action}
                </button>)}
            </div>
          </div>
        </>}
        {feedback && <SaveFeedback feedback={feedback}/>}
        {openForm === 'PLATE_INPUT' && isRodWorkshop && <FormRow fields={[
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
          {name: 'inputQuantityTon', label: '本次铜板投入（吨）', required: true, placeholder: '如 6.300'},
          {name: 'materialAmountYuan', label: '材料金额（元，可留空）', placeholder: '可留空'},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} busy={busy} onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/plate-inputs`, {...values, expectedVersion: task.version})}/>}
        {openForm === 'ROD_OUTPUT' && isRodWorkshop && <FormRow fields={[
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
          {name: 'qualifiedQuantityTon', label: '本次合格产量（吨）', required: true},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} hint="按磅单填，可多次累加。登记后为「待核对」：核对确认后才入库存，并按「投入 − 合格」自动算不合格量回炉。"
          busy={busy} onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/rod-outputs`, {...values, expectedVersion: task.version})}/>}
        {openForm === 'ROD_HANDOVER' && !isRodWorkshop && <FormRow fields={[
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
          {name: 'sentQuantityTon', label: '车间1交来重量（吨）', required: true},
          {name: 'sentAt', label: '交来时间', type: 'datetime-local', required: true},
          {name: 'orderId', label: '关联订单（可空）'},
          {name: 'receivedQuantityTon', label: '本车间实收重量（吨，已收到才填）'},
          {name: 'receivedAt', label: '实收时间', type: 'datetime-local'},
          {name: 'releaseReason', label: '超差放行原因（误差超 5% 时填）'},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} busy={busy}
          onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/rod-handovers`, {
              ...values, expectedVersion: task.version,
              sentAt: toOffset(values.sentAt), receivedAt: toOffset(values.receivedAt),
              releaseReason: values.releaseReason || null,
              releaseConfirmed: Boolean(values.releaseReason),
            })}/>}
        {openForm === 'WIRE_OUTPUT' && !isRodWorkshop && <FormRow fields={[
          {name: 'materialId', label: '产品', type: 'select', required: true,
            options: [['3', '直径 2.6mm 铜丝']]},
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
          {name: 'qualifiedQuantityTon', label: '本次合格产量（吨）', required: true},
          {name: 'stoppedAt', label: '停机时间', type: 'datetime-local'},
          {name: 'allocationsText', label: '订单归属（订单编号:吨数，逗号分隔，可空）',
            placeholder: '9001:3.000'},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} hint="按磅单填，可多次累加。登记后为「待核对」：核对确认后才入库存，并按「投入 − 合格」自动算不合格量回炉。"
          busy={busy} onSubmit={values => submit('/api/v1/production/wire-outputs', {
            taskIds: [taskId], expectedVersions: {tasks: [{id: taskId, version: task.version}]},
            materialId: values.materialId, actualDate: values.actualDate,
            qualifiedQuantityTon: values.qualifiedQuantityTon,
            stoppedAt: toOffset(values.stoppedAt),
            allocations: parseAllocations(values.allocationsText),
            operatorName: values.operatorName,
          })}/>}

        {closingActions.length > 0 && <>
          <div className="action-row" style={{marginTop: 16}}>
            <span className="action-row-title">任务收尾</span>
            <div className="ops-form-actions" style={{margin: 0}}>
              {closingActions.includes('TASK_COMPLETION') && <button type="button"
                className={`button ${openForm === 'TASK_COMPLETION' ? 'button-primary' : ''}`}
                onClick={() => {setOpenForm(openForm === 'TASK_COMPLETION' ? null : 'TASK_COMPLETION');
                  setFeedback(null);}}>结束本任务</button>}
              {closingActions.includes('NO_OUTPUT_CONFIRMATION') && <button type="button"
                className={`button ${openForm === 'NO_OUTPUT_CONFIRMATION' ? 'button-primary' : ''}`}
                onClick={() => {setOpenForm(openForm === 'NO_OUTPUT_CONFIRMATION'
                  ? null : 'NO_OUTPUT_CONFIRMATION'); setFeedback(null);}}>今天没有产出</button>}
            </div>
          </div>
          {closingActions.includes('TASK_COMPLETION')
            && !closingActions.includes('NO_OUTPUT_CONFIRMATION')
            && <p className="detail-section-hint" style={{marginTop: 6}}>
              今天已有产量，不能再确认零产出。</p>}
          {openForm === 'TASK_COMPLETION' && <FormRow fields={[
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
            {name: 'stoppedAt', label: '实际停止时间', type: 'datetime-local', required: true},
            {name: 'reason', label: '结束原因 / 差额说明', placeholder: '如：实际产出 5.900，损耗偏高 0.100'},
            {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
          ]} hint="结束后不能再称重，产量没称完请先称重。" busy={busy}
            onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/completion`, {
                ...values, expectedVersion: task.version, stoppedAt: toOffset(values.stoppedAt),
              })}/>}
          {openForm === 'NO_OUTPUT_CONFIRMATION' && <FormRow fields={[
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
            {name: 'scope', label: '没产出的范围', type: 'select', required: true,
              options: [['TASK', '只有本任务没产出'], ['WORKSHOP_DAY', '整个车间当天都没产出']]},
            {name: 'reason', label: '原因', required: true, placeholder: '如设备检修未开机'},
            {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
          ]} hint="当天已经登记过合格产量时，不能确认零产出。" busy={busy}
            onSubmit={values => submit('/api/v1/production/no-output-confirmations', {
                ...values, taskId: values.scope === 'TASK' ? taskId : undefined,
                expectedVersion: values.scope === 'TASK' ? task.version : undefined,
                workshopId: task.workshopId,
              })}/>}
        </>}

        {canExecution && <>
          <p className="detail-section-hint" style={{margin: '10px 0 0'}}>
            <button type="button" className="link-button"
              onClick={() => {setOpenForm(openForm === 'EXECUTION_RECORD' ? null : 'EXECUTION_RECORD');
                setFeedback(null);}}>登记开工/停工时间</button>
            <span style={{marginLeft: 4}}>（不影响产量）</span>
          </p>
          {openForm === 'EXECUTION_RECORD' && <FormRow fields={[
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today()},
            {name: 'startedAt', label: '实际开始时间', type: 'datetime-local'},
            {name: 'stoppedAt', label: '实际停止时间', type: 'datetime-local'},
            {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
          ]} hint="填开始即开工，之后只补停止时间；一段没停不能开下一段。" busy={busy}
            onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/execution-records`, {
                ...values, expectedVersion: task.version,
                startedAt: toOffset(values.startedAt), stoppedAt: toOffset(values.stoppedAt),
              })}/>}
        </>}
      </div>

      {task.executions.length > 0 && <div className="ops-form" style={{paddingTop: 0}}>
        <p className="detail-section-title" style={{marginTop: 16}}>开工/停工记录</p>
        <div className="table-region"><table style={{minWidth: 480}}>
          <thead><tr><th>实际日</th><th>起止</th><th>经办人</th></tr></thead>
          <tbody>
            {task.executions.map(execution =>
              <tr key={execution.recordId}>
                <td>{execution.actualDate}</td>
                <td>{trimTime(execution.startedAt) ?? '未登记'} ~ {trimTime(execution.stoppedAt) ?? '未登记'}</td>
                <td>{execution.operatorName}</td>
              </tr>)}
          </tbody>
        </table></div>
      </div>}
    </>}
  </section>;
}

const ACTION_LABELS: Record<string, string> = {
  EXECUTION_RECORD: '登记开工/停工时间', PLATE_INPUT: '记录铜板投入', ROD_OUTPUT: '铜杆称重',
  ROD_HANDOVER: '记录铜杆交接', WIRE_OUTPUT: '铜丝称重', NO_OUTPUT_CONFIRMATION: '确认今天没有产出',
  TASK_COMPLETION: '结束本任务',
};

export const MATERIAL_LABELS: Record<string, string> = {
  '1': '铜板', '2': '直径 8mm 铜杆', '3': '直径 2.6mm 铜丝',
};

function parseAllocations(text: string | undefined): {orderId: string; quantityTon: string}[] {
  if (!text?.trim()) return [];
  return text.split(/[,，]/).map(chunk => chunk.trim()).filter(Boolean).map(chunk => {
    const [orderId, quantityTon] = chunk.split(':');
    return {orderId: String(orderId ?? '').trim(), quantityTon: String(quantityTon ?? '').trim()};
  }).filter(item => item.orderId && item.quantityTon);
}

function toOffset(value: string | undefined): string | null {
  if (!value) return null;
  // datetime-local 无时区标记：按业务时区 Asia/Shanghai 提交。
  return `${value}:00+08:00`;
}

function trimTime(value: string | null): string | null {
  return value ? value.replace('T', ' ').slice(0, 16) : null;
}

