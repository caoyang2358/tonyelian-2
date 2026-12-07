import {useState} from 'react';
import {RecordsTab} from './RecordsTab';
import {TasksTab} from './TasksTab';

import {UnplannedTab} from './UnplannedTab';
import type {UnplannedPrefill} from './UnplannedTaskPanel';

const tabs = [
  {id: 'tasks', label: '生产任务', hint: '两车间任务查看与实际登记'},
  {id: 'unplanned', label: '计划外生产', hint: '新增任务与历史补录'},
  {id: 'records', label: '实际记录', hint: '实际称重与入库核对'},
] as const;

type TabId = (typeof tabs)[number]['id'];

export function ProductionPage() {
  const [tab, setTab] = useState<TabId>('tasks');
  const [prefill, setPrefill] = useState<UnplannedPrefill>();
  return <>
    <nav className="ops-tabs" style={{gridTemplateColumns: 'repeat(3, minmax(0,1fr))'}}
      aria-label="生产记录页签">
      {tabs.map(item =>
        <button key={item.id} type="button" className={`ops-tab ${tab === item.id ? 'active' : ''}`}
          aria-current={tab === item.id ? 'page' : undefined} onClick={() => {if (item.id !== tab) setPrefill(undefined); setTab(item.id);}}>
          <span>{item.label}</span>
          <small>{item.hint}</small>
        </button>)}
    </nav>
    {tab === 'tasks' && <TasksTab onShortfall={data => {setPrefill(data); setTab('unplanned');}}/>}
    {tab === 'unplanned' && <UnplannedTab prefill={prefill} clearPrefill={() => setPrefill(undefined)}/>}
    {tab === 'records' && <RecordsTab/>}
  </>;
}
