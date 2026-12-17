import { useCallback, useEffect, useRef, useState } from 'react';
import { Icon } from '../../components/Icon';
import { api } from '../../lib/api';
import type { SensorParameterSummary, SensorSummary } from '../../lib/api';
import { MaintenanceApiError, maintenanceApi, newRequestId, toOffsetIso } from '../../lib/maintenanceApi';
import type {
  AlertEventDetail, AlertEventItem, AlertEventSort, HandlingRecordItem, RepairTraceItem, RuleSnapshot,
} from '../../lib/maintenanceApi';
import {
  endReasonLabels, eventSourceLabels, eventStateLabels, formatReading, formatTime, formatUnit,
  handlingStateLabels, label, localInputValue, orderStatusLabels, parameterText, priorityLabels,
  triggerModeLabels,
} from './labels';
import { EquipmentSelect, Pager, Tag, Tip, useAutoRefresh, useOperatorName } from './shared';
import type { RepairHandoff } from './shared';

type Feedback = {kind: 'ok' | 'error'; text: string} | null;

/** 优先级单独配色：紧急必须是红的，一般的不能再抢眼。 */
function priorityTagClass(priority: string): string {
  if (priority === 'URGENT') return 'ops-tag-red';
  if (priority === 'HIGH') return 'ops-tag-amber';
  if (priority === 'NORMAL') return 'ops-tag-blue';
  return 'ops-tag-gray';
}

/**
 * 处理状态展示：报修后由工单决定——有未结工单就是「等待维修」，
 * 工单验收完成且没有未结工单就是「已处理」；没报修才看人工处理记录。
 */
function ProcessingTag({repairState, handlingState}: {repairState?: string | null; handlingState: string}) {
  if (repairState === 'HANDLED') return <span className="ops-tag ops-tag-green">已处理</span>;
  if (repairState === 'WAITING_REPAIR') return <span className="ops-tag ops-tag-blue">等待维修</span>;
  return <Tag value={handlingState} map={handlingStateLabels} />;
}

/** 把结构化规则快照翻成业务能读的句子，避免直接抛 [0, 80] 这种数学区间。 */
function ruleText(snapshot: RuleSnapshot): string {
  const unit = formatUnit(snapshot.unitCode);
  const parts: string[] = [];
  const {normalLower, normalUpper, alarmLower, alarmUpper} = snapshot;
  if (normalLower !== null && normalUpper !== null) parts.push(`正常范围 ${normalLower}~${normalUpper}${unit}`);
  else if (normalUpper !== null) parts.push(`上限 ${normalUpper}${unit} 内属正常`);
  else if (normalLower !== null) parts.push(`下限 ${normalLower}${unit} 以上属正常`);
  if (alarmUpper !== null) parts.push(`超过 ${alarmUpper}${unit} 报警`);
  if (alarmLower !== null) parts.push(`低于 ${alarmLower}${unit} 报警`);
  if (snapshot.triggerMode) parts.push(`${label(triggerModeLabels, snapshot.triggerMode)}生效`);
  if (snapshot.durationSeconds) parts.push(`需持续 ${snapshot.durationSeconds} 秒`);
  return parts.length ? `${parts.join('，')}。` : '规则快照无阈值字段。';
}

/** 阈值单列一行，和"触发数值"左右对照，看到事件时不用自己比对区间。 */
function thresholdText(snapshot: RuleSnapshot | null, unitCode: string | null): string {
  if (!snapshot) return '规则快照缺失';
  const unit = formatUnit(snapshot.unitCode ?? unitCode);
  const bounds: string[] = [];
  if (snapshot.alarmUpper !== null) bounds.push(`上限 ${snapshot.alarmUpper}${unit}`);
  if (snapshot.alarmLower !== null) bounds.push(`下限 ${snapshot.alarmLower}${unit}`);
  return bounds.length ? `${bounds.join('，')}（超出即报警）` : '该规则未设置报警阈值';
}

/** PT1M → 1 分钟。ISO-8601 时长直接显示给业务人员没有意义。 */
function durationText(value: unknown): string {
  if (typeof value !== 'string') return '—';
  const match = /^PT(\d+)([SMH])$/.exec(value);
  if (!match) return value;
  const unit = match[2] === 'S' ? '秒' : match[2] === 'M' ? '分钟' : '小时';
  return `${match[1]} ${unit}`;
}

const referenceKeyLabels: Record<string, string> = {
  type: '采集方式', window: '统计窗口', sampleCount: '参与计算采样点数',
  recordId: '读数编号', sourceSystem: '数据来源',
  operator: '补录人', reason: '补录原因',
};
const referenceTypeLabels: Record<string, string> = {
  REALTIME: '实时采集', HISTORY: '历史回放', MANUAL: '人工补录', 'DEMO-LIVE': '模拟采集',
};

/** 来源码单独取一次：列表用 sourceType，详情只有 sourceReference，两处要给出同一个结论。 */
function sourceTypeOf(reference: unknown): string | null {
  if (!reference || typeof reference !== 'object' || Array.isArray(reference)) return null;
  const {type, sourceSystem} = reference as Record<string, unknown>;
  if (sourceSystem === 'DEMO-LIVE') return sourceSystem;
  return typeof type === 'string' ? type : null;
}

/** 来源引用由后端原样保存，前端翻成人话；未知字段原样保留，不丢信息。 */
function referenceText(value: unknown): string {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return '—';
  const parts: string[] = [];
  for (const [key, raw] of Object.entries(value as Record<string, unknown>)) {
    const name = referenceKeyLabels[key] ?? key;
    const text = key === 'type' || key === 'sourceSystem' ? label(referenceTypeLabels, String(raw), String(raw))
      : key === 'window' ? durationText(raw) : String(raw);
    parts.push(`${name} ${text}`);
  }
  return parts.length ? parts.join('，') : '—';
}

/** 当前待处理 / 历史事件两个视图：已知悉的事件转入历史，不再出现在当前待处理列表。 */
type AlertScope = 'CURRENT' | 'HISTORY';

export function AlertsTab({onRepairRequest}: {onRepairRequest?: (handoff: RepairHandoff) => void}) {
  const [scope, setScope] = useState<AlertScope>('CURRENT');
  const [eventState, setEventState] = useState('');
  const [handlingState, setHandlingState] = useState('');
  const [equipmentId, setEquipmentId] = useState('');
  const [sort, setSort] = useState<AlertEventSort>('TIME');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [items, setItems] = useState<AlertEventItem[] | null>(null);
  const [total, setTotal] = useState(0);
  const [listError, setListError] = useState<string | null>(null);
  const [listLoading, setListLoading] = useState(true);

  const [selectedId, setSelectedId] = useState<string | null>(null);
  const selectedEvent = useRef<string | null>(null);
  const listRequest = useRef(0);
  const detailRequest = useRef(0);
  const detailPanel = useRef<HTMLElement>(null);
  const [detail, setDetail] = useState<AlertEventDetail | null>(null);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);

  const [operator, setOperator] = useOperatorName();
  const [action, setAction] = useState('ACKNOWLEDGED');
  const [reason, setReason] = useState('');
  const [feedback, setFeedback] = useState<Feedback>(null);
  const [submitting, setSubmitting] = useState(false);

  const [history, setHistory] = useState<HandlingRecordItem[] | null>(null);
  const [historyOrders, setHistoryOrders] = useState<RepairTraceItem[]>([]);
  const [historyTotal, setHistoryTotal] = useState(0);
  const [historyFor, setHistoryFor] = useState<string | null>(null);

  /* ---- 人工补录（S1-A05）：允许人补，但来源固定标 MANUAL，列表标签区分 ---- */
  const [manualOpen, setManualOpen] = useState(false);
  const [manualEquipmentId, setManualEquipmentId] = useState('');
  const [manualSensorId, setManualSensorId] = useState('');
  const [manualParameterId, setManualParameterId] = useState('');
  const [manualValue, setManualValue] = useState('');
  const [manualStartedAt, setManualStartedAt] = useState(() => localInputValue(-10));
  const [manualReason, setManualReason] = useState('');
  const [manualSensors, setManualSensors] = useState<SensorSummary[]>([]);
  const [manualSensorsLoading, setManualSensorsLoading] = useState(false);
  const [manualParameters, setManualParameters] = useState<SensorParameterSummary[]>([]);
  const [manualSubmitting, setManualSubmitting] = useState(false);
  const [manualFeedback, setManualFeedback] = useState<Feedback>(null);

  useEffect(() => {
    setManualSensorId(''); setManualParameterId(''); setManualParameters([]);
    if (!manualOpen || !manualEquipmentId) { setManualSensors([]); setManualSensorsLoading(false); return; }
    let alive = true;
    setManualSensorsLoading(true);
    void api.sensors({equipmentId: manualEquipmentId, enabled: true, pageSize: 100})
      .then(result => { if (alive) setManualSensors(result.data.items); })
      .catch(() => { if (alive) setManualSensors([]); })
      .finally(() => { if (alive) setManualSensorsLoading(false); });
    return () => { alive = false; };
  }, [manualOpen, manualEquipmentId]);

  useEffect(() => {
    setManualParameterId('');
    if (!manualSensorId) { setManualParameters([]); return; }
    let alive = true;
    void api.sensorParameters(manualSensorId, 1, 50)
      .then(result => {
        if (!alive) return;
        const rows = result.data.items;
        setManualParameters(rows);
        // 一个测点通常只有一个参数，省掉一次点击
        if (rows.length === 1) setManualParameterId(rows[0].parameterId);
      })
      .catch(() => { if (alive) setManualParameters([]); });
    return () => { alive = false; };
  }, [manualSensorId]);

  const manualParameter = manualParameters.find(item => item.parameterId === manualParameterId) ?? null;
  /** 单位跟着参数走，取参数定义里的单位；没有参数就没有单位可言。 */
  const manualUnit = manualParameter ? formatUnit(manualParameter.unitCode) : '';
  /** 设备选好了、也查完了、确实一个测点都没有——这时补录走不通，得另给出路。 */
  const manualNoSensor = Boolean(manualEquipmentId) && !manualSensorsLoading && manualSensors.length === 0;

  const loadList = useCallback(async (targetPage = page, targetSize = pageSize) => {
    const request = ++listRequest.current;
    setListLoading(true);
    try {
      const data = await maintenanceApi.alertEvents({
        scope,
        eventState: eventState || undefined,
        handlingState: handlingState || undefined,
        equipmentId: equipmentId || undefined,
        sort,
      }, targetPage, targetSize);
      if (request !== listRequest.current) return;
      if (!data.items.some(item => item.eventId === selectedEvent.current)) {
        detailRequest.current++;
        selectedEvent.current = null;
        setSelectedId(null);
        setDetail(null);
        setDetailError(null);
        setDetailLoading(false);
      }
      // 页码越界（例如筛掉后当前页空了）时回到最后一页，避免空白列表
      if (data.items.length === 0 && targetPage > 1 && data.total > 0) {
        const lastPage = Math.max(1, Math.ceil(data.total / targetSize));
        if (lastPage !== targetPage) { setPage(lastPage); return; }
      }
      setItems(data.items);
      setTotal(data.total);
      setListError(null);
    } catch (error) {
      if (request !== listRequest.current) return;
      setListError(error instanceof MaintenanceApiError ? error.message : '读取失败，请重试。');
    } finally {
      if (request === listRequest.current) setListLoading(false);
    }
  }, [scope, eventState, handlingState, equipmentId, sort, page, pageSize]);

  useEffect(() => { void loadList(); }, [loadList]);
  // 外部新增的事件/处理动作 15 秒内自动刷新，切回页面时也立即刷新，无需手动点「刷新」。
  useAutoRefresh(() => loadList());

  /** 处理历史包含人工记录与报修工单两条线：只查人工记录的话，靠工单闭环的事件会显示 0 条。 */
  const loadHistory = useCallback(async (eventId: string) => {
    try {
      const data = await maintenanceApi.handlingRecords(eventId, 1, 50);
      setHistory(data.items);
      setHistoryOrders(data.orders ?? []);
      setHistoryTotal(data.total);
      setHistoryFor(eventId);
    } catch (error) {
      setFeedback({kind: 'error', text: error instanceof MaintenanceApiError ? error.message : '读取失败，请重试。'});
    }
  }, []);

  const openDetail = useCallback(async (eventId: string) => {
    const request = ++detailRequest.current;
    if (selectedEvent.current !== eventId) {
      setAction('ACKNOWLEDGED');
      setReason('');
      setFeedback(null);
    }
    selectedEvent.current = eventId;
    setSelectedId(eventId);
    setDetail(null);
    setDetailLoading(true);
    setDetailError(null);
    try {
      const result = await maintenanceApi.alertEvent(eventId);
      if (request !== detailRequest.current) return;
      setDetail(result);
      setHistory(null);
      setHistoryOrders([]);
      setHistoryFor(null);
      // 打开即带出处理历史：已结束的事件已经不能再操作，历史是唯一能看到闭环过程的入口。
      await loadHistory(eventId);
    } catch (error) {
      if (request !== detailRequest.current) return;
      setDetail(null);
      setDetailError(error instanceof MaintenanceApiError ? error.message : '读取失败，请重试。');
    } finally {
      if (request === detailRequest.current) setDetailLoading(false);
    }
  }, [loadHistory]);

  useEffect(() => {
    const first = items?.[0];
    if (first && !listLoading && !listError && !selectedEvent.current) void openDetail(first.eventId);
  }, [items, listLoading, listError, openDetail]);

  const submitHandling = useCallback(async () => {
    if (!detail) return;
    if (!operator.trim()) { setFeedback({kind: 'error', text: '请填写经办人（项目暂无登录用户，需手工署名）。'}); return; }
    if (!reason.trim()) { setFeedback({kind: 'error', text: '请填写处理原因（接口要求必填）。'}); return; }
    setSubmitting(true);
    try {
      const result = await maintenanceApi.addHandlingRecord(detail.eventId, {
        requestId: newRequestId(),
        operatorName: operator.trim(),
        expectedVersion: detail.version,
        action,
        reason: reason.trim(),
      });
      const ended = result.eventState === 'ACKNOWLEDGED' || result.endReason === 'ACKNOWLEDGED';
      setFeedback({
        kind: 'ok',
        text: `处理记录已保存（记录 ${result.handlingRecordId}），处理状态更新为「${label(handlingStateLabels, result.handlingState)}」`
          + (ended ? '；已知悉视为无需进一步处理，事件已结束并转入历史记录，之后仍可补充报修。' : '；事件仍为进行中，可继续等待恢复或补报修。'),
      });
      setReason('');
      await Promise.all([loadList(), openDetail(detail.eventId)]);
      void loadHistory(detail.eventId);
    } catch (error) {
      if (error instanceof MaintenanceApiError && error.code === 'VERSION_CONFLICT') {
        setFeedback({kind: 'error', text: `${error.message} 这条事件刚被别人处理过，请重新选择后再试。`});
        await loadList();
      } else {
        setFeedback({kind: 'error', text: error instanceof MaintenanceApiError ? error.message : '提交失败，请重试。'});
      }
    } finally {
      setSubmitting(false);
    }
  }, [detail, reason, operator, action, loadList, openDetail, loadHistory]);

  const submitManual = useCallback(async () => {
    if (!manualSensorId || !manualParameterId) { setManualFeedback({kind: 'error', text: '请先选择测点与参数。'}); return; }
    if (!manualValue.trim()) { setManualFeedback({kind: 'error', text: '请填写现场看到的超限数值。'}); return; }
    if (!operator.trim()) { setManualFeedback({kind: 'error', text: '请填写补录人（项目暂无登录用户，需手工署名）。'}); return; }
    if (!manualReason.trim()) { setManualFeedback({kind: 'error', text: '请填写补录原因：说明这条异常为什么不是采集产生的。'}); return; }
    const startedAt = toOffsetIso(manualStartedAt);
    if (!startedAt) { setManualFeedback({kind: 'error', text: '异常起始时间格式不正确。'}); return; }

    setManualSubmitting(true);
    try {
      const created = await maintenanceApi.createAlertEvent({
        requestId: newRequestId(),
        sensorId: manualSensorId,
        parameterId: manualParameterId,
        triggerValue: manualValue.trim(),
        startedAt,
        reason: manualReason.trim(),
        operatorName: operator.trim(),
      });
      setManualFeedback({kind: 'ok', text: `已补录事件 #${created.eventId}，来源记为「人工补录」，可直接在下方处理或报修。`});
      setManualValue('');
      setManualReason('');
      await loadList(1);
      await openDetail(created.eventId);
    } catch (error) {
      // 同一参数只能有一条未结束事件：后端 409 的话把原话展示出来，别让用户反复试
      setManualFeedback({kind: 'error', text: error instanceof MaintenanceApiError ? error.message : '补录失败，请重试。'});
    } finally {
      setManualSubmitting(false);
    }
  }, [manualSensorId, manualParameterId, manualValue, manualStartedAt, manualReason, operator, loadList, openDetail]);

  const resetFilters = () => { setEventState(''); setHandlingState(''); setEquipmentId(''); setSort('TIME'); setPage(1); };
  const switchScope = (next: AlertScope) => { setScope(next); setEventState(''); setPage(1); };

  return <>
    {manualOpen && <section className="panel" aria-label="人工补录异常事件">
      <div className="panel-heading"><div><h2>人工补录异常事件<span className="panel-count">来源记为人工补录</span></h2><p>采集缺失、设备离线或现场口头报警时手工补录</p></div></div>
      <div className="ops-form">
        <div className="ops-form-row">
          <EquipmentSelect label="设备" value={manualEquipmentId} onChange={setManualEquipmentId} />
          <label className="select-field"><span>测点</span>
            <select value={manualSensorId} onChange={event => setManualSensorId(event.target.value)} disabled={!manualEquipmentId}>
              <option value="">{manualEquipmentId ? (manualSensorsLoading ? '读取中…' : (manualSensors.length ? '请选择测点' : '该设备未配置测点')) : '先选设备'}</option>
              {manualSensors.map(sensor => <option value={sensor.sensorId} key={sensor.sensorId}>{sensor.sensorCode} {sensor.name}</option>)}
            </select></label>
          <label className="select-field"><span>参数</span>
            <select value={manualParameterId} onChange={event => setManualParameterId(event.target.value)} disabled={!manualSensorId}>
              <option value="">{manualSensorId ? '请选择参数' : '先选测点'}</option>
              {manualParameters.map(parameter => <option value={parameter.parameterId} key={parameter.parameterId}>{parameter.name}</option>)}
            </select></label>
        </div>
        {manualNoSensor && <p className="ops-feedback-hint" role="status">
          该设备还没有配置测点，补录不了参数异常——事件必须挂在具体参数上。
          {onRepairRequest
            ? <>如果是设备整体故障、不是某个参数超限，<button type="button" className="link-button"
                onClick={() => onRepairRequest({sourceType: 'MANUAL', sourceId: '', equipmentId: manualEquipmentId, summary: '人工上报 · 设备无测点'})}>直接建维修工单</button>，建单不需要测点。</>
            : <>设备整体故障请到「维修工单」页签人工上报，建单不需要测点。</>}
        </p>}
        <div className="ops-form-row">
          <label className="select-field" title="单位取自参数定义，不需要手动填写">
            <span>超限数值{manualUnit ? `（${manualUnit}）` : ''}</span>
            <input value={manualValue} onChange={event => setManualValue(event.target.value)} inputMode="decimal" size={12}
              placeholder={manualUnit ? `例如 97.2${manualUnit}` : '例如 97.2'} /></label>
          <label className="select-field"><span>异常起始时间</span>
            <input type="datetime-local" value={manualStartedAt} onChange={event => setManualStartedAt(event.target.value)} max={localInputValue()} /></label>
          <label className="select-field"><span>补录人</span>
            <input value={operator} onChange={event => setOperator(event.target.value)} size={8} placeholder="请填写姓名" /></label>
        </div>
        <label className="ops-text-field"><span>补录原因（必填）</span>
          <textarea rows={2} value={manualReason} onChange={event => setManualReason(event.target.value)}
            placeholder="例如：采集器离线，当班巡检用便携表测得 97.2℃，已口头通知班组" /></label>
        <div className="ops-form-actions">
          <button className="button button-primary" type="button" onClick={() => void submitManual()} disabled={manualSubmitting}>{manualSubmitting ? '提交中…' : '保存补录'}</button>
          <button className="button" type="button" onClick={() => {setManualOpen(false); setManualFeedback(null);}} disabled={manualSubmitting}>收起</button>
        </div>
        {manualFeedback && <p className={manualFeedback.kind === 'ok' ? 'ops-feedback-ok' : 'ops-feedback-error'} role={manualFeedback.kind === 'ok' ? 'status' : 'alert'}>{manualFeedback.text}</p>}
      </div>
    </section>}

      <div className="alert-scope-tabs" role="tablist" aria-label="异常事件视图">
        <button type="button" role="tab" aria-selected={scope === 'CURRENT'}
          className={scope === 'CURRENT' ? 'is-active' : ''} onClick={() => switchScope('CURRENT')}>
          当前待处理</button>
        <button type="button" role="tab" aria-selected={scope === 'HISTORY'}
          className={scope === 'HISTORY' ? 'is-active' : ''} onClick={() => switchScope('HISTORY')}>
          历史异常事件</button>
      </div>
      <div className="filters alert-filterbar">
        {scope === 'CURRENT' && <label className="select-field"><span>事件状态</span>
          <select value={eventState} onChange={event => {setEventState(event.target.value); setPage(1);}}>
            <option value="">全部状态</option>
            <option value="ONGOING">进行中</option>
          </select></label>}
        {scope === 'HISTORY' && <label className="select-field"><span>结束方式</span>
          <select value={eventState} onChange={event => {setEventState(event.target.value); setPage(1);}}>
            <option value="">全部</option>
            <option value="RECOVERED">已恢复结束</option>
            <option value="ACKNOWLEDGED">已知悉结束</option>
            <option value="ENDED">已结束（维修/规则）</option>
          </select></label>}
        <label className="select-field"><span>处理状态</span>
          <select value={handlingState} onChange={event => {setHandlingState(event.target.value); setPage(1);}}>
            <option value="">全部状态</option>
            {Object.entries(handlingStateLabels).map(([value, text]) => <option value={value} key={value}>{text}</option>)}
          </select></label>
        <EquipmentSelect label="设备" value={equipmentId} onChange={next => {setEquipmentId(next); setPage(1);}} allowEmpty emptyLabel="全部设备" />
        <label className="select-field"><span>排序</span>
          <select value={sort} onChange={event => {setSort(event.target.value as AlertEventSort); setPage(1);}}>
            <option value="TIME">按触发时间</option>
            <option value="PRIORITY">按处理优先级</option>
          </select></label>
        <button className="reset-filter" type="button" onClick={resetFilters}>清除筛选</button>
        <button className="button" type="button" onClick={() => {setManualOpen(open => !open); setManualFeedback(null);}}>{manualOpen ? '收起补录' : '人工补录事件'}</button>
        <button className="button" type="button" onClick={() => void loadList(page, pageSize)} disabled={listLoading}>{listLoading ? '刷新中…' : '刷新'}</button>
      </div>
    <div className="asset-summary alert-summary" aria-label="筛选结果统计">
      <span><Icon name="operations" size={16}/>匹配事件 <b>{items && !listError ? total : '—'}</b></span>
      <span><Icon name="alert" size={16}/>本页紧急 <b>{!listError && items ? items.filter(item => item.priority === 'URGENT').length : '—'}</b></span>
      <span><Icon name="clock" size={16}/>本页等待维修 <b>{!listError && items ? items.filter(item => item.repairState === 'WAITING_REPAIR').length : '—'}</b></span>
    </div>
    <div className="alert-workbench">
    <section className="panel alert-index" aria-label="异常事件列表">
      <div className="panel-heading"><div><h2>异常事件提醒<span className="panel-count">{items ? `${total} 条` : '等待读取'}</span></h2><p>一次持续异常只记一条</p></div></div>
      {listError ? <div className="state-error" role="alert"><div className="state-icon"><Icon name="alert" size={24} /></div><div><h3>暂时无法读取异常事件</h3><p>{listError}</p></div><button className="button" type="button" onClick={() => void loadList()} disabled={listLoading}>重试读取</button></div>
        : listLoading && !items ? <div className="loading-state" role="status"><span className="spinner" /><span>正在读取异常事件…</span></div>
        : items && items.length === 0 ? <div className="empty-state" role="status"><div className="empty-icon"><Icon name="operations" size={30} /></div>
            <h3>{scope === 'CURRENT' ? '当前没有待处理的异常事件' : '暂无历史异常事件'}</h3>
            <p>{scope === 'CURRENT' ? '该筛选条件下没有进行中的事件；已结束或已知悉的事件在「历史异常事件」里。' : '该筛选条件下未查询到事件记录。'}</p></div>
        : items && <div className="alert-cards" aria-label="异常事件目录">
            {items.map(item => <button key={item.eventId} type="button" className="alert-card"
              data-priority={item.priority} aria-pressed={selectedId === item.eventId}
              disabled={submitting}
              onClick={() => {
                void openDetail(item.eventId);
                if (window.matchMedia('(max-width: 900px)').matches) detailPanel.current?.scrollIntoView({block: 'start'});
              }}>
              <span className="alert-card-line"><strong>{item.equipmentName}</strong>
                <span className={`ops-tag ${priorityTagClass(item.priority)}`}>{label(priorityLabels, item.priority)}</span></span>
              <span className="alert-reading"><span>{item.sensorCode} · {parameterText(item.parameterCode, item.parameterName)}</span>
                <b>{item.triggerValue != null ? formatReading(item.triggerValue) + ' ' + formatUnit(item.unitCode) : '暂无数值'}</b></span>
              <span className="alert-statuses"><Tag value={item.eventState} map={eventStateLabels} />
                <ProcessingTag repairState={item.repairState} handlingState={item.handlingState} />
                {item.repairOrderStatuses?.length
                  ? (() => {
                      // 有未结工单才报工单状态；都已结束就不再重复显示「已结束」。
                      const open = item.repairOrderStatuses.find(status => status !== 'COMPLETED' && status !== 'CLOSED');
                      return open ? <span>{label(orderStatusLabels, open)}</span> : null;
                    })()
                  : '未报修'}</span>
              <span className="alert-card-meta">#{item.eventId} · {label(eventSourceLabels, item.sourceSystem === 'DEMO-LIVE' ? item.sourceSystem : item.sourceType, '—')}<time>{formatTime(item.startedAt)}</time></span>
            </button>)}
          </div>}
      {items && items.length > 0 && <Pager page={page} pageSize={pageSize} total={total} unit="条"
        onPage={next => setPage(next)} onPageSize={size => {setPageSize(size); setPage(1);}} />}
    </section>

    <div className="alert-detail-stack">
      <section ref={detailPanel} className="panel" aria-label="事件详情">
        <div className="panel-heading"><div><h2>事件详情</h2></div></div>
        {detailLoading ? <div className="loading-state"><span className="spinner" /><span>正在读取详情…</span></div>
          : detailError ? <div className="state-error" role="alert"><div className="state-icon"><Icon name="alert" size={24} /></div><div><h3>无法读取事件详情</h3><p>{detailError}</p></div></div>
          : detail ? <div className="ops-detail">
            <header className="alert-identity">
              <span><Icon name="alert" size={21}/></span>
              <div><h3>{detail.equipmentName}</h3><p>{detail.sensorCode} · {parameterText(detail.parameterCode, detail.parameterName)}</p></div>
            </header>
            <dl className="alert-evidence">
              <div><dt>触发数值</dt><dd><strong>{formatReading(detail.triggerValue)}</strong> {formatUnit(detail.unitCode)}</dd></div>
              <div><dt>报警阈值</dt><dd>{thresholdText(detail.ruleSnapshot, detail.unitCode)}</dd></div>
            </dl>
            <dl>
              <div><dt>当前状态</dt><dd>
                <span className={`ops-tag ${priorityTagClass(detail.priority)}`}>优先级 {label(priorityLabels, detail.priority)}</span>
                <Tag value={detail.eventState} map={eventStateLabels} />
                <ProcessingTag repairState={detail.repairState} handlingState={detail.handlingState} />
              </dd></div>
              <div><dt>触发时间</dt><dd>{formatTime(detail.triggeredAt)}</dd></div>
              <div><dt>开始 / 恢复 / 结束</dt><dd>{formatTime(detail.startedAt)} / {formatTime(detail.recoveredAt)} / {formatTime(detail.endedAt)}</dd></div>
              <div><dt>结束原因</dt><dd>{label(endReasonLabels, detail.endReason)}</dd></div>
              <div><dt>命中规则<Tip text={detail.ruleSnapshot
                ? `触发时用的是第 ${detail.ruleSnapshot.ruleVersion} 版阈值规则；之后规则怎么改都不影响本事件的判断依据。`
                : undefined} /></dt><dd>{detail.ruleSnapshot ? ruleText(detail.ruleSnapshot) : '规则快照缺失'}</dd></div>
              {detail.ruleSnapshot?.reason && <div><dt>规则调整依据</dt><dd>{detail.ruleSnapshot.reason}</dd></div>}
              <div><dt>事件来源</dt><dd>
                <span className={`ops-tag ${sourceTypeOf(detail.sourceReference) === 'MANUAL' ? 'ops-tag-amber' : 'ops-tag-gray'}`}>
                  {label(eventSourceLabels, sourceTypeOf(detail.sourceReference), '—')}
                </span>
              </dd></div>
              <div><dt>读数来源</dt><dd>{referenceText(detail.sourceReference)}</dd></div>
              <div><dt>关联工单</dt><dd>{detail.repairOrders.length
                ? detail.repairOrders.map(order => `${order.orderNo}（${label(orderStatusLabels, order.status)}）`).join('、')
                : <span className="missing-value">尚未报修</span>}</dd></div>
            </dl>
            <div className="ops-form-actions">
              {/* 还没有报修、或工单已结束（含已结束工单）的事件仍可补充报修；已有未结工单则按钮不出现，避免重复建单。 */}
              {onRepairRequest && !detail.repairOrders.some(order => order.status !== 'COMPLETED' && order.status !== 'CLOSED')
                && <button className="button button-primary" type="button"
                onClick={() => onRepairRequest({
                  sourceType: 'ALERT_EVENT', sourceId: detail.eventId, equipmentId: detail.equipmentId,
                  summary: `事件 #${detail.eventId}｜${detail.equipmentName}｜${formatReading(detail.triggerValue)}${formatUnit(detail.unitCode)}｜${formatTime(detail.triggeredAt)}`,
                })}>
                {detail.repairOrders.length > 0 ? '补充报修工单' : '就此事件报修'}
              </button>}
              <button className="button" type="button" onClick={() => void loadHistory(detail.eventId)}>刷新处理历史</button>
            </div>
          </div>
          : <div className="empty-state"><div className="empty-icon"><Icon name="operations" size={30} /></div><h3>尚未选择事件</h3><p>选择异常事件卡片，查看触发数值与当时的报警阈值。</p></div>}
      </section>

      {detail && <section className="panel" aria-label="人工处理">
        <div className="panel-heading"><div><h2>人工处理</h2><p>对告警表态，不改设备与工单</p></div></div>
        {detail.eventState !== 'ONGOING'
          ? <div className="ops-detail"><p className="ops-feedback-hint">
              该事件已结束（{label(endReasonLabels, detail.endReason)}，{formatTime(detail.endedAt)}），
              处理流程已关闭，不能再登记人工处理。
              {detail.eventState === 'ACKNOWLEDGED'
                ? '已知悉视为无需进一步处理，事件已转入「历史异常事件」；如之后需要，仍可就此事件补充报修工单。'
                : ''}
              处置过程见下方「处理历史」。
            </p></div>
          : <div className="ops-form">
            <p className="ops-form-context">事件 <strong>#{detail.eventId}</strong> · {detail.equipmentName}</p>
            {detail.repairOrders.some(order => order.status !== 'COMPLETED' && order.status !== 'CLOSED') &&
              <p className="ops-feedback-hint">该事件已报修，工单正在流程中；<strong>有未结工单时不能直接「已知悉」结束</strong>——
                请等工单走完，或改用「暂不报修」留痕。工单走完后这里点「已知悉」即可结束并转入历史。</p>}
            <div className="ops-form-row">
              <label className="select-field"><span>处理动作</span>
                <select value={action} onChange={event => setAction(event.target.value)}>
                  <option value="ACKNOWLEDGED">已知悉（视为无需进一步处理，事件结束）</option>
                  <option value="DEFER_REPAIR">暂不报修（保留事件，可后续补报修）</option>
                </select></label>
              <label className="select-field"><span>经办人</span>
                <input value={operator} onChange={event => setOperator(event.target.value)} size={8} placeholder="请填写姓名" /></label>
            </div>
            <label className="ops-text-field"><span>处理原因（必填）</span>
              <textarea rows={3} value={reason} onChange={event => setReason(event.target.value)} placeholder="例如：已通知当班班组现场确认" /></label>
            <div className="ops-form-actions">
              <button className="button button-primary" type="button" onClick={() => void submitHandling()} disabled={submitting}>{submitting ? '提交中…' : '提交处理记录'}</button>
            </div>
            {feedback && <p className={feedback.kind === 'ok' ? 'ops-feedback-ok' : 'ops-feedback-error'} role={feedback.kind === 'ok' ? 'status' : 'alert'}>{feedback.text}</p>}
          </div>}
        {historyFor === detail.eventId && history && <div className="ops-history">
          <h3>处理历史（工单 {historyOrders.length} 张 · 人工记录 {history.length} 条{historyTotal > history.length ? `，仅显示前 ${history.length} 条` : ''}）</h3>
          {historyOrders.length > 0 && <div className="ops-history-orders">
            {historyOrders.map(order => <div className="ops-history-order" key={order.repairOrderId}>
              <div><strong>{order.orderNo}</strong> <Tag value={order.status} map={orderStatusLabels} /></div>
              <p>
                报修 {order.reporterName || '—'} · {order.reportedAt ? formatTime(order.reportedAt) : '—'}
                {order.completedAt ? ` → 完成 ${formatTime(order.completedAt)}` : ' → 尚未结束'}
              </p>
            </div>)}
          </div>}
          {history.length > 0 && <div className="ops-history-orders" style={{marginTop: historyOrders.length ? 8 : 0}}>
            {history.map(record => <div className="ops-history-order" key={record.handlingRecordId}>
              <div><Tag value={record.action} map={handlingStateLabels} /></div>
              <p>{record.reason}</p>
              <p className="missing-value">{record.operatorName} · {formatTime(record.recordedAt)}</p>
            </div>)}
          </div>}
          {history.length === 0 && historyOrders.length === 0 &&
            <p className="missing-value">该事件既没有人工处理记录，也没有报修工单。</p>}
        </div>}
      </section>}
    </div>
    </div>
  </>;
}
