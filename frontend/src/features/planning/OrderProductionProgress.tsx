import {useEffect, useState} from 'react';
import {planningApi} from './planningApi';
import type {OrderProgress, ProgressTask} from './planningApi';

const labels = {
  ROD_SUPPLY: '车间1 · Φ8 铜杆供料',
  ROD_OUTPUT: '车间1 · Φ8 铜杆直售',
  WIRE_OUTPUT: '车间2 · 成品铜丝',
} as const;

function dateRange(from: string | null, to: string | null) {
  return !from ? '尚无实际记录' : !to || from === to ? from : `${from} 至 ${to}`;
}

const sum = (values: string[]) => values.reduce((total, value) => total + Number(value), 0).toFixed(3);
const statuses: Record<string,string> = {PLANNED:'已计划', COMPLETED:'已结束', IN_PROGRESS:'进行中'};

function Stage({kind, tasks}: {kind: ProgressTask['kind']; tasks: ProgressTask[]}) {
  const supplying = kind === 'ROD_SUPPLY';
  const starts = tasks.flatMap(t => t.actualFrom ? [t.actualFrom] : []).sort();
  const ends = tasks.flatMap(t => t.actualTo ? [t.actualTo] : []).sort();
  const actual = tasks.flatMap(t => t.actualTon === null ? [] : [t.actualTon]);
  const actualLabel = supplying ? '已兑现供料量' : '本单归属合格量';
  return <article className="pl-progress-stage">
    <h5>{labels[kind]}</h5>
    <dl>
      <div><dt>计划生产日期</dt><dd>{dateRange(tasks[0].plannedDate, tasks[tasks.length-1].plannedDate)}</dd></div>
      <div><dt>{supplying ? '计划供料量' : '计划合格量'}</dt><dd>{sum(tasks.map(t => t.plannedTon))} 吨</dd></div>
      <div><dt>实际记录日期</dt><dd>{dateRange(starts[0] ?? null, ends[ends.length-1] ?? null)}</dd></div>
      <div><dt>{actualLabel}</dt><dd>{actual.length ? `${sum(actual)} 吨` : '待登记'}</dd></div>
    </dl>
    {supplying && <p>供料量只统计给本单的份额，实际记录日期来自对应的车间一任务。</p>}
    <details><summary>查看每日任务（{tasks.length} 项）</summary>
      <div className="pl-table-wrap"><table className="pl-table">
        <thead><tr><th>计划日期</th><th>产品</th><th>计划量</th><th>实际记录日期</th><th>{actualLabel}</th><th>任务状态</th></tr></thead>
        <tbody>{tasks.map(t => <tr key={t.taskId}><td>{t.plannedDate}</td><td>{t.materialName}</td><td>{t.plannedTon} 吨</td><td>{dateRange(t.actualFrom,t.actualTo)}</td><td>{t.actualTon === null ? '待登记' : `${t.actualTon} 吨`}</td><td>{statuses[t.status] ?? t.status}</td></tr>)}</tbody>
      </table></div>
    </details>
  </article>;
}

export function OrderProductionProgress({orderId}: {orderId: string}) {
  const [data, setData] = useState<OrderProgress | null>(null);
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    setError(''); setData(null);
    void planningApi.productionProgress(orderId, controller.signal).then(r => {
      if (!controller.signal.aborted) setData(r.data);
    }).catch(e => {
      if (!controller.signal.aborted) setError(e instanceof Error ? e.message : '读取生产进度失败。');
    });
    return () => controller.abort();
  }, [orderId,retry]);
  return <section className="pl-progress" aria-label="生产进度">
    <h4>生产进度</h4>
    {error ? <p role="alert">{error} <button type="button" className="pl-link" onClick={() => setRetry(n=>n+1)}>重试</button></p> :
      !data ? <p role="status">正在读取生产进度…</p> : <>
        {Number(data.plannedStockRodTon) > 0 && <p className="pl-progress-stock">计划使用库存铜杆 {data.plannedStockRodTon} 吨，这部分无车间一生产日期。</p>}
        {data.tasks.length ? <>
          <p>实际日期按已登记的生产记录显示，最后记录日不一定是完工日。</p>
          {(Object.keys(labels) as ProgressTask['kind'][]).map(kind => {
            const tasks = data.tasks.filter(t=>t.kind===kind);
            return tasks.length ? <Stage key={kind} kind={kind} tasks={tasks}/> : null;
          })}
        </> : <p>暂无关联的生效生产任务。现货交付无需安排生产。</p>}
      </>}
  </section>;
}
