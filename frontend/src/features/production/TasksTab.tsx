import {useCallback, useEffect, useState} from 'react';
import {useResource} from '../../lib/useResource';
import {businessDate as today} from '../../lib/businessDate';
import {ApiError} from '../../lib/api';
import {
  EXECUTION_STATE_LABELS, RECORD_TYPE_LABELS,
  fetchRecords, fetchTaskDetail, fetchTasks, newRequestId, postProduction,
  type RecordType, type TaskSummary,
} from '../../lib/productionApi';
import {FormRow, SaveFeedback, workshopName} from './shared';
import {planningApi} from '../planning/planningApi';
import {Dialog} from './Dialog';
import {TaskCalendar, workshopColumns} from './TaskCalendar';
import {
  CALENDAR_PAGE_DAYS, TASK_STATE_OPTIONS, clampDateRange, dayCount, paginateRange, shiftDate,
} from './calendarUtils';
import {UnplannedPanel} from './UnplannedPanel';
import {UnplannedTaskPanel, type UnplannedPrefill} from './UnplannedTaskPanel';

export type ProductionTaskTarget = {taskId: string; plannedDate: string; workshopId: string};

/** 快捷区间：按钮点一下就切换，免去每次手填起止日期。入参是本次渲染的「今天」。 */
const QUICK_RANGES: {key: string; label: string; from: (today: string) => string;
  to: (today: string) => string}[] = [
  {key: 'next7', label: '未来 7 天', from: date => date, to: date => shiftDate(date, 6)},
  {key: 'today', label: '只看今天', from: date => date, to: date => date},
  {key: 'last7', label: '近 7 天', from: date => shiftDate(date, -6), to: date => date},
  {key: 'next14', label: '未来 14 天', from: date => date, to: date => shiftDate(date, 13)},
];

/** 固定展示的两个车间：即使某天某车间没排产，列也保留，避免看起来像"车间消失"。 */
const WORKSHOPS = [
  {id: '1', label: '车间1 · 铜杆'},
  {id: '2', label: '车间2 · 铜丝'},
];

export function TasksTab({initialTarget, onOpenPlanning}: {
  initialTarget?: ProductionTaskTarget | null;
  /** 点日历上的“现货满足”卡片时，跳到订单与计划页查看该订单。 */
  onOpenPlanning?: () => void;
} = {}) {
  // 本次渲染的「今天」只取一次：多次调用 today() 在跨零点瞬间可能得到不同日期，
  // 会让默认区间、快捷按钮高亮、日历高亮互相对不上。
  const todayDate = today();
  const [from, setFrom] = useState(initialTarget?.plannedDate ?? todayDate);
  const [to, setTo] = useState(() => initialTarget?.plannedDate ?? shiftDate(todayDate, 6));
  const [workshopId, setWorkshopId] = useState(initialTarget?.workshopId ?? '');
  const [executionState, setExecutionState] = useState('');
  const [taskState, setTaskState] = useState('');
  const [selected, setSelected] = useState<string | null>(initialTarget?.taskId ?? null);
  // 长区间的日历页码：区间超过一周时按周分页，页码从 1 开始。
  const [weekPage, setWeekPage] = useState(1);
  const [unplannedOpen, setUnplannedOpen] = useState(false);
  const [unplannedTaskOpen, setUnplannedTaskOpen] = useState(false);
  // 从欠产任务点「补产」时带过来的预填值；key 用来强制重建表单，避免残留上一条的输入。
  const [prefill, setPrefill] = useState<{data: UnplannedPrefill; key: number} | null>(null);

  // 区间由 clampDateRange 在更改那一刻就钳制好（改起始日晚于截止日时把截止日推到同一天），
  // 这里再做一次兜底对调，杜绝"起止倒置查出空日历"。
  const rangeFrom = from && to && from > to ? to : from;
  const rangeTo = from && to && from > to ? from : to;

  // 日历页：区间 ≤7 天只有一页；超过 7 天按周切分，翻页可看全区间，不会静默丢数据。
  const pages = paginateRange(rangeFrom, rangeTo);
  const totalDays = dayCount(rangeFrom, rangeTo);
  const safePage = Math.min(Math.max(1, weekPage), Math.max(1, pages.length));
  const visibleDates = pages[safePage - 1] ?? [];
  // 区间一变就回到第 1 页。长区间如果自动跳到「含今天的周」，用户会以为前面的日期丢了；
  // 想看今天用「只看今天」快捷按钮更直接。
  useEffect(() => { setWeekPage(1); }, [rangeFrom, rangeTo]);

  // 日历一次取当区间全部任务（上限 100），区间内翻周页不改请求，避免反复打接口。
  const load = useCallback((signal: AbortSignal) => fetchTasks(
    {from: rangeFrom || undefined, to: rangeTo || undefined,
      workshopId: workshopId || undefined, executionState: executionState || undefined,
      taskState: taskState || undefined, pageSize: 100}, signal),
  [rangeFrom, rangeTo, workshopId, executionState, taskState]);
  const tasks = useResource(load);

  const total = tasks.data?.total ?? 0;

  /** 计划外生产：与计划任务同一区间、同一车间筛选，来源固定标「计划外」。 */
  const loadUnplanned = useCallback((signal: AbortSignal) => fetchRecords({
    actualFrom: rangeFrom || undefined, actualTo: rangeTo || undefined,
    workshopId: workshopId || undefined, source: 'UNPLANNED', pageSize: 100,
  }, signal), [rangeFrom, rangeTo, workshopId]);
  const unplanned = useResource(loadUnplanned);

  const list = tasks.data?.items ?? [];
  const shortfall = tasks.data?.shortfall ?? null;
  // 已排产但没生成任务的订单：排产时用公共库存现货直接满足（stockOnlyPlan）。
  // 它们没有生产任务，但在日历上按交期日期放一张「现货满足」卡片，一眼看出订单靠现货解决了，
  // 而不是以为排产没生效（不参与任务计数、不计入欠产/待统计）。
  const loadStockOnly = useCallback((signal: AbortSignal) =>
    planningApi.orders({pageSize: '100'}, signal), []);
  const stockOnlyOrders = useResource(loadStockOnly);
  const stockOnly = (stockOnlyOrders.data?.items ?? []).filter(o => o.stockOnlyPlan)
    .map(order => ({
      orderId: order.orderId, orderNo: order.orderNo,
      date: order.dueDate, ton: order.requiredQuantityTon,
      // 订单规格 Φ2.6 是铜丝（车间2），Φ8 是铜杆（车间1）。
      workshopId: order.wireSpecification === 'Φ2.6' ? '2' : '1',
      materialName: order.wireSpecification === 'Φ2.6' ? 'Φ2.6 铜丝' : 'Φ8 铜杆',
      spec: order.wireSpecification,
    }));
  // 选了某个车间就只画那一行；「全部车间」时才并列两行（另一车间出现新车间也自动补列）。
  const baseColumns = workshopId
    ? WORKSHOPS.filter(item => item.id === workshopId) : WORKSHOPS;
  const columns = workshopColumns(list, baseColumns);
  // 用同一个 todayDate 算高亮，避免与日历里的「今天」判定不一致。
  const activeQuick = QUICK_RANGES.find(item =>
    item.from(todayDate) === rangeFrom && item.to(todayDate) === rangeTo)?.key ?? null;

  /** 欠产任务一键补产：把车间和缺口带到计划外任务表单，补哪天由排产人定。 */
  const startShortfallMaking = (task: TaskSummary) => {
    const shortage = Math.abs(Number(task.varianceTon ?? 0)).toFixed(3);
    const label = task.origin === 'UNPLANNED' ? '计划外任务' : `第${task.sequenceNo}号任务`;
    const day = task.plannedDate?.slice(5) ?? '';
    setPrefill({key: Date.now(), data: {
      // 计划外任务的产品由车间决定：车间1 产铜杆，车间2 产铜丝。
      materialId: task.materialId || (task.workshopId === '1' ? '2' : '3'),
      workshopId: task.workshopId,
      plannedTon: shortage,
      reason: `补 ${day} ${label}欠产`,
      hint: `${day} ${label}（${task.materialName ?? '—'}）欠产 ${shortage} 吨`,
      // 记下被补的原任务：补产入库后会自动并入该任务，原任务欠产归零。
      sourceTaskId: task.taskId,
    }});
    setSelected(null);
    setUnplannedOpen(false);
    setUnplannedTaskOpen(true);
  };

  return <>
    <section className="panel" aria-label="生产任务日历">
      <div className="panel-heading"><div>
        <h2>生产任务<small className="panel-count">
          {rangeFrom === rangeTo ? rangeFrom : `${rangeFrom} ~ ${rangeTo}`}
          {` · ${totalDays} 天 · ${total} 个任务`}</small></h2>
      </div>
      </div>
      <div className="filters" style={{paddingBottom: 10}}>
        <div className="cal-quick">
          {QUICK_RANGES.map(item => <button key={item.key} type="button"
            className={`button ${activeQuick === item.key ? 'is-active' : ''}`}
            onClick={() => {setFrom(item.from(todayDate)); setTo(item.to(todayDate));}}>{item.label}</button>)}
        </div>
        <label className="select-field">起始日
          <input type="date" value={from}
            onChange={event => {
              // 起始日晚于当前截止日时，截止日自动跟到同一天，保证区间合法。
              const next = clampDateRange('from', event.target.value, to);
              setFrom(next.from); setTo(next.to);
            }}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field">截止日
          <input type="date" value={to}
            onChange={event => {
              const next = clampDateRange('to', event.target.value, from);
              setFrom(next.from); setTo(next.to);
            }}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field">车间
          <select value={workshopId} onChange={event => setWorkshopId(event.target.value)}>
            <option value="">全部车间</option>
            {WORKSHOPS.map(item => <option key={item.id} value={item.id}>{item.label}</option>)}
          </select>
        </label>
        <label className="select-field">执行状态
          <select value={executionState} onChange={event => setExecutionState(event.target.value)}>
            <option value="">全部状态</option>
            {Object.entries(EXECUTION_STATE_LABELS).map(([value, label]) =>
              <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label className="select-field">产量状态
          <select value={taskState} onChange={event => setTaskState(event.target.value)}>
            <option value="">全部产量状态</option>
            {TASK_STATE_OPTIONS.map(item => <option key={item.value} value={item.value}>
              {item.label}</option>)}
          </select>
        </label>
        <button type="button" className="reset-filter" onClick={() => {
          setFrom(todayDate); setTo(shiftDate(todayDate, 6));
          setWorkshopId(''); setExecutionState(''); setTaskState('');
        }}>清除筛选</button>
      </div>
      {shortfall && (shortfall.shortfallTaskCount > 0 || shortfall.pendingTaskCount > 0)
        && <div style={{margin: '0 0 10px', padding: '8px 12px', borderRadius: 5,
          background: '#fdf6ec', border: '1px solid #f0dfc0', fontSize: 12, color: '#8a5a1f',
          display: 'flex', gap: 16, flexWrap: 'wrap', alignItems: 'baseline'}}>
          {shortfall.shortfallTaskCount > 0 && <>
            <span>本区间 <b style={{fontVariantNumeric: 'tabular-nums'}}>
              {shortfall.shortfallTaskCount}</b> 个任务欠产，合计{' '}
              <b style={{fontVariantNumeric: 'tabular-nums'}}>{shortfall.shortfallTon}</b> 吨</span>
            <span style={{color: '#a08050'}}>可在欠产卡片点「补产」，按缺口新建计划外任务</span>
          </>}
          {shortfall.pendingTaskCount > 0 && <span style={{color: '#5c6b57'}}>
            {shortfall.shortfallTaskCount > 0 ? '另有 ' : ''}{shortfall.pendingTaskCount}
            {' '}个任务待统计（尚未核对产量）</span>}
        </div>}
      <div className="cal-legend">
        <span><i style={{background: '#b3bcae'}}/>待统计</span>
        <span><i style={{background: '#4a86c8'}}/>进行中</span>
        <span><i style={{background: '#d99a34'}}/>待核对</span>
        <span><i style={{background: '#3f8a56'}}/>已达成</span>
        <span><i style={{background: '#c25b46'}}/>欠产</span>
        <span style={{marginLeft: 'auto', color: '#a6afa1'}}>点卡片查看详情与登记入口</span>
      </div>
      {tasks.loading && <p style={{padding: '10px 23px 20px'}}>读取中…</p>}
      {tasks.error && <p style={{padding: '10px 23px 20px'}}>{tasks.error}</p>}
      {!tasks.loading && !tasks.error && visibleDates.length === 0
        && <p style={{padding: '10px 23px 20px', color: '#8a9684'}}>请先选择起始日与截止日。</p>}
      {!tasks.loading && !tasks.error && visibleDates.length > 0 && <div style={{padding: '0 23px 18px'}}>
        <TaskCalendar tasks={list} dates={visibleDates} today={todayDate} workshops={columns}
          stockOnly={stockOnly} onOpenStockOnly={onOpenPlanning}
          onSelect={taskId => setSelected(taskId)} onReplenish={startShortfallMaking}/>
        {/* 周翻页紧贴日历下方：翻页是「看日历」的动作，放在日历边上才找得到。 */}
        {totalDays > CALENDAR_PAGE_DAYS && <div className="cal-week-bar">
          <div className="cal-week-seg">
            <button type="button" className="cal-week-btn" disabled={safePage <= 1}
              aria-label="上一周" onClick={() => setWeekPage(safePage - 1)}>
              <span aria-hidden="true">‹</span></button>
            <span className="cal-week-label">
              <b>{visibleDates[0]?.slice(5)} – {visibleDates[visibleDates.length - 1]?.slice(5)}</b>
              <i>第 {safePage} 周 / 共 {pages.length} 周</i>
            </span>
            <button type="button" className="cal-week-btn" disabled={safePage >= pages.length}
              aria-label="下一周" onClick={() => setWeekPage(safePage + 1)}>
              <span aria-hidden="true">›</span></button>
          </div>
        </div>}
        {totalDays > CALENDAR_PAGE_DAYS && <p className="cal-week-hint">
          所选区间共 {totalDays} 天，日历按周显示；上方欠产汇总与任务数仍按整区间统计。
        </p>}
      </div>}
    </section>
    <section className="panel" aria-label="计划外生产">
      <div className="panel-heading"><div>
        <h2>计划外生产<small className="panel-count">{unplanned.data?.total ?? 0} 条历史补录</small></h2>
      </div>
        <div style={{display: 'flex', gap: 8}}>
          <button type="button" className="button button-primary"
            onClick={() => {setUnplannedTaskOpen(true); setUnplannedOpen(false); setPrefill(null);}}>
            ＋ 新建计划外任务</button>
          <button type="button" className="button"
            onClick={() => {setUnplannedOpen(true); setUnplannedTaskOpen(false);}}>
            历史补录</button>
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
      {/* 这一块是任务页的辅助清单，只展示最近 20 条；完整记录到「实际记录」页按来源=计划外查。 */}
      {(unplanned.data?.total ?? 0) > (unplanned.data?.items ?? []).length
        && <p style={{margin: '8px 0 0', padding: '0 23px 16px', fontSize: 11, color: '#8a9684'}}>
          共 {unplanned.data?.total} 条，此处显示最近 {(unplanned.data?.items ?? []).length} 条；
          完整记录请到「实际记录」页按来源筛「计划外」查看。
        </p>}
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
  // 计划外且还没有任何生产事实的空任务才给撤销入口（建错了能撤回）。
  const canCancel = (task?.availableActions ?? []).includes('CANCEL_TASK');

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

  return <Dialog title="任务详情" width={1040} onClose={onClose}
    subtitle={task ? `${task.plannedDate} · ${task.origin === 'UNPLANNED'
      ? '计划外任务' : `当日第 ${task.sequenceNo} 号`} · ${workshopName(task.workshopId)}` : null}>
    {detail.loading && <p style={{padding: '0 23px 20px'}}>读取中…</p>}
    {detail.error && <p style={{padding: '0 23px 20px'}}>{detail.error}</p>}
    {task && <>
      <div className="ops-detail ops-detail-padded" style={{display: 'grid',
        gridTemplateColumns: 'repeat(3, minmax(0,1fr))', gap: '12px 26px'}}>
        <div><dt>任务顺序</dt><dd>{task.origin === 'UNPLANNED'
          ? '计划外任务' : `当日第 ${task.sequenceNo} 号`}</dd></div>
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
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
          {name: 'inputQuantityTon', label: '本次铜板投入（吨）', required: true, placeholder: '如 6.300'},
          {name: 'materialAmountYuan', label: '材料金额（元，可留空）', placeholder: '可留空'},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} busy={busy} onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/plate-inputs`, {...values, expectedVersion: task.version})}/>}
        {openForm === 'ROD_OUTPUT' && isRodWorkshop && <FormRow fields={[
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
          {name: 'qualifiedQuantityTon', label: '本次合格产量（吨）', required: true},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} hint="按磅单填，可多次累加。登记后为待核对，核对确认才入库；投入与合格量的差额自动回原料库。"
          busy={busy} onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/rod-outputs`, {...values, expectedVersion: task.version})}/>}
        {openForm === 'ROD_HANDOVER' && !isRodWorkshop && <FormRow fields={[
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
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
        {openForm === 'WIRE_OUTPUT' && !isRodWorkshop && task.materialId && <FormRow fields={[
          {name: 'materialId', label: '产品', type: 'select', required: true,
            defaultValue: task.materialId, options: [[task.materialId, task.materialName ?? '任务指定铜丝']]},
          {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
          {name: 'qualifiedQuantityTon', label: '本次合格产量（吨）', required: true},
          {name: 'stoppedAt', label: '停机时间', type: 'datetime-local'},
          {name: 'allocationsText', label: '订单归属（订单编号:吨数，逗号分隔，可空）',
            placeholder: '9001:3.000'},
          {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
        ]} hint="按磅单填，可多次累加。登记后为待核对，核对确认才入库；投入与合格量的差额自动回原料库。"
          busy={busy} onSubmit={values => submit('/api/v1/production/wire-outputs', {
            taskIds: [taskId], expectedVersions: {tasks: [{id: taskId, version: task.version}]},
            materialId: task.materialId, actualDate: values.actualDate,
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
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
            {name: 'stoppedAt', label: '实际停止时间', type: 'datetime-local', required: true},
            {name: 'reason', label: '结束原因 / 差额说明', placeholder: '如：实际产出 5.900，损耗偏高 0.100'},
            {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
          ]} hint="结束后不能再称重，产量没称完请先称重。" busy={busy}
            onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/completion`, {
                ...values, expectedVersion: task.version, stoppedAt: toOffset(values.stoppedAt),
              })}/>}
          {openForm === 'NO_OUTPUT_CONFIRMATION' && <FormRow fields={[
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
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

        {/* 计划外且还没有任何生产记录的空任务：给一个撤销出口（建错了能撤回，不动任何记录）。 */}
        {canCancel && <>
          <div className="action-row" style={{marginTop: 12}}>
            <span className="action-row-title">计划外任务</span>
            <div className="ops-form-actions" style={{margin: 0}}>
              <button type="button"
                className={`button ${openForm === 'CANCEL_TASK' ? 'button-primary' : ''}`}
                onClick={() => {setOpenForm(openForm === 'CANCEL_TASK' ? null : 'CANCEL_TASK');
                  setFeedback(null);}}>撤销此任务</button>
            </div>
          </div>
          {openForm === 'CANCEL_TASK' && <FormRow fields={[
            {name: 'reason', label: '撤销原因', required: true, placeholder: '如：建错了，还没开工'},
            {name: 'operatorName', label: '经办人', placeholder: '默认系统管理员'},
          ]} hint="只有还没有任何生产记录的计划外任务能撤销；撤销后任务释放当日产能，记录不删除、可追溯。"
            busy={busy} onSubmit={values => submit(`/api/v1/production/tasks/${taskId}/cancellation`, {
              ...values, expectedVersion: task.version,
            })}/>}
        </>}

        {canExecution && <>
          <p className="detail-section-hint" style={{margin: '10px 0 0'}}>
            <button type="button" className="link-button"
              onClick={() => {setOpenForm(openForm === 'EXECUTION_RECORD' ? null : 'EXECUTION_RECORD');
                setFeedback(null);}}>登记开工/停工时间</button>
          </p>
          {openForm === 'EXECUTION_RECORD' && <FormRow fields={[
            {name: 'actualDate', label: '发生日期', type: 'date', required: true, defaultValue: today(), min: String(task.plannedDate ?? undefined), max: today()},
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
  </Dialog>;
}

const ACTION_LABELS: Record<string, string> = {
  EXECUTION_RECORD: '登记开工/停工时间', PLATE_INPUT: '记录铜板投入', ROD_OUTPUT: '铜杆称重',
  ROD_HANDOVER: '记录铜杆交接', WIRE_OUTPUT: '铜丝称重', NO_OUTPUT_CONFIRMATION: '确认今天没有产出',
  TASK_COMPLETION: '结束本任务',
};

// MATERIAL_LABELS 已移到 shared.tsx：避免 RecordsTab 与 TasksTab 相互引用。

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

