import {useCallback, useState} from 'react';
import {fetchDayCapacity, newRequestId, postProduction} from '../../lib/productionApi';
import {useResource} from '../../lib/useResource';
import {SaveFeedback, errorFeedback} from './shared';
import {Dialog} from './Dialog';

import {ProductSelect} from './ProductSelect';

import {businessDate as today} from '../../lib/businessDate';

/** 从欠产任务一键补产时带过来的预填值。 */
export interface UnplannedPrefill {
  materialId: string;
  workshopId: string;
  plannedTon: string;
  reason: string;
  /** 说明这次补产是为哪个任务的缺口，显示在表单上方。 */
  hint: string;
  /** 被补的原任务：补产入库后，合格量会自动并入原任务，原任务差额核销。 */
  sourceTaskId?: string;
}

/**
 * 新建计划外生产任务（会议第 3 条）。
 *
 * <p>计划外不再是「补录一条记录」，而是先立任务、再按任务登记称重：
 * 有任务号、有计划量、能和计划内任务一起参与产能与完成率统计。</p>
 *
 * <p>任务列表里差额为负时可以带 {@link UnplannedPrefill} 打开，直接补这次缺口。</p>
 */
export function UnplannedTaskPanel({onClose, onSaved, prefill}:
  {onClose: () => void; onSaved: (message: string) => void; prefill?: UnplannedPrefill}) {
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<SaveFeedback | null>(null);
  const [workshopId, setWorkshopId] = useState(prefill?.workshopId ?? '1');
  const [productionDate, setProductionDate] = useState(today());
  const [planned, setPlanned] = useState(prefill?.plannedTon ?? '');

  // 填表时就查当日占用：已经排了多少、上限多少、还剩多少，避免提交后才发现超产能。
  const loadCapacity = useCallback((signal: AbortSignal) =>
    fetchDayCapacity(workshopId, productionDate, signal), [workshopId, productionDate]);
  const capacity = useResource(loadCapacity);
  const remaining = capacity.data?.remainingTon == null ? null : Number(capacity.data.remainingTon);
  const plannedNumber = Number(planned || 0);
  const overCapacity = remaining != null && plannedNumber > remaining + 0.0005;

  return <Dialog title="新建计划外任务" width={980}
    onClose={onClose}>
    {prefill && <div style={{margin: '14px 23px 10px', padding: '8px 12px', borderRadius: 5,
      background: '#f2f7ef', border: '1px solid #d9e6d2', fontSize: 12, color: '#2f6b3a'}}>
      按「{prefill.hint}」预填了车间与计划量，日期和数量都可以改。
    </div>}
    {feedback && <div style={{padding: '0 23px 10px'}}><SaveFeedback feedback={feedback}/></div>}
    <div style={{padding: '0 23px 10px', fontSize: 12, display: 'flex', gap: 16,
      flexWrap: 'wrap', alignItems: 'baseline'}}>
      {capacity.loading && <span style={{color: '#7a8570'}}>正在读取当日产能…</span>}
      {capacity.error && <span style={{color: '#b4553f'}}>产能读取失败：{capacity.error}</span>}
      {capacity.data && <>
        <span style={{color: '#7a8570'}}>计划外任务可排在今天或之后，按所选日期校验产能</span>
        <span>当日已排产 <b style={{fontVariantNumeric: 'tabular-nums'}}>
          {capacity.data.plannedTon}</b> 吨</span>
        <span>产能上限 <b style={{fontVariantNumeric: 'tabular-nums'}}>
          {capacity.data.capacityTon ?? '未配置'}</b> 吨</span>
        <span style={{color: overCapacity ? '#b4553f' : '#2f6b3a'}}>
          剩余可排 <b style={{fontVariantNumeric: 'tabular-nums'}}>
            {capacity.data.remainingTon ?? '—'}</b> 吨</span>
        {overCapacity && <span style={{color: '#b4553f'}}>
          本次 {planned} 吨超出剩余量，提交会被拒绝</span>}
      </>}
    </div>
    <form className="ops-form" style={{paddingTop: 8}} onSubmit={async event => {
      event.preventDefault();
      const data = new FormData(event.currentTarget);
      const productionDate = String(data.get('productionDate') ?? '').trim();
      const planned = String(data.get('plannedQualifiedTon') ?? '').trim();
      const reason = String(data.get('reason') ?? '').trim();
      if (!productionDate || !planned || !reason) {
        setFeedback({ok: false, message: '请填写日期、计划量与原因。'});
        return;
      }
      if (productionDate < today()) {
        setFeedback({ok: false, message: '计划外任务只能选今天或之后的日期；补录已发生的生产请用「历史补录」。'});
        return;
      }
      setBusy(true); setFeedback(null);
      try {
        const result = await postProduction('/api/v1/production/unplanned-tasks', {
          requestId: newRequestId(),
          workshopId,
          materialId: String(data.get('materialId')),
          productionDate,
          plannedQualifiedTon: planned,
          reason,
          ...(prefill?.sourceTaskId ? {sourceTaskId: prefill.sourceTaskId} : {}),
          operatorName: String(data.get('operatorName') ?? '').trim() || '系统管理员',
        }) as Record<string, unknown> | null;
        setFeedback({ok: true, message: `已建任务 ${result?.['taskId'] ?? ''}：`
          + `当日已排产 ${result?.['workshopDayPlannedTon'] ?? '—'} 吨，`
          + `产能上限 ${result?.['dailyCapacityTon'] ?? '未配置'} 吨。`});
        onSaved('已新建计划外任务。');
      } catch (requestError) {
        setFeedback(errorFeedback(requestError));
      } finally {
        setBusy(false);
      }
    }}>
      <div className="ops-form-row">
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>车间</span>
          <select value={workshopId} onChange={event => setWorkshopId(event.target.value)}>
            <option value="1">车间1 · 铜杆</option>
            <option value="2">车间2 · 铜丝</option>
          </select>
        </label>
        <ProductSelect workshopId={workshopId} initialId={prefill?.materialId}/>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>生产日期</span>
          <input name="productionDate" type="date" required value={productionDate} min={today()}
            onChange={event => setProductionDate(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>计划合格量（吨）</span>
          <input name="plannedQualifiedTon" required placeholder="如 2.000" value={planned}
            onChange={event => setPlanned(event.target.value)}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px', width: 120}}/>
          {overCapacity && <span style={{fontSize: 11, color: '#b4553f'}}>
            超出当日剩余 {capacity.data?.remainingTon} 吨</span>}
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>原因</span>
          <input name="reason" required defaultValue={prefill?.reason ?? ''}
            placeholder="如订单临时追加"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px', minWidth: 180}}/>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>经办人</span>
          <input name="operatorName" placeholder="默认系统管理员"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
      </div>
      <div className="ops-form-actions">
        <button type="submit" className="button button-primary" disabled={busy}>
          {busy ? '提交中…' : '建立任务'}</button>
      </div>
    </form>
  </Dialog>;
}
