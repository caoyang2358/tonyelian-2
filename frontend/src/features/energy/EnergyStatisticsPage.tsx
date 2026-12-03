import { useState } from 'react';
import type { Page } from '../../components/Icon';
import { CostingOrdersPanel } from './CostingOrdersPanel';
import { CostingRunsPanel } from './CostingRunsPanel';
import type { RecalcPreset } from './CostingRunsPanel';
import { CostingStocksPanel } from './CostingStocksPanel';
import { EnergyPricePanel } from './EnergyPricePanel';
import { EnergyTotalsPanel } from './EnergyTotalsPanel';
import './energy.css';

/**
 * 系统二 · 生产与能源统计。
 *
 * <p>视图划分按《页面与交互规格》第 1 节：总量统计、订单盈亏、库存价值、能源价格，
 * 外加核算运行。每日分摊不单独占页签——它是总量的详情，从某车间某日点进去看。</p>
 *
 * <p>五个视图背后都是真实接口：E01/E02 用量与日来源、E03 当日分摊、E04—E06 价格、
 * K01/K02 库存价值与成本流水、K03/K04 订单盈亏、K05/K06 补算与运行查询。</p>
 *
 * <p>补算（界面叫「成本重算」）放在独立页签而不是塞进订单盈亏：它对全区间重算一次成本，有副作用。
 * 价格页改完价会把受影响区间带过来预填，但执行仍要人在这一页确认——重不重算由人决定。</p>
 */

type ViewId = 'totals' | 'costing' | 'stock' | 'price' | 'runs';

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
    hint: '铜板、铜杆与铜丝的库存数量、订单占用，以及按维护单价折算的库存价值与按铜价估值',
  },
  {
    id: 'price',
    label: '能源价格',
    hint: '通用价与车间专用价，按用能日期生效',
  },
  {
    id: 'runs',
    label: '成本重算',
    hint: '查看当前成本算到哪一步；补录数据或改了价格后，在这里重算并查看每次结果',
  },
];

function renderView(
  view: ViewId,
  recalcPreset: RecalcPreset | null,
  onRequestRecalc: (range: {from: string; to: string | null}) => void,
  onPresetUsed: () => void,
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void,
) {
  switch (view) {
    case 'totals': return <EnergyTotalsPanel onOpenRecords={onOpenRecords} />;
    case 'costing': return <CostingOrdersPanel />;
    case 'stock': return <CostingStocksPanel />;
    case 'price': return <EnergyPricePanel onRequestRecalc={onRequestRecalc} />;
    case 'runs':
      return <CostingRunsPanel preset={recalcPreset} onPresetUsed={onPresetUsed} />;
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
  // 价格页算出的受影响区间暂存在这一层：页签之间没有别的通道。
  const [recalcPreset, setRecalcPreset] = useState<RecalcPreset | null>(null);
  const active = VIEWS.find(entry => entry.id === view)!;

  const requestRecalc = ({from, to}: {from: string; to: string | null}) => {
    setRecalcPreset({from, to, reason: '价格变更后重算受影响区间'});
    setView('runs');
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
              onClick={() => setView(entry.id)}
            >
              {entry.label}
              {entry.blocked && <span className="en-view-pending">待接入</span>}
            </button>
          ))}
        </div>
      </header>

      {active.blocked
        ? <div className="en-blocked">
            <p className="en-blocked-title">{active.label}尚未接入</p>
            <p className="en-blocked-detail">{active.blocked}</p>
            <button type="button" className="button button-small" onClick={() => setView('totals')}>
              回到总量统计
            </button>
          </div>
        : renderView(view, recalcPreset, requestRecalc, () => setRecalcPreset(null), onOpenRecords)}
    </section>
  );
}
