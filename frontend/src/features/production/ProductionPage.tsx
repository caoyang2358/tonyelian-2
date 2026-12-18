import {useEffect, useState} from 'react';
import {RecordsTab} from './RecordsTab';
import {TasksTab, type ProductionTaskTarget} from './TasksTab';

const tabs = [
  {id: 'tasks', label: '生产任务', hint: '任务查询与实际登记'},
  {id: 'records', label: '实际记录', hint: '记录查询与核对入库'},
] as const;

type TabId = (typeof tabs)[number]['id'];

export function ProductionPage({target, taskTarget, onConsumeTarget, onOpenPlanning}: {
  /** 从别的页面带着车间与日期跳进来时，直接落到「实际记录」并把筛选对齐到那一天。 */
  target?: {workshopId: string; actualDate: string} | null;
  taskTarget?: ProductionTaskTarget | null;
  onConsumeTarget?: () => void;
  /** 生产任务页提示“某订单用现货满足”时的跳转入口（订单与计划页）。 */
  onOpenPlanning?: () => void;
} = {}) {
  const [tab, setTab] = useState<TabId>(target ? 'records' : 'tasks');
  // 目标只消费一次：上层状态清掉后，用户自己切页签、翻日期都不会再被拉回去。
  useEffect(() => {
    if (target || taskTarget) onConsumeTarget?.();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  return <>
    <nav className="ops-tabs ops-tabs-prod" aria-label="生产记录页签">
      {tabs.map(item =>
        <button key={item.id} type="button" className={`ops-tab ${tab === item.id ? 'active' : ''}`}
          aria-current={tab === item.id ? 'page' : undefined} onClick={() => setTab(item.id)}>
          <span>{item.label}</span>
          <small>{item.hint}</small>
        </button>)}
    </nav>
    {tab === 'tasks' && <TasksTab initialTarget={taskTarget} onOpenPlanning={onOpenPlanning}/>}
    {tab === 'records' && <RecordsTab initialTarget={target ?? null}/>}
  </>;
}
