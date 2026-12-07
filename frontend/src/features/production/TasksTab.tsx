import {useCallback, useState} from 'react';
import {useResource} from '../../lib/useResource';
import {ApiError} from '../../lib/api';
import {
  EXECUTION_STATE_LABELS, WEIGHING_STATE_LABELS,
  fetchTaskDetail, fetchTasks, newRequestId, postProduction,
  type TaskSummary,
} from '../../lib/productionApi';
import {FormRow, SaveFeedback, workshopName} from './shared';

import type {UnplannedPrefill} from './UnplannedTaskPanel';

const today = () => new Date().toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});

function shiftDay(day: string, offset: number) {
  const date = new Date(day + 'T00:00:00Z');
  date.setUTCDate(date.getUTCDate() + offset);
  return date.toISOString().slice(0, 10);
}

export function TasksTab({onShortfall}: {onShortfall: (prefill: UnplannedPrefill) => void}) {
  const [from, setFrom] = useState(today);
  const [to, setTo] = useState(() => shiftDay(today(), 6));
  const [offset, setOffset] = useState(0);
  const [workshopId, setWorkshopId] = useState('');
  const [executionState, setExecutionState] = useState('');
  const [selected, setSelected] = useState<string | null>(null);
  const valid = Boolean(from && to && from <= to);
  const start = valid ? shiftDay(from, offset) : '';
  const days: string[] = [];
  if (valid) {
    for (let index = 0; index < 7; index++) {
      const day = shiftDay(start, index);
      if (day > to) break;
      days.push(day);
    }
  }
  const end = days.at(-1) ?? '';
  const load = useCallback(async (signal: AbortSignal) => {
    if (!start || !end) return {data: {items: [], total: 0, shortfall: null}, timestamp: ''};
    const query = {from: start, to: end, workshopId, executionState};
    const first = await fetchTasks(query, signal);
    const items = [...first.data.items];
    for (let page = 2; (page - 1) * 20 < first.data.total; page++) {
      items.push(...(await fetchTasks({...query, page}, signal)).data.items);
    }
    return {...first, data: {...first.data, items}};
  }, [start, end, workshopId, executionState]);
  const tasks = useResource(load);
  const changeRange = (first: string, last: string) => {
    setSelected(null); setOffset(0); setFrom(first); setTo(last);
  };
  const openMakeup = (task: TaskSummary) => {
    const short = Math.abs(Number(task.varianceTon)).toFixed(3);
    const hint = task.plannedDate + ' · ' + (task.materialName ?? workshopName(task.workshopId)) + '欠产 ' + short + ' 吨';
    onShortfall({materialId: task.materialId, workshopId: task.workshopId, plannedTon: short, reason: hint, hint});
  };
  return <>
    <section className="panel schedule" aria-label="生产任务日程">
      <header className="panel-heading"><h2>生产任务日程</h2>
        <button className="button" onClick={() => changeRange(today(), shiftDay(today(), 6))}>未来七天</button>
      </header>
      <div className="filters">
        <label className="select-field">计划起始日<input type="date" value={from} max={to || undefined} onChange={e => changeRange(e.target.value, to)}/></label>
        <label className="select-field">计划截止日<input type="date" value={to} min={from || undefined} onChange={e => changeRange(from, e.target.value)}/></label>
        <label className="select-field">车间<select value={workshopId} onChange={e => {setSelected(null); setWorkshopId(e.target.value);}}>
          <option value="">全部车间</option><option value="1">车间一 · 铜杆</option><option value="2">车间二 · 铜丝</option></select></label>
        <label className="select-field">执行状态<select value={executionState} onChange={e => {setSelected(null); setExecutionState(e.target.value);}}>
          <option value="">全部状态</option>{Object.entries(EXECUTION_STATE_LABELS).map(([v, label]) => <option key={v} value={v}>{label}</option>)}</select></label>
      </div>
      {!valid ? <p role="alert">请选择有效的起止日期。</p> : tasks.loading ? <p role="status">正在读取日程…</p> : tasks.error ?
        <p role="alert">{tasks.error} <button className="button" onClick={tasks.reload}>重试</button></p> : <>
        <div className="schedule-period"><strong>{start} 至 {end}</strong><span>{tasks.data?.total} 项任务</span>
          {Boolean(tasks.data?.shortfall?.shortfallTaskCount) && <span>欠产 {tasks.data?.shortfall?.shortfallTon} 吨</span>}
          {offset > 0 && <button className="button" onClick={() => {setSelected(null); setOffset(offset - 7);}}>上七天</button>}
          {end < to && <button className="button" onClick={() => {setSelected(null); setOffset(offset + 7);}}>下七天</button>}
        </div>
        <div className="schedule-days">{days.map(day => {
          const entries = tasks.data?.items.filter(task => task.plannedDate === day) ?? [];
          return <section className="schedule-day" data-today={day === today()} key={day}>
            <h3><time dateTime={day}>{day.slice(5)}</time><small>{day === today() ? '今天' : new Intl.DateTimeFormat('zh-CN', {weekday:'short',timeZone:'UTC'}).format(new Date(day))}</small></h3>
            {entries.length === 0 && <p className="schedule-empty">无匹配任务</p>}
            {entries.map(task => <article className="schedule-task" key={task.taskId} data-selected={selected === task.taskId}>
              <button type="button" aria-pressed={selected === task.taskId} onClick={() => setSelected(task.taskId)}>
                <small>{workshopName(task.workshopId)} · {task.origin === 'UNPLANNED' ? '计划外' : '计划内'}</small>
                <strong>{task.materialName || '产品待补充'} {task.materialSpec}</strong>
                <span>{(task.orderNos?.length ? task.orderNos : task.orderIds).join('、') || '无关联订单'}</span>
                <span>计划 {task.plannedQualifiedTon ?? '—'} 吨</span><span>实际 {task.actualQualifiedTon == null ? '待统计' : task.actualQualifiedTon + ' 吨'}</span>
                {task.hasPendingReview && <span>待入库 {task.pendingQualifiedTon} 吨</span>}
                <span>{EXECUTION_STATE_LABELS[task.executionState]} · {WEIGHING_STATE_LABELS[task.weighingState]}</span>
                {task.completedPercent != null && <span className="schedule-progress"><progress max="100" value={Number(task.completedPercent)} aria-label="完成进度"/>{task.completedPercent}%</span>}
              </button>
              {!task.hasPendingReview && Number(task.varianceTon) < 0 && <button className="button" onClick={() => openMakeup(task)}>补产 {Math.abs(Number(task.varianceTon))} 吨</button>}
            </article>)}
          </section>;
        })}</div></>}
    </section>
    {selected && <TaskDetailPanel key={selected} taskId={selected} onClose={() => setSelected(null)} onChanged={tasks.reload}/>}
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

