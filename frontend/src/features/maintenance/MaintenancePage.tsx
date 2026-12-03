import { PageHeading } from '../../components/PageHeading';
import { Icon } from '../../components/Icon';
import { useCallback, useEffect, useState } from 'react';
import { AlertsTab } from './AlertsTab';
import { InspectionsTab } from './InspectionsTab';
import { OrdersTab } from './OrdersTab';
import { OverviewTab } from './OverviewTab';
import type { RepairHandoff } from './shared';

const tabs = [
  {id: 'alerts', label: '异常事件提醒'},
  {id: 'inspections', label: '巡检记录'},
  {id: 'orders', label: '维修工单'},
  {id: 'overview', label: '运维概览'},
] as const;

type TabId = (typeof tabs)[number]['id'];

export function MaintenancePage() {
  const [tab, setTab] = useState<TabId>('alerts');
  // 事件/巡检 → 报修的交接：带着来源跳到工单页签，避免用户手抄编号
  const [handoff, setHandoff] = useState<RepairHandoff | null>(null);

  const requestRepair = useCallback((payload: RepairHandoff) => {
    setHandoff(payload);
    setTab('orders');
  }, []);
  const clearHandoff = useCallback(() => setHandoff(null), []);

  const [jump, setJump] = useState<'inspection-form' | 'repair-form'>();
  useEffect(() => {
    if (!jump) return;
    document.getElementById(jump)?.focus();
    setJump(undefined);
  }, [jump]);

  return <>
    <PageHeading title="运维管理" context="设备协同 · 现场处理" description="从异常发现、人工巡检到维修验收，查阅每一次处理记录。" actions={<>
      <button className="button" type="button" onClick={() => {setTab('inspections'); setJump('inspection-form');}}><Icon name="document" size={15}/>登记巡检</button>
      {tab !== 'orders' && <button className="button button-primary" type="button" onClick={() => {
        setHandoff({sourceType: 'MANUAL', sourceId: '', equipmentId: '', summary: '人工报修'});
        setTab('orders'); setJump('repair-form');
      }}><Icon name="plus" size={15}/>人工报修</button>}
    </>}/>
    <nav className="ops-tabs" aria-label="运维管理页签">
      {tabs.map(item =>
        <button key={item.id} type="button" className={`ops-tab ${tab === item.id ? 'active' : ''}`}
          aria-current={tab === item.id ? 'page' : undefined} onClick={() => setTab(item.id)}>
          <span>{item.label}</span>
        </button>)}
    </nav>
    {tab === 'alerts' && <AlertsTab onRepairRequest={requestRepair} />}
    {tab === 'inspections' && <InspectionsTab onRepairRequest={requestRepair} />}
    {tab === 'orders' && <OrdersTab handoff={handoff} onHandoffApplied={clearHandoff} />}
    {tab === 'overview' && <OverviewTab />}
  </>;
}
