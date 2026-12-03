import {useState} from 'react';
import {newRequestId, postProduction} from '../../lib/productionApi';
import {SaveFeedback, errorFeedback} from './shared';

const today = () => new Date().toLocaleDateString('sv-SE', {timeZone: 'Asia/Shanghai'});

/**
 * 计划外生产补录：每次登记一条独立记录，供没有计划任务的实际生产补录使用。
 *
 * <p>已从「实际记录」页迁移到「生产任务」页：计划外的前提是没有计划任务，
 * 放在任务页才能和计划内任务一起看到「今天到底产了多少、缺口补在哪」。</p>
 */
export function UnplannedPanel({onClose, onSaved}: {onClose: () => void; onSaved: (message: string) => void}) {
  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<SaveFeedback | null>(null);
  // 产品自行选择，但只列出该车间的合法产出，保证不会选错。
  const [recordType, setRecordType] = useState('PLATE_INPUT');
  const [workshopId, setWorkshopId] = useState('1');
  const [materialId, setMaterialId] = useState('2');
  const typeOptions: [string, string][] = [
    ['PLATE_INPUT', '铜板投料（车间1）'], ['ROD_OUTPUT', '铜杆称重（车间1）'],
    ['ROD_HANDOVER', '接收铜杆（车间2 · 领取车间1交来的杆）'], ['WIRE_OUTPUT', '铜丝称重（车间2）'],
  ];
  const typeWorkshop: Record<string, '1' | '2'> = {
    PLATE_INPUT: '1', ROD_OUTPUT: '1', ROD_HANDOVER: '2', WIRE_OUTPUT: '2',
  };
  const productOptions: [string, string][] = workshopId === '1'
    ? [['2', '直径 8mm 铜杆']]
    : [['3', '直径 2.6mm 铜丝']];
  // 每个登记事项都填计划与实际，名称跟随事项；差额实时显示，和任务页口径一致。
  const [plannedTon, setPlannedTon] = useState('');
  const [actualTon, setActualTon] = useState('');
  const pairName = recordType === 'PLATE_INPUT' ? '投料量'
    : recordType === 'ROD_HANDOVER' ? '交出量' : '合格量';
  const variance = plannedTon.trim() && actualTon.trim()
    && Number.isFinite(Number(plannedTon)) && Number.isFinite(Number(actualTon))
    ? Number(actualTon) - Number(plannedTon) : null;

  return <section className="panel" aria-label="计划外生产补录">
    <div className="panel-heading"><div>
      <h2>补录计划外生产<small className="panel-count">来源统一标注「计划外」</small></h2>
    </div>
      <button type="button" className="button" onClick={onClose}>收起</button>
    </div>
    {feedback && <div style={{padding: '0 23px 10px'}}><SaveFeedback feedback={feedback}/></div>}
    <form className="ops-form" style={{paddingTop: 8}} onSubmit={async event => {
      event.preventDefault();
      const data = new FormData(event.currentTarget);
      const actualDate = String(data.get('actualDate') ?? '').trim();
      const quantity = actualTon.trim();
      const amount = String(data.get('materialAmountYuan') ?? '').trim();
      const userReason = String(data.get('reason') ?? '').trim();
      const orderId = String(data.get('orderId') ?? '').trim();
      const pickedWorkshop = String(data.get('workshopId') ?? workshopId);
      if (!actualDate || !userReason || !quantity) {
        setFeedback({ok: false, message: '请填写日期、实际数量与原因。'});
        return;
      }
      // 计划值没有独立字段，随原因一起留痕，便于事后对照。
      const reason = plannedTon.trim()
        ? `${userReason}（计划 ${plannedTon.trim()} 吨，实际 ${quantity} 吨）` : userReason;
      setBusy(true); setFeedback(null);
      const fact: Record<string, unknown> = {actualDate};
      if (recordType === 'PLATE_INPUT') {
        fact.inputQuantityTon = quantity;
        if (amount) fact.materialAmountYuan = amount;
      } else if (recordType === 'ROD_OUTPUT') {
        fact.qualifiedQuantityTon = quantity;
      } else if (recordType === 'ROD_HANDOVER') {
        fact.sentQuantityTon = quantity;
        fact.sentAt = `${actualDate}T08:00:00+08:00`;
        if (orderId) fact.orderId = orderId;
      } else if (recordType === 'WIRE_OUTPUT') {
        fact.qualifiedQuantityTon = quantity;
        fact.allocations = orderId ? [{orderId, quantityTon: quantity}] : [];
      }
      try {
        const result = await postProduction('/api/v1/production/unplanned-records', {
          requestId: newRequestId(),
          recordType, workshopId: pickedWorkshop, materialId,
          anchorActualDate: actualDate,
          operatorName: String(data.get('operatorName') ?? '').trim() || '系统管理员',
          reason, fact,
        }) as Record<string, unknown> | null;
        // 计划外同样受车间产能约束：超限时把提示带回页面，由补产人决定是否继续。
        const warning = result?.['capacityWarning'];
        const reviewTip = result?.['reviewTip'];
        setFeedback({ok: true, message: [
          '登记成功，来源已标注「计划外」。',
          reviewTip ? String(reviewTip) : '',
          warning ? String(warning) : '',
        ].filter(Boolean).join(' ')});
        onSaved('登记成功。');
      } catch (requestError) {
        setFeedback(errorFeedback(requestError));
      } finally {
        setBusy(false);
      }
    }}>
      <div className="ops-form-row">
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>登记事项</span>
          <select value={recordType} onChange={event => {
            const next = event.target.value;
            setRecordType(next);
            setPlannedTon(''); setActualTon('');
            const ws = typeWorkshop[next];
            if (ws) {setWorkshopId(ws); setMaterialId(ws === '1' ? '2' : '3');}
          }}>
            {typeOptions.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>产品</span>
          <select value={materialId} onChange={event => setMaterialId(event.target.value)}>
            {productOptions.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>发生日期</span>
          <input name="actualDate" type="date" required defaultValue={today()}
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>计划{pairName}（吨）</span>
          <input value={plannedTon} onChange={event => setPlannedTon(event.target.value)}
            placeholder="如 6.300"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>实际{pairName}（吨）</span>
          <input value={actualTon} onChange={event => setActualTon(event.target.value)} required
            placeholder="如 6.300"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        {variance != null && <span className={variance < 0 ? 'ops-tag ops-tag-amber' : 'ops-tag ops-tag-green'}
          style={{height: 36, display: 'inline-flex', alignItems: 'center'}}>
          差额 {variance > 0 ? '+' : ''}{variance.toFixed(3)} 吨</span>}
        {recordType === 'PLATE_INPUT' && <label className="select-field"
          style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>材料金额（元，可空）</span>
          <input name="materialAmountYuan" placeholder="这批铜板的总金额"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>}
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>关联订单（可空）</span>
          <input name="orderId"
            style={{height: 36, border: '1px solid #e1e7dc', borderRadius: 5, padding: '0 11px'}}/>
        </label>
        <label className="select-field" style={{flexDirection: 'column', alignItems: 'flex-start', gap: 4}}>
          <span>原因</span>
          <input name="reason" required placeholder="如补录当天实际发生的投料"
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
          {busy ? '保存中…' : '保存'}</button>
      </div>
    </form>
  </section>;
}
