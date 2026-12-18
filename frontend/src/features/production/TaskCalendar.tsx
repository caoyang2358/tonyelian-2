import {EXECUTION_STATE_LABELS, WEIGHING_STATE_LABELS, type TaskSummary} from '../../lib/productionApi';
import {workshopName} from './shared';
import {cardTone, weekdayLabel} from './calendarUtils';

/**
 * 生产任务日历视图（会议第 1 条要求）。
 *
 * <p>横轴按日期分列、纵轴按车间分行，每格放当天的任务卡片。卡片只展示不操作，
 * 点开才弹出详情与登记入口——页面不再是一张把所有信息摊平的长表格。</p>
 */
/** 现货满足的订单卡片：没有生产任务，按订单交期日期显示，表示这单已用库存现货排好。 */
export interface StockOnlyCard {
  orderId: string; orderNo: string; date: string; ton: string;
  workshopId: string; materialName: string; spec?: string;
}

export function TaskCalendar({tasks, dates, today, workshops, onSelect, onReplenish,
  stockOnly = [], onOpenStockOnly}: {
  tasks: TaskSummary[];
  /** 本页要渲染的日期（由 TasksTab 按所选区间分页后传入，日历不再自己算区间）。 */
  dates: string[];
  today: string;
  /** 固定展示的车间列：先列配置的车间，再补数据里出现的其它车间。 */
  workshops: {id: string; label: string}[];
  onSelect: (taskId: string) => void;
  onReplenish: (task: TaskSummary) => void;
  /** 用现货满足、未生成生产任务的订单，按交期日期放进日历。 */
  stockOnly?: StockOnlyCard[];
  onOpenStockOnly?: () => void;
}) {
  const byDateWorkshop = new Map<string, TaskSummary[]>();
  for (const task of tasks) {
    const key = `${task.plannedDate}|${task.workshopId}`;
    byDateWorkshop.set(key, [...(byDateWorkshop.get(key) ?? []), task]);
  }
  // 现货满足的订单按交期日期归入对应车间列，和任务卡片挨着显示。
  const stockOnlyByDateWorkshop = new Map<string, StockOnlyCard[]>();
  for (const card of stockOnly) {
    const key = `${card.date}|${card.workshopId}`;
    stockOnlyByDateWorkshop.set(key, [...(stockOnlyByDateWorkshop.get(key) ?? []), card]);
  }

  return <div className="cal-scroll">
    <table className="cal-table">
      <thead><tr>
        <th className="cal-corner">车间 \ 日期</th>
        {dates.map(date => <th key={date} className={`cal-day-head${date === today ? ' is-today' : ''}`}>
          <span className="cal-day-date">{date.slice(5)}</span>
          <span className="cal-day-week">{date === today ? '今天' : weekdayLabel(date)}</span>
        </th>)}
      </tr></thead>
      <tbody>
        {workshops.map(workshop => <tr key={workshop.id}>
          <th className="cal-workshop-head">{workshop.label}</th>
          {dates.map(date => {
            const items = byDateWorkshop.get(`${date}|${workshop.id}`) ?? [];
            const stockCards = stockOnlyByDateWorkshop.get(`${date}|${workshop.id}`) ?? [];
            return <td key={`${workshop.id}-${date}`}
              className={`cal-cell${date === today ? ' is-today' : ''}`}>
              {items.length === 0 && stockCards.length === 0
                ? <span className="cal-empty">无任务</span>
                : <>
                  {items.map(task => <TaskCard key={task.taskId} task={task}
                    onSelect={() => onSelect(task.taskId)}
                    onReplenish={() => onReplenish(task)}/>)}
                  {stockCards.map(card => <StockOnlyTaskCard key={`so-${card.orderId}`} card={card}
                    onClick={() => onOpenStockOnly?.()}/>)}
                </>}
            </td>;
          })}
        </tr>)}
      </tbody>
    </table>
  </div>;
}

/** 一张任务卡片：产品、规格、第几号、计划量、实际量、完成比例、订单、状态色条。 */
function TaskCard({task, onSelect, onReplenish}: {
  task: TaskSummary; onSelect: () => void; onReplenish: () => void;
}) {
  const {tone, label} = cardTone(task);
  const percent = task.completedPercent == null ? null : Number(task.completedPercent);
  const orderText = (task.orderNos?.length ? task.orderNos : task.orderIds).join('、');
  const shortfall = task.varianceTon != null && Number(task.varianceTon) < 0 && !task.hasPendingReview;

  return <div className={`cal-task tone-${tone}`} role="button" tabIndex={0}
    onClick={onSelect}
    onKeyDown={event => {if (event.key === 'Enter' || event.key === ' ') {event.preventDefault(); onSelect();}}}>
    <div className="cal-task-head">
      <span className="cal-task-name">{task.materialName ?? '—'}</span>
      <span className={`cal-task-state tone-${tone}`}>{label}</span>
    </div>
    <div className="cal-task-meta">
      {task.materialSpec && <span>规格 {task.materialSpec}</span>}
      <span className="cal-task-seq">
        {task.origin === 'UNPLANNED' ? '计划外' : `当日第 ${task.sequenceNo} 号`}</span>
    </div>
    <div className="cal-task-nums">
      <span>计划 <b>{task.plannedQualifiedTon ?? '—'}</b></span>
      <span>实际 <b>{task.actualQualifiedTon == null ? '待统计' : task.actualQualifiedTon}</b></span>
    </div>
    {task.hasPendingReview && <div className="cal-task-warn">
      待核对 {task.pendingQualifiedTon} 吨
    </div>}
    <div className="cal-task-progress">
      <span className="cal-task-bar">
        <i style={{width: `${Math.min(100, Math.max(0, percent ?? 0))}%`}}/>
      </span>
      <span className="cal-task-percent">{percent == null ? '—' : `${task.completedPercent}%`}</span>
    </div>
    <div className="cal-task-foot">
      <span className="cal-task-order" title={orderText || '无关联订单'}>
        订单 {orderText || '无'}</span>
      {shortfall && <button type="button" className="cal-task-replenish"
        onClick={event => {event.stopPropagation(); onReplenish();}}
        onKeyDown={event => {
          // 补产是卡片里的独立按钮：回车/空格只触发补产，不要再冒泡成「打开详情」。
          if (event.key === 'Enter' || event.key === ' ') event.stopPropagation();
        }}
        title="按缺口新建计划外任务补产">补产</button>}
    </div>
    {task.origin !== 'UNPLANNED' && <div className="cal-task-tip">
      {EXECUTION_STATE_LABELS[task.executionState]} · {WEIGHING_STATE_LABELS[task.weighingState]}
    </div>}
  </div>;
}

/** 现货满足的订单卡片：来源是订单（stockOnlyPlan），按交期日显示，状态直接是「已结束」。 */
function StockOnlyTaskCard({card, onClick}: {card: StockOnlyCard; onClick: () => void}) {
  return <div className="cal-task cal-task-stock-only" role="button" tabIndex={0}
    title={`订单 ${card.orderNo} 已用库存现货满足，未生成生产任务`}
    onClick={onClick}
    onKeyDown={event => {if (event.key === 'Enter' || event.key === ' ') {event.preventDefault(); onClick();}}}>
    <div className="cal-task-head">
      <span className="cal-task-name">{card.materialName}</span>
      <span className="cal-task-state tone-done">已结束</span>
    </div>
    <div className="cal-task-nums">
      <span>现货 <b>{card.ton}</b> t</span>
    </div>
    <div className="cal-task-foot">
      <span className="cal-task-order">订单 {card.orderNo}</span>
    </div>
    <div className="cal-task-tip">现货满足 · 未生成生产任务</div>
  </div>;
}

/** 车间列：固定列出配置里的两个车间，再补数据中出现的其它车间（避免整列消失）。 */
export function workshopColumns(tasks: TaskSummary[], configured: {id: string; label: string}[]) {
  const seen = new Set(configured.map(item => item.id));
  const extra: {id: string; label: string}[] = [];
  for (const task of tasks) {
    if (seen.has(task.workshopId)) continue;
    seen.add(task.workshopId);
    extra.push({id: task.workshopId, label: workshopName(task.workshopId)});
  }
  return [...configured, ...extra];
}
