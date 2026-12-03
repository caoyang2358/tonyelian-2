import { useEffect, useState } from 'react';
import { api } from './lib/api';
import type { Health, Overview } from './lib/api';
import { useResource } from './lib/useResource';
import type { Resource } from './lib/useResource';

import { Icon } from './components/Icon';
import type { Page } from './components/Icon';
import { PendingPage } from './components/PendingPage';
import { EquipmentPage } from './features/equipment/EquipmentPage';
import { MaintenancePage } from './features/maintenance/MaintenancePage';
import { ProductionPage } from './features/production/ProductionPage';
import type { RecordsSeed } from './features/production/RecordsTab';
import { KnowledgePage } from './features/knowledge/KnowledgePage';
import { NetworkPage } from './features/network/NetworkPage';
import { EnergyStatisticsPage } from './features/energy/EnergyStatisticsPage';

const navigation: {id: Page; label: string; system: 1 | 2; description: string; features: string[]}[] = [
  {id: 'equipment', label: '设备管理', system: 1, description: '查看生产设备与基础信息', features: []},
  {id: 'operations', label: '运维管理', system: 1, description: '异常提醒、人工巡检与维修处理', features: ['异常事件与人工处理', '巡检记录与异常报修', '维修、审核及验收']},
  {id: 'knowledge', label: '运维知识库', system: 1, description: '设备知识、手册与人工排查步骤', features: ['按设备和类型查阅', '人工维护的故障排查步骤', '已验收维修案例整理']},
  {id: 'network', label: '设备组网', system: 1, description: '车间工艺、设备与测点的二维示意', features: ['二维工艺与设备关系', '测点信息及档案关联', '示意位置与连线维护']},
  {id: 'planning', label: '订单与计划', system: 2, description: '订单、库存、产能与日生产计划', features: ['订单与物料需求', '生产草稿与日计划', '库存分配和交付记录']},
  {id: 'production', label: '生产记录', system: 2, description: '真实投入、领用、交接与合格产量', features: ['车间一投料与铜杆称重', '车间二领料及交接', '每日合格铜丝与订单归属']},
  {id: 'statistics', label: '生产与能源统计', system: 2, description: '生产总量、能源消耗与订单成本测算', features: ['分车间生产与能源总量', '能源价格与日期适用', '订单材料与能源成本测算']},
];

const pageComponents = {
  operations: MaintenancePage,
  knowledge: KnowledgePage,
  network: NetworkPage,
  planning: PendingPage,
  production: ProductionPage,
  statistics: EnergyStatisticsPage,
};

function ConnectionDetails({live, ready, overview, retry}: {live: Resource<Health>; ready: Resource<Health>; overview: Resource<Overview>; retry: () => void}) {
  const counts = overview.data?.counts;
  return <details className="connection-details"><summary><Icon name="database" size={15} />系统运行状态<span className="details-hint">查看</span></summary><div className="connection-content"><dl><div><dt>平台服务</dt><dd>{live.loading ? '检测中' : live.data?.status === 'UP' && !live.error ? '运行正常' : '暂不可用'}</dd></div><div><dt>业务数据</dt><dd>{ready.loading ? '检测中' : ready.data?.database?.status === 'UP' && !ready.error ? '连接正常' : '等待连接'}</dd></div><div><dt>生产区域</dt><dd>{counts?.workshops ?? '—'} 个车间</dd></div><div><dt>设备档案</dt><dd>{counts?.productionEquipment ?? '—'} 台生产设备</dd></div><div><dt>在线测点</dt><dd>{counts?.sensors ?? '—'} 个采集测点</dd></div></dl>{(live.error || ready.error || overview.error) && <p className="connection-error">部分业务数据暂时无法读取，请稍后重试。</p>}<button type="button" className="button button-small" onClick={retry}>重新检测</button></div></details>;
}

export default function App() {
  const [page, setPage] = useState<Page>('equipment');
  const [refreshToken, setRefreshToken] = useState(0);
  // 从能源统计抽屉跳「生产记录」时带的车间与实际日，只影响进入那一次。
  const [recordsSeed, setRecordsSeed] = useState<RecordsSeed | null>(null);
  const openRecords = (target: {workshopId: string; actualDate: string}) => {
    setRecordsSeed({...target, openDayCheck: true});
    setPage('production');
  };
  const goPage = (id: Page) => {
    if (id !== 'production') setRecordsSeed(null);
    setPage(id);
  };
  const overview = useResource(api.overview), live = useResource(api.live), ready = useResource(api.ready);
  const backToEquipment = () => setPage('equipment');
  const active = navigation.find(item => item.id === page)!;
  const PageComponent = page === 'equipment' ? null : pageComponents[page];
  useEffect(() => { document.title = `${active.label} · 铜冶炼二期`; }, [active.label]);
  const retry = () => { live.reload(); ready.reload(); overview.reload(); setRefreshToken(value => value + 1); };
  // 调试信息（数据库连接状态等）默认隐藏，加 ?debug=1 才显示——功能保留，不向普通用户展示。
  const debugMode = new URLSearchParams(window.location.search).has('debug');
  return <><a className="skip-link" href="#main-content">跳到主要内容</a><div className="app-shell"><aside className="sidebar"><a className="brand" href="#main-content" onClick={() => setPage('equipment')} aria-label="铜冶炼二期，返回设备管理"><span className="brand-mark"><span /><span /><span /></span><span className="brand-copy">铜冶炼二期<small>COPPER OPERATIONS</small></span></a><div className="workspace-caption">管理工作台</div><nav aria-label="主导航">{([1, 2] as const).map(system => <div className="navigation-group" key={system}><p className="navigation-label">系统{system === 1 ? '一' : '二'}<span>{system === 1 ? '区域能源管理' : '全生命周期管控'}</span></p><div className="navigation-items">{navigation.filter(item => item.system === system).map(item => <button type="button" className={`navigation-item ${page === item.id ? 'active' : ''}`} key={item.id} aria-current={page === item.id ? 'page' : undefined} onClick={() => goPage(item.id)}><Icon name={item.id} size={19} /><span>{item.label}</span>{item.id !== 'equipment' && pageComponents[item.id] === PendingPage && <span className="nav-pending">即将上线</span>}{page === item.id && <span className="nav-active-dot" />}</button>)}</div></div>)}</nav><div className="sidebar-bottom"><div className="sidebar-lines" aria-hidden="true"><i /><i /><i /><i /></div><span>设备 · 生产 · 能源</span><p>信息连接，协同生产</p></div></aside>
    <div className="workspace"><header className="topbar"><div className="breadcrumb"><span>管理平台</span><Icon name="arrow" size={14} /><strong>{active.label}</strong></div><div className="topbar-right"><span className="initialization-tag">欧亚铜业生产管理</span><span className="header-divider" />{debugMode && <span className={`status-pill ${ready.data?.database?.status === 'UP' && !ready.error ? 'up' : 'down'}`}><span className="status-dot" />{ready.data?.database?.status === 'UP' && !ready.error ? '业务数据正常' : '等待业务数据'}</span>}</div></header>
      <main id="main-content" tabIndex={-1}><div className="page-heading"><div><div className="eyebrow"><span />{active.system === 1 ? '铜冶炼区域能源管理系统' : '全生命周期管控与决策支持系统'}</div><h1>{active.label}</h1><p>{page === 'equipment' ? '统一查看生产设备，建立清晰的设备信息底账。' : active.description}</p></div>{page === 'equipment' && <button className="button refresh-button" type="button" onClick={retry}><Icon name="refresh" size={17} /><span>{overview.loading ? '刷新中…' : '刷新数据'}</span></button>}</div>
      {page === 'equipment' ? <EquipmentPage overview={overview.data} refreshToken={refreshToken} /> :
        page === 'operations' ? <MaintenancePage /> :
        page === 'production' ? <ProductionPage initial={recordsSeed ?? undefined} /> :
        page === 'statistics' ? <EnergyStatisticsPage item={{...active, id: page}} back={backToEquipment}
                                                       onOpenRecords={openRecords} /> :
        PageComponent && <PageComponent item={{...active, id: page}} back={backToEquipment} />}
      {debugMode && <ConnectionDetails live={live} ready={ready} overview={overview} retry={retry} />}</main></div></div></>;
}
