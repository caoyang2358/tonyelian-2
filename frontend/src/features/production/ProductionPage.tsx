import {useState} from 'react';
import {RecordsTab} from './RecordsTab';
import {TasksTab} from './TasksTab';

const tabs = [
  {id: 'tasks', label: '生产任务', hint: '任务查询与实际登记'},
  {id: 'records', label: '实际记录', hint: '记录查询与核对入库'},
] as const;

type TabId = (typeof tabs)[number]['id'];

export function ProductionPage() {
  const [tab, setTab] = useState<TabId>('tasks');
  return <>
    <nav className="ops-tabs ops-tabs-prod" aria-label="生产记录页签">
      {tabs.map(item =>
        <button key={item.id} type="button" className={`ops-tab ${tab === item.id ? 'active' : ''}`}
          aria-current={tab === item.id ? 'page' : undefined} onClick={() => setTab(item.id)}>
          <span>{item.label}</span>
          <small>{item.hint}</small>
        </button>)}
    </nav>
    {tab === 'tasks' && <TasksTab/>}
    {tab === 'records' && <RecordsTab/>}
  </>;
}
