import {useState} from 'react';
import {RecordsTab} from './RecordsTab';
import type {RecordsSeed} from './RecordsTab';
import {TasksTab} from './TasksTab';

const tabs = [
  {id: 'tasks', label: '生产任务', hint: '两车间任务查看与实际登记'},
  {id: 'records', label: '实际记录', hint: '生产记录、计划外补录与当日核对'},
] as const;

type TabId = (typeof tabs)[number]['id'];

/**
 * 系统二 · 生产记录。
 *
 * <p>带 {@code initial} 进来的是「能源统计抽屉 → 查看/确认当日记录」这条路径：落到实际记录页签，
 * 并按同一车间与同一实际日过滤，确认动作仍走原有的当日核对面板（S2-R19），不另开一套。</p>
 */
export function ProductionPage({initial}: {initial?: RecordsSeed} = {}) {
  const [tab, setTab] = useState<TabId>(initial ? 'records' : 'tasks');
  return <>
    <nav className="ops-tabs" style={{gridTemplateColumns: 'repeat(2, minmax(0,1fr))'}}
      aria-label="生产记录页签">
      {tabs.map(item =>
        <button key={item.id} type="button" className={`ops-tab ${tab === item.id ? 'active' : ''}`}
          aria-current={tab === item.id ? 'page' : undefined} onClick={() => setTab(item.id)}>
          <span>{item.label}</span>
          <small>{item.hint}</small>
        </button>)}
    </nav>
    {tab === 'tasks' && <TasksTab/>}
    {tab === 'records' && <RecordsTab initial={initial}/>}
  </>;
}
