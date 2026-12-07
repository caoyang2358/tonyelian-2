import {useCallback, useState} from 'react';
import {useResource} from '../../lib/useResource';
import {fetchRecords, RECORD_TYPE_LABELS, type RecordType} from '../../lib/productionApi';
import {workshopName} from './shared';
import {UnplannedPanel} from './UnplannedPanel';
import {UnplannedTaskPanel, type UnplannedPrefill} from './UnplannedTaskPanel';

export function UnplannedTab({prefill, clearPrefill}: {prefill?: UnplannedPrefill; clearPrefill: () => void}) {
  const [unplannedTaskOpen, setUnplannedTaskOpen] = useState(Boolean(prefill));
  const [unplannedOpen, setUnplannedOpen] = useState(false);
  const [page, setPage] = useState(1);
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [workshopId, setWorkshop] = useState('');
  const load = useCallback((signal: AbortSignal) => fetchRecords({
    actualFrom: from || undefined, actualTo: to || undefined, workshopId: workshopId || undefined,
    source: 'UNPLANNED', page,
  }, signal), [from, to, workshopId, page]);
  const unplanned = useResource(load);
  return (
    <section className="panel" aria-label="计划外生产">
      <div className="panel-heading"><div>
        <h2>计划外生产<small className="panel-count">{unplanned.data?.total ?? '—'} 条历史补录</small></h2>
      </div>
        <div style={{display: 'flex', gap: 8}}>
          <button type="button" className="button button-primary"
            onClick={() => {setUnplannedTaskOpen(value => !value); clearPrefill(); setUnplannedOpen(false);}}>
            {unplannedTaskOpen ? '收起任务表单' : '新建计划外任务'}</button>
          <button type="button" className="button"
            onClick={() => {setUnplannedOpen(value => !value); setUnplannedTaskOpen(false);}}>
            {unplannedOpen ? '收起补录' : '历史补录'}</button>
        </div>
      </div>
    {unplannedTaskOpen && <UnplannedTaskPanel key={prefill?.hint ?? 'manual'} prefill={prefill}
      onClose={() => setUnplannedTaskOpen(false)}
      onSaved={unplanned.reload}/>}
    {unplannedOpen && <UnplannedPanel onClose={() => setUnplannedOpen(false)}
      onSaved={() => {setUnplannedOpen(false); unplanned.reload();}}/>}
      <div className="filters">
        <label className="select-field">起始日<input type="date" value={from} max={to || undefined} onChange={e => {setFrom(e.target.value); setPage(1);}}/></label>
        <label className="select-field">截止日<input type="date" value={to} min={from || undefined} onChange={e => {setTo(e.target.value); setPage(1);}}/></label>
        <label className="select-field">车间<select value={workshopId} onChange={e => {setWorkshop(e.target.value); setPage(1);}}>
          <option value="">全部车间</option><option value="1">车间一</option><option value="2">车间二</option></select></label>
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
                    {item.reviewState === 'VOID' ? '作废' : item.pendingReview ? '待入库' : '已入库'}</span>}</td>
              <td><span className="ops-tag ops-tag-amber">计划外</span></td>
              <td>{item.operatorName || '—'}</td>
            </tr>)}
          {!unplanned.loading && !unplanned.error && !(unplanned.data?.items ?? []).length &&
            <tr><td colSpan={8}>该区间没有计划外生产记录。</td></tr>}
        </tbody>
      </table></div>
      {unplanned.data && unplanned.data.total > 20 && <div className="ops-pager">
        <button className="button" disabled={page === 1} onClick={() => setPage(page - 1)}>上一页</button>
        <span>第 {page} 页</span>
        <button className="button" disabled={page * 20 >= unplanned.data.total} onClick={() => setPage(page + 1)}>下一页</button>
      </div>}
    </section>
  );
}
