import { useState } from 'react';
import type { Page } from '../../components/Icon';
import { CostingOrdersPanel } from './CostingOrdersPanel';
import { CostingStaleBanner } from './CostingStaleBanner';
import { CostingStocksPanel } from './CostingStocksPanel';
import { EnergyPricePanel } from './EnergyPricePanel';
import { EnergyTotalsPanel } from './EnergyTotalsPanel';
import './energy.css';

/**
 * 系统二 · 生产与能源统计。
 *
 * <p>视图划分按《页面与交互规格》第 1 节：总量统计、订单盈亏、库存价值、能源价格。
 * 每日分摊不单独占页签——它是总量的详情，从某车间某日点进去看。</p>
 *
 * <p>四个视图背后都是真实接口：E01/E02 用量与日来源、E03 当日分摊、E04—E06 价格、
 * K01/K02 库存价值与成本流水、K03/K04 订单盈亏。</p>
 *
 * <p>K05 补算不设独立页签，也不常驻按钮——会议第 3 条的调整要求是「当出现需要重算的操作时，
 * 进行重算」。需要重算的时机由页首账龄条（S2-K09）判断：账旧了它就出现并要求重算，账是新的
 * 就整条不显示。订单与计划模块的「重新核算」已于 2026-12-07（873102a）撤掉，因此这里是
 * 页面上唯一的重算出口，出现即代表该算。</p>
 */

type ViewId = 'totals' | 'costing' | 'stock' | 'price';

interface View {
  id: ViewId;
  label: string;
  hint: string;
  /** 未实现时给出具体依赖，让人知道等的是什么，而不是一句"敬请期待"。 */
  blocked?: string;
}

const VIEWS: View[] = [
  {
    id: 'totals',
    label: '总量统计',
    hint: '分车间的电、水、煤气与合格产量，以及逐日用量明细',
  },
  {
    id: 'costing',
    label: '订单盈亏',
    hint: '各订单的结算金额与材料、能源成本合计，以及两者相减的估算毛利（不含人工、折旧与租金）',
  },
  {
    id: 'stock',
    label: '库存价值',
    hint: '铜板、铜杆与各规格铜丝的数量、订单占用，与实际成本、按物料价估值两个口径；按铜市价折算，在上方「按参考铜价估算库存」手输试算',
  },
  {
    id: 'price',
    label: '能源价格',
    hint: '通用价与车间专用价，按用能日期生效',
  },
];

/**
 * 重算之后，读成本的几个视图必须重新取数，否则页首说「已是最新」、下面还是旧金额。
 *
 * <p>四个面板各自在挂载时取数，没有对外暴露的刷新入口；为此给每个面板加一串 props
 * 反而侵入。这里用 `key` 强制重挂载：换一个 key，React 就当作新组件，重新走一遍 useEffect。
 * 代价是滚动位置与筛选会丢——重算本来不常发生，可以接受。</p>
 */
/**
 * 跨视图跳转的落点：订单成本的「能源分摊 #N」跳当日结算单，结算单的订单号跳订单盈亏。
 * 两个面板各自在挂载时取数，所以跳转要连同初始打开目标一起随挂载传入，不能靠父层常驻。
 */
/** 跳「能源价格」时要预填的目标：能源、车间（空串代表通用）、缺价的用能日期。 */
export interface EnergyPriceTarget {
  energyType: string;
  workshopId: string;
  actualDate: string;
}

export interface EnergyViewLink {
  initialOrderId: string | null;
  initialDetail: {workshopId: string; actualDate: string} | null;
  initialPrice: EnergyPriceTarget | null;
  consumeOrder: () => void;
  consumeDetail: () => void;
  consumePrice: () => void;
  openOrder: (orderId: string) => void;
  openDay: (workshopId: string, actualDate: string) => void;
  openPrice: (target: EnergyPriceTarget) => void;
}

function renderView(
  view: ViewId,
  version: number,
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void,
  link?: EnergyViewLink,
) {
  const key = `${view}-${version}`;
  switch (view) {
    case 'totals': return <EnergyTotalsPanel key={key} onOpenRecords={onOpenRecords}
                                             initialDetail={link?.initialDetail ?? null}
                                             onConsumeInitialDetail={link?.consumeDetail}
                                             onOpenOrder={link?.openOrder}
                                             onOpenPrice={link?.openPrice} />;
    case 'costing': return <CostingOrdersPanel key={key}
                                               initialOrderId={link?.initialOrderId ?? null}
                                               onConsumeInitialOrder={link?.consumeOrder}
                                               onOpenDay={link?.openDay}
                                               onOpenRecords={onOpenRecords} />;
    case 'stock': return <CostingStocksPanel key={key} />;
    case 'price': return <EnergyPricePanel key={key}
                                           initialTarget={link?.initialPrice ?? null}
                                           onConsumeInitialTarget={link?.consumePrice} />;
  }
}

export interface EnergyStatisticsPageProps {
  item: {id: Exclude<Page, 'equipment'>; label: string; description: string; features: string[]};
  back: () => void;
  /** 跳「生产记录」并带上同一车间与实际日；由 App 层接线，页面自己不认路由。 */
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
}

export function EnergyStatisticsPage({item, onOpenRecords}: EnergyStatisticsPageProps) {
  const [view, setView] = useState<ViewId>('totals');
  /** 核算版本：每次重算成功 +1，让下面的面板重新挂载取数。 */
  const [runVersion, setRunVersion] = useState(0);
  // 从一个视图点「能源分摊 #N」或订单号跳到另一个视图时，落地后要打开的那张单子。
  const [pendingOrderId, setPendingOrderId] = useState<string | null>(null);
  const [pendingDetail, setPendingDetail] = useState<{workshopId: string; actualDate: string} | null>(null);
  const [pendingPrice, setPendingPrice] = useState<EnergyPriceTarget | null>(null);
  const active = VIEWS.find(entry => entry.id === view)!;

  const link: EnergyViewLink = {
    initialOrderId: pendingOrderId,
    initialDetail: pendingDetail,
    initialPrice: pendingPrice,
    consumeOrder: () => setPendingOrderId(null),
    consumeDetail: () => setPendingDetail(null),
    consumePrice: () => setPendingPrice(null),
    openOrder: (orderId: string) => {
      setPendingDetail(null);
      setPendingPrice(null);
      setPendingOrderId(orderId);
      setView('costing');
    },
    openDay: (workshopId: string, actualDate: string) => {
      setPendingOrderId(null);
      setPendingPrice(null);
      setPendingDetail({workshopId, actualDate});
      setView('totals');
    },
    openPrice: (target: EnergyPriceTarget) => {
      setPendingOrderId(null);
      setPendingDetail(null);
      setPendingPrice(target);
      setView('price');
    },
  };

  return (
    <section className="en-panel">
      <header className="en-panel-head">
        <div>
          <span className="section-kicker">{item.label}</span>
          <h2>{active.label}</h2>
          <p>{active.hint}</p>
        </div>
        <div className="en-view-switch" role="tablist" aria-label="统计视图">
          {VIEWS.map(entry => (
            <button
              key={entry.id}
              type="button"
              role="tab"
              aria-selected={view === entry.id}
              className={`en-view-tab ${view === entry.id ? 'active' : ''}`}
              onClick={() => { setPendingOrderId(null); setPendingDetail(null); setPendingPrice(null); setView(entry.id); }}
            >
              {entry.label}
              {entry.blocked && <span className="en-view-pending">待接入</span>}
            </button>
          ))}
        </div>
      </header>

      {/* 账龄条挂在页首而不是某个页签里：账旧了这件事与「现在看的是哪一页」无关。它自己决定
          出不出：账是新的就整条不渲染，也就不存在一个随时可点的「重新核算」。 */}
      <CostingStaleBanner reload={() => setRunVersion(value => value + 1)} />

      {active.blocked
        ? <div className="en-blocked">
            <p className="en-blocked-title">{active.label}暂未接入</p>
            <p className="en-blocked-detail">{active.blocked}</p>
            <button type="button" className="button button-small"
                    onClick={() => { setPendingOrderId(null); setPendingDetail(null); setPendingPrice(null); setView('totals'); }}>
              回到总量统计
            </button>
          </div>
        : renderView(view, runVersion, onOpenRecords, link)}
    </section>
  );
}
