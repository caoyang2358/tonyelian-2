import { useEffect, useRef, useState } from 'react';
import { api } from './lib/api';
import type { Health, Overview } from './lib/api';
import { useResource } from './lib/useResource';
import type { Resource } from './lib/useResource';

import { PageHeading } from './components/PageHeading';
import { Icon } from './components/Icon';
import type { Page } from './components/Icon';
import { EquipmentPage } from './features/equipment/EquipmentPage';
import { MaintenancePage } from './features/maintenance/MaintenancePage';
import { ProductionPage } from './features/production/ProductionPage';
import type { ProductionTaskTarget } from './features/production/TasksTab';
import { KnowledgePage } from './features/knowledge/KnowledgePage';
import { NetworkPage } from './features/network/NetworkPage';
import { EnergyStatisticsPage } from './features/energy/EnergyStatisticsPage';
import { PlanningPage } from './features/planning/PlanningPage';

const navigation: {id: Page; label: string; system: 1 | 2; description: string; features: string[]}[] = [
  {id: 'equipment', label: '设备管理', system: 1, description: '查看生产设备与基础信息', features: []},
  {id: 'operations', label: '运维管理', system: 1, description: '异常提醒、人工巡检与维修处理', features: ['异常事件与人工处理', '巡检记录与异常报修', '维修、审核及验收']},
  {id: 'knowledge', label: '运维知识库', system: 1, description: '设备知识、手册与人工排查步骤', features: ['按设备和类型查阅', '人工维护的故障排查步骤', '已验收维修案例整理']},
  {id: 'network', label: '设备组网', system: 1, description: '车间工艺、设备与测点的二维示意', features: ['二维工艺与设备关系', '测点信息及档案关联', '示意位置与连线维护']},
  {id: 'planning', label: '订单与计划', system: 2, description: '订单、库存、产能与日生产计划', features: ['订单与物料需求', '生产草稿与日计划', '库存分配和交付记录']},
  {id: 'production', label: '生产记录', system: 2, description: '真实投入、领用、交接与合格产量', features: ['车间一投料与铜杆称重', '车间二领料及交接', '每日合格铜丝与订单归属']},
  {id: 'statistics', label: '生产与能源统计', system: 2, description: '生产总量、能源消耗与订单核算', features: ['分车间生产与能源总量', '能源价格与日期适用', '订单成本及估算盈亏']},
];


function ConnectionDetails({live, ready, overview, retry}: {live: Resource<Health>; ready: Resource<Health>; overview: Resource<Overview>; retry: () => void}) {
  const counts = overview.data?.counts;
  return <details className="connection-details"><summary><Icon name="database" size={15} />系统运行状态<span className="details-hint">查看</span></summary><div className="connection-content"><dl><div><dt>平台服务</dt><dd>{live.loading ? '检测中' : live.data?.status === 'UP' && !live.error ? '运行正常' : '暂不可用'}</dd></div><div><dt>业务数据</dt><dd>{ready.loading ? '检测中' : ready.data?.database?.status === 'UP' && !ready.error ? '连接正常' : '等待连接'}</dd></div><div><dt>生产区域</dt><dd>{counts?.workshops ?? '—'} 个车间</dd></div><div><dt>设备档案</dt><dd>{counts?.productionEquipment ?? '—'} 台生产设备</dd></div><div><dt>在线测点</dt><dd>{counts?.sensors ?? '—'} 个采集测点</dd></div></dl>{(live.error || ready.error || overview.error) && <p className="connection-error">部分业务数据暂时无法读取，请稍后重试。</p>}<button type="button" className="button button-small" onClick={retry}>重新检测</button></div></details>;
}

export default function App() {
  const [page, setPage] = useState<Page>('equipment');
  const overview = useResource(api.overview), live = useResource(api.live), ready = useResource(api.ready);
  const [equipmentTarget, setEquipmentTarget] = useState<string | null>(null);
  const [recordsTarget, setRecordsTarget] = useState<{workshopId: string; actualDate: string} | null>(null);
  const [taskTarget, setTaskTarget] = useState<ProductionTaskTarget | null>(null);
  const navigate = (destination: Page) => {
    setEquipmentTarget(null);
    setRecordsTarget(null);
    setTaskTarget(null);
    setPage(destination);
  };
  /** 统计页产量缺登记时，带同一车间同一实际日落到生产记录的「实际记录」页签。 */
  const openRecords = (target: {workshopId: string; actualDate: string}) => {
    setEquipmentTarget(null);
    setRecordsTarget(target);
    setPage('production');
  };
  const backToEquipment = () => navigate('equipment');
  const openEquipment = (equipmentId: string) => {
    setEquipmentTarget(equipmentId);
    setRecordsTarget(null);
    setPage('equipment');
  };
  const active = navigation.find(item => item.id === page)!;
  useEffect(() => { document.title = `${active.label} · 铜冶炼二期`; }, [active.label]);
  const retry = () => { live.reload(); ready.reload(); overview.reload(); };
  // 从别的页面回到设备管理时，档案/测点/车间统计可能已被其他模块改动，进页面即对齐一次。
  // 首次挂载不重复取数（overview 自己已经在加载）。
  const firstRender = useRef(true);
  useEffect(() => {
    if (firstRender.current) { firstRender.current = false; return; }
    if (page === 'equipment') overview.reload();
  }, [page, overview.reload]);
  // 调试信息（数据库连接状态等）默认隐藏，加 ?debug=1 才显示——功能保留，不向普通用户展示。
  const debugMode = new URLSearchParams(window.location.search).has('debug');
  return <>
    <a className="skip-link" href="#main-content">跳到主要内容</a>
    <div className="app-shell">
      <aside className="sidebar">
        <a className="brand" href="#main-content" onClick={backToEquipment} aria-label="欧亚铜业，返回设备管理">
          <span className="brand-mark" aria-hidden="true"><span/><span/><span/></span>
          <span className="brand-copy">欧亚铜业<small>生产管理平台</small></span>
        </a>
        <div className="workspace-caption">铜冶炼二期</div>
        <nav aria-label="主导航">{([1, 2] as const).map(system =>
          <div className="navigation-group" key={system}>
            <p className="navigation-label">系统{system === 1 ? '一' : '二'}<span>{system === 1 ? '设备与运维' : '生产协同'}</span></p>
            <div className="navigation-items">{navigation.filter(item => item.system === system).map(item =>
              <button type="button" key={item.id} title={item.label} aria-label={item.label}
                className={`navigation-item ${page === item.id ? 'active' : ''}`} aria-current={page === item.id ? 'page' : undefined}
                onClick={() => navigate(item.id)}><Icon name={item.id} size={18}/><span>{item.label}</span></button>
            )}</div>
          </div>
        )}</nav>
        <div className="sidebar-bottom"><div className="sidebar-lines" aria-hidden="true"><i/><i/><i/><i/></div>设备 · 生产 · 能源</div>
      </aside>
      <div className="workspace">
        <header className="topbar"><div className="breadcrumb"><span>管理工作台</span><span aria-hidden="true">/</span><strong>{active.label}</strong></div>
          <div className="topbar-right"><span className="initialization-tag">铜冶炼二期</span>
            {debugMode && <span className="status-pill">{ready.data?.database?.status === 'UP' && !ready.error ? '业务数据正常' : '等待业务数据'}</span>}
          </div>
        </header>
        <main data-system={active.system} id="main-content" tabIndex={-1}>
          {active.system === 2 && <PageHeading title={active.label} context="系统二 · 生产协同" description={active.description}/>}
          {page === 'equipment' ? <EquipmentPage initialEquipmentId={equipmentTarget} overview={overview.data} onStatsRefresh={overview.reload} /> :
            page === 'network' ? <NetworkPage openEquipment={openEquipment}/> :
            page === 'operations' ? <MaintenancePage/> :
            page === 'production' ? <ProductionPage target={recordsTarget} taskTarget={taskTarget} onConsumeTarget={() => {setRecordsTarget(null); setTaskTarget(null);}}/> :
            page === 'statistics' ? <EnergyStatisticsPage item={{...active, id: page}} back={backToEquipment} onOpenRecords={openRecords}/> :
            page === 'planning' ? <PlanningPage item={{...active, id: page}} onOpenTask={task => {
              setTaskTarget({taskId: task.taskId, plannedDate: task.productionDate, workshopId: task.workshopId});
              setPage('production');
            }}/> : <KnowledgePage/>}
          {debugMode && <ConnectionDetails live={live} ready={ready} overview={overview} retry={retry}/>}
        </main>
      </div>
    </div>
  </>;
}
