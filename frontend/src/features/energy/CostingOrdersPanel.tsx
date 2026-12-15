import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type {
  CostComposition, CostOrderCostItem, CostOrderDetail, CostOrderItem, CostOrderPage, CostMissingItem,
} from '../../lib/api';
import {
  ACCOUNTING_STATE_LABELS, COST_ITEM_LABELS, COST_MISSING_LABELS, DELIVERY_RESULT_LABELS,
  PRODUCTION_RESULT_LABELS, PROFIT_BLOCKED_LABELS,
  labelOf, money, profitText, profitTone, sourceKeyText, ton,
} from './costingFormat';
import { today } from '../../lib/dataClock';
import './costing.css';
import './energy.css';

/**
 * 「订单盈亏」视图：S2-K03 列表 + S2-K04 依据。
 *
 * <p>估算毛利不是一个数字，是四道门都通过之后才给的结论：金额确认、成本完整、生产结束、
 * 订单未取消。任一道没过，页面就显示「—」并说明卡在哪——显示 0 元会被当成真实结果。</p>
 *
 * <p>口径也要写在脸上：本页只算材料与能源（{@code MATERIAL_AND_ENERGY_ONLY}），
 * 不含人工、折旧、厂房租金、其他制造费用。列名取「估算毛利」而不写「利润」：毛利天然
 * 意味着期间费用尚未扣减，而「利润 / 盈利」承诺的是完整经营结果，这里的数只是结算金额
 * 减去两类成本，免得有人拿它去签合同。</p>
 *
 * <p>成本再按<b>实际材料来源</b>分：自行生产的按投入材料与能源，外购成品只按采购价、
 * 不摊生产能耗。两者混在一起时，构成分开列，金额按各自来源计价，不用一个均价代替。</p>
 */

const PAGE_SIZE = 20;

const ACCOUNTING_OPTIONS = [
  {code: 'PENDING', label: '待核算'},
  {code: 'COMPLETED', label: '已核算'},
  {code: 'INCOMPLETE', label: '存在缺失项'},
];

export function CostingOrdersPanel({initialOrderId, onConsumeInitialOrder, onOpenDay, onOpenRecords}: {
  /** 从总量统计的分摊明细点订单号跳过来时要直接打开的订单。 */
  initialOrderId?: string | null;
  onConsumeInitialOrder?: () => void;
  /** 抽屉里点「能源分摊 #N」跳到当日结算单，带上分摊所属车间与业务日期。 */
  onOpenDay?: (workshopId: string, actualDate: string) => void;
  /** 成本明细为空时去「生产记录」补登；带车间与日期。 */
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
} = {}) {
  const [accountingState, setAccountingState] = useState('');
  const [page, setPage] = useState(1);
  const [data, setData] = useState<CostOrderPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [detailOrderId, setDetailOrderId] = useState<string | null>(initialOrderId ?? null);

  // 初始订单只消费一次，重挂载时不会再次自动弹出。
  useEffect(() => {
    if (initialOrderId) onConsumeInitialOrder?.();
  }, []);

  const controller = useRef<AbortController | null>(null);

  const load = useCallback(() => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    api.costingOrders({
      accountingState: accountingState || undefined,
      page,
      pageSize: PAGE_SIZE,
    }, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取订单盈亏失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
  }, [accountingState, page]);

  useEffect(() => { load(); }, [load]);
  useEffect(() => () => { controller.current?.abort(); }, []);

  const items = data?.items ?? [];
  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / PAGE_SIZE)) : 1;

  // 本页合计：只加「能出数」的行。算不出毛利的单子不进合计，也不拿 0 顶替——
  // 三张单里有一张缺依据，把另外两张相加说成「合计」就是在报一个不存在的数。
  const pageTotals = (() => {
    let settlement = 0; let cost = 0; let profit = 0;
    let settlementN = 0; let costN = 0; let profitN = 0;
    items.forEach(item => {
      if (item.applicableAmountYuan != null) { settlement += Number(item.applicableAmountYuan); settlementN += 1; }
      if (item.totalCostAmountYuan != null) { cost += Number(item.totalCostAmountYuan); costN += 1; }
      if (item.profitDisplayable && item.estimatedProfitYuan != null) {
        profit += Number(item.estimatedProfitYuan); profitN += 1;
      }
    });
    return {settlement, settlementN, cost, costN, profit, profitN};
  })();
  const fmtSum = (value: number) => `¥${value.toLocaleString('zh-CN', {minimumFractionDigits: 2, maximumFractionDigits: 2})}`;
  const run = data?.costRun;
  const noRun = !run || run.costRunId == null;

  return (
    <div className="en-cost">
      <div className="en-toolbar">
        <label className="en-field">
          <span>核算状态</span>
          <select value={accountingState} onChange={event => { setAccountingState(event.target.value); setPage(1); }}>
            <option value="">全部状态</option>
            {ACCOUNTING_OPTIONS.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <button type="button" className="button button-small en-add" onClick={load} disabled={loading}>
          {loading ? '读取中…' : '刷新'}
        </button>
      </div>

      {error && <p className="en-error">{error}</p>}

      {/* 口径放在表格之前、常驻显示：无论本次有没有核算运行，读者先要知道这个数算的是什么。
          两件事必须同时说到——算进了什么（材料 + 水电煤），以及没算进什么（人工、折旧、租金）。
          只说前者会让人高估完整度，只说后者又讲不清这个数到底含什么。 */}
      <p className="en-scope-banner" role="note">
        <span className="en-scope-banner-tag">盈亏口径</span>
        <span>
          <strong>估算毛利 = 结算金额 − 材料与能源成本</strong>。
          自产按投入材料与能源计价，外购成品按采购价、不摊生产能耗；
          人工、折旧、租金未计入，<strong>不等于净利润</strong>，不能作报价或结算依据。
        </span>
      </p>

      {/* 原先这里有一条「核算记录 #31 · 已完成 · 完成于…」的横幅，已按 2026-12-03 评审撤下：
          批次与完成时间回答的是「这些数是谁算的」，属审计信息，看价的人不需要每屏读一次。
          批次号仍在每行「核算状态」与「测算依据」抽屉里可追。
          仍要保留的是「没有核算」这个前提——没有它，表格里的空值会被当成 0。 */}
      {noRun && (
        <p className="en-notice">
          尚无核算记录：成本与估算毛利暂不显示。订单数量与交付日期正常显示；未核算不代表成本为零。
        </p>
      )}

      <div className="en-table-wrap">
        <table className="en-table">
          <thead>
            <tr>
              <th>订单</th>
              <th>需求数量</th>
              <th title="交期，以及生产与交付各自进行到哪里">交付与生产</th>
              <th>核算状态</th>
              <th title="用于与成本比较的金额：约定金额已确认则采用约定金额，否则采用合同金额">结算金额</th>
              <th title="材料费与车间能源成本之和；依据齐全时即为最终数，仍缺项时会在估算毛利一列注明">成本合计</th>
              <th title="结算金额 − 材料与车间能源成本。人工、折旧、租金未扣，所以是毛利，不是净利">估算毛利</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && <tr><td className="en-empty" colSpan={8}>读取中…</td></tr>}
            {data && items.length === 0 && (
              <tr><td className="en-empty" colSpan={8}>当前筛选下没有订单。</td></tr>
            )}
            {items.map(item => (
              <OrderRow key={item.orderId} item={item} onDetail={() => setDetailOrderId(item.orderId)} />
            ))}
          </tbody>
          {/* 合计行只在有多于一单时出现：只有一张单时，它和上面那行是同一组数，再看一遍没意义。 */}
          {items.length > 1 && (
            <tfoot>
              <tr className="en-sum-row">
                {/* 合并前四列：空 <td /> 在自动布局下会塌到零宽，导致合计行各列与表头错位。
                    合并成一个单元格并由表头定列宽，后面的金额才会落在各自的列上。 */}
                <td colSpan={4}>本页合计（{items.length} 单）</td>
                <td className="en-mono en-col-money">
                  {pageTotals.settlementN === items.length
                    ? fmtSum(pageTotals.settlement)
                    : <span className="en-muted">{pageTotals.settlementN}/{items.length} 单可算</span>}
                </td>
                <td className="en-mono en-col-money">
                  {pageTotals.costN === items.length
                    ? fmtSum(pageTotals.cost)
                    : <span className="en-muted">{pageTotals.costN}/{items.length} 单可算</span>}
                </td>
                <td className="en-mono en-col-money">
                  {pageTotals.profitN === items.length
                    ? <span className={pageTotals.profit >= 0 ? 'en-pnl en-pnl-profit' : 'en-pnl en-pnl-loss'}>
                        {/* 箭头与行内一致：单行用 ↑ 结余 / ↓ 缺口，合计若只给颜色，
                            色弱用户和黑白打印就看不出方向。 */}
                        {pageTotals.profit > 0 ? '↑ ' : pageTotals.profit < 0 ? '↓ ' : ''}{fmtSum(pageTotals.profit)}
                      </span>
                    : <span className="en-muted">{pageTotals.profitN}/{items.length} 单可算</span>}
                </td>
                <td />
              </tr>
            </tfoot>
          )}
        </table>
      </div>

      {data && (
        <div className="en-pager">
          <div>
            <button type="button" className="button button-small" disabled={page <= 1}
                    onClick={() => setPage(value => Math.max(1, value - 1))}>上一页</button>
            <span className="en-pager-index">第 {page} / {totalPages} 页</span>
            <button type="button" className="button button-small" disabled={page >= totalPages}
                    onClick={() => setPage(value => Math.min(totalPages, value + 1))}>下一页</button>
          </div>
          <span className="en-hint">共 {data.total ?? 0} 张订单</span>
        </div>
      )}

      {detailOrderId && (
        <OrderCostDrawer orderId={detailOrderId} onClose={() => setDetailOrderId(null)}
                         onOpenDay={onOpenDay} onOpenRecords={onOpenRecords} />
      )}
    </div>
  );
}

function OrderRow({item, onDetail}: {item: CostOrderItem; onDetail: () => void}) {
  // 这里显示的后端给的原因，不由前端推断：原因码有六种，猜错一种就把人指到错的地方。
  // 原因跟着「—」写在同一个格子里，不再单占一列——单占一列时，能算出数的行那一列
  // 全是破折号，占着宽度什么也没说。
  const reason = item.profitBlockedReason ? labelOf(PROFIT_BLOCKED_LABELS, item.profitBlockedReason) : null;
  const amountUnconfirmed = !item.amountConfirmed && item.agreedAmountYuan == null;
  return (
    <tr className={item.profitDisplayable ? undefined : 'en-row-gap'}>
      <td>
        <strong>{item.orderNo}</strong>
        <span className="en-scope-detail">{item.customerName}</span>
      </td>
      <td className="en-mono">{ton(item.requiredQuantityTon)}<span className="en-unit">吨</span></td>
      {/* 交期与生产、交付合在一格：它们回答的是同一件事「这单做到哪了」。
          分两列时读者要先看日期、再跳到右边看进度，而两者本来要一起读。 */}
      <td>
        <span className="en-mono">{item.dueDate}</span>
        <span className="en-scope-detail">
          {labelOf(PRODUCTION_RESULT_LABELS, item.productionResult)}
          {' · '}{labelOf(DELIVERY_RESULT_LABELS, item.deliveryResult)}
        </span>
      </td>
      <td>
        <span className={`en-badge ${item.accountingState === 'COMPLETED' ? 'en-badge-complete'
          : item.accountingState === 'INCOMPLETE' ? 'en-badge-partial' : ''}`}>
          {labelOf(ACCOUNTING_STATE_LABELS, item.accountingState)}
        </span>
      </td>
      <td className="en-mono">
        {item.applicableAmountYuan != null ? money(item.applicableAmountYuan) : '—'}
        {amountUnconfirmed && <span className="en-scope-detail en-missing">未确认</span>}
      </td>
      <td className="en-mono">
        {item.totalCostAmountYuan != null
          ? money(item.totalCostAmountYuan)
          : <span className="en-missing">待补充</span>}
        {/* 两者相等时不写这一行：同一笔钱抄两遍，读者还得先判断哪个是准的。 */}
        {item.knownCostAmountYuan != null && item.knownCostAmountYuan !== item.totalCostAmountYuan && (
          <span className="en-scope-detail">已归集 {money(item.knownCostAmountYuan)}</span>
        )}
      </td>
      <td className="en-mono">
        {item.profitDisplayable
          ? (
            <span className={`en-pnl en-pnl-${profitTone(item.estimatedProfitYuan)}`}>
              {profitText(item.estimatedProfitYuan)}
            </span>
          )
          : (
            <>
              <span className="en-muted" title={reason ?? undefined}>—</span>
              {reason && <span className="en-scope-detail en-diff-note">{reason}</span>}
            </>
          )}
      </td>
      <td>
        <button type="button" className="en-link" onClick={onDetail}>测算依据</button>
      </td>
    </tr>
  );
}

/** 全为 0 的构成不占版面：没有成品成本或全部为零时，这一节只会写几行「¥0.00」。 */
function hasComposition(value: CostComposition): boolean {
  return Number(value.selfMaterialYuan ?? 0) > 0
    || Number(value.selfEnergyYuan ?? 0) > 0
    || Number(value.purchasedYuan ?? 0) > 0
    || Number(value.otherYuan ?? 0) > 0;
}

/** 抬头状态：能不能出估算毛利。tone 沿用结算单那三档，颜色含义保持一致。 */
function orderState(row: {cancelled: boolean; profitDisplayable: boolean; profitBlockedReason: string | null} | null)
  : {label: string; tone: 'ok' | 'warn' | 'muted'} {
  if (!row) return {label: '读取中', tone: 'muted'};
  if (row.cancelled) return {label: '已取消', tone: 'muted'};
  if (row.profitDisplayable) return {label: '可出估算毛利', tone: 'ok'};
  if (row.profitBlockedReason === 'PRODUCTION_NOT_COMPLETED') return {label: '待生产完成', tone: 'warn'};
  return {
    label: row.profitBlockedReason === 'COST_INCOMPLETE' ? '成本项待补齐' : '当前暂不计算估算毛利',
    tone: 'warn',
  };
}

/** 毛利状态：把「为什么暂时给不出估算毛利」翻成一句状态词，而不是照搬整句原因。 */
function profitStatusLabel(row: {profitDisplayable: boolean; profitBlockedReason: string | null}): string {
  if (row.profitDisplayable) return '可出估算毛利';
  switch (row.profitBlockedReason) {
    case 'PRODUCTION_NOT_COMPLETED': return '待生产完成';
    case 'COST_INCOMPLETE': return '成本项待补齐';
    case 'AMOUNT_UNCONFIRMED': return '待确认金额';
    case 'COST_RUN_MISSING': return '待核算';
    case 'CANCELLED': return '已取消';
    default: return '当前暂不计算估算毛利';
  }
}

function OrderCostDrawer({orderId, onClose, onOpenDay, onOpenRecords}: {
  orderId: string;
  onClose: () => void;
  onOpenDay?: (workshopId: string, actualDate: string) => void;
  /** 成本明细为空（尚无产出、领料、能源归属）时，去「生产记录」补登当天记录。 */
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
}) {
  const [data, setData] = useState<CostOrderDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const controller = useRef<AbortController | null>(null);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') onClose(); };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  useEffect(() => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    api.costingOrderDetail(orderId, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取盈亏依据失败。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
    return () => current.abort();
  }, [orderId]);

  // 抬头那个状态徽标说的是「这一单能不能出数」，取的是后端给的门禁结论，不在这里重新判断。
  const state = orderState(data ? {
    cancelled: data.cancelled,
    profitDisplayable: data.profitDisplayable,
    profitBlockedReason: data.profitBlockedReason,
  } : null);
  const blockedReason = data?.profitBlockedReason
    ? labelOf(PROFIT_BLOCKED_LABELS, data.profitBlockedReason) : null;
  const sameAmount = data != null && data.amount.contractAmountYuan != null
    && data.amount.contractAmountYuan === data.amount.agreedAmountYuan;
  // 金额为 0 的计费项（如铜丝车间常年不用的煤气）没有可读信息，不逐条列出也不计入笔数。
  const shownCostItems = data
    ? data.costItems.filter(line => !(line.amountYuan != null && Number(line.amountYuan) === 0))
    : [];
  // 摘要句已经写出「结算金额 − 成本合计」时，金额格再把同一个数抄一遍是重复；
  // 只有摘要句没给这些数（不可出毛利 / 合同与约定不同）时才补信息格。
  const showFacts = data != null && (!data.profitDisplayable || !sameAmount);

  // 构成几行相加与成本合计的差额：后端把「拆不出来源」的钱留在合计里、不硬摊到某一行，
  // 所以这个差可能不为 0。它必须被说出来——否则读者只看到几行加不平，会以为算错了。
  const compositionGap = data?.costComposition && data.cost.totalCostAmountYuan != null
    ? Number(data.cost.totalCostAmountYuan) - Number(data.costComposition.totalYuan ?? 0)
    : 0;

  // 估算毛利暂不可计算时，用一句短话把卡在哪说清：金额 / 成本各缺什么。
  // 后端 blockedReason 是长句（「约定金额未确认」…），这里只拼关键因子，不照搬。
  const profitReasonPieces: string[] = [];
  if (data) {
    if (data.profitBlockedReason === 'AMOUNT_UNCONFIRMED') profitReasonPieces.push('约定金额未确认');
    if (data.profitBlockedReason === 'COST_INCOMPLETE'
      || data.costItems.length === 0
      || data.cost.totalCostAmountYuan == null) {
      profitReasonPieces.push('成本项待补齐');
    }
  }
  const profitReason = profitReasonPieces.join('，');

  // 缺失项区用短名 + 一句结论，不再把后端长句原样铺在底部（「约定金额尚未确认」那里
  // 会重复解释一遍）。短名表里没有的 code 回退用后端 message 的首句。
  const missingBrief = (item: CostMissingItem): string =>
    item.code === 'ORDER_COST_NOT_COVERED'
      ? (data?.profitBlockedReason === 'AMOUNT_UNCONFIRMED' ? '约定金额未确认' : '成本项待补齐')
      : (COST_MISSING_LABELS[item.code] ?? (item.message?.split('。')[0] ?? item.message ?? ''));

  // 「去生产记录补登」的落点：最早一条未完成计划任务的日期与车间（接口下发）。
  // 生产记录只能补「已经发生」的日期——计划日期还没到（晚于数据当日）就不给跳转，
  // 把入口留到那天再出现；否则会把人带到未来那一天的补登表单，什么都补不了。
  // 没有计划任务时退到交期当天、车间一，仍受同一个「不晚于今天」的限制。
  const pendingDate = data
    ? (data.firstPendingProductionDate ?? data.dueDate)
    : null;
  const recordsTarget: {workshopId: string; actualDate: string} | null =
    data && pendingDate && pendingDate <= today()
      ? {workshopId: data.firstPendingProductionDate ? (data.firstPendingWorkshopId ?? '1') : '1', actualDate: pendingDate}
      : null;


  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer en-sheet en-order-sheet" onClick={event => event.stopPropagation()}
             role="dialog" aria-label="订单盈亏依据">
        <header className="en-sheet-head">
          <div>
            <h3>{data ? `${data.orderNo} · ${data.customerName}` : `订单 #${orderId}`}</h3>
            <p className="en-sheet-meta">
              {data && `需求 ${ton(data.requiredQuantityTon)} 吨 · 交期 ${data.dueDate}`}
            </p>
          </div>
          <div className="en-sheet-head-right">
            {/* 状态跟着抬头走，与结算单同一节律：先知道「这一单能不能出数」，再往下看数。 */}
            {data && <span className={`en-state en-state-${state.tone}`}>{state.label}</span>}
            <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
          </div>
        </header>
        <div className="en-drawer-body en-sheet-body">
          {error && <p className="en-error">{error}</p>}
          {loading && !data && <p className="en-hint">读取中…</p>}

          {data && (
            <>
              {/* 状态行拆成三段：订单做到哪了 / 成本算没算 / 毛利为什么还不给。
                  原先挤在抬头一行里用「·」串着，三个性质不同的问题混成一串读不出层次。 */}
              <dl className="en-order-status">
                <div>
                  <dt>订单状态</dt>
                  <dd>{labelOf(PRODUCTION_RESULT_LABELS, data.productionResult)} / {labelOf(DELIVERY_RESULT_LABELS, data.deliveryResult)}</dd>
                </div>
                <div>
                  <dt>成本状态</dt>
                  <dd>{labelOf(ACCOUNTING_STATE_LABELS, data.accountingState)}</dd>
                </div>
                <div>
                  <dt>毛利状态</dt>
                  <dd>{profitStatusLabel(data)}</dd>
                </div>
              </dl>

              {data.cancelled && (
                <p className="en-notice">订单已取消：已发生的成本照常保留，但不再计算估算毛利。</p>
              )}
              {/* 主角是估算毛利：一个数占满视觉重量，下面一句结论说清它是拿哪两个数减出来的。
                  金额与成本不再各占一节——它们是这句话的两个操作数，拆成两块读者得自己拼。 */}
              <section className="en-summary">
                <p className="en-summary-label">估算毛利</p>
                {/* 待生产完成时不给数字也不写「暂不可用」：那三个字像「算不出来」，
                    而这里其实是按口径「还没到算的时候」。 */}
                <p className={`en-summary-amount${data.profitDisplayable ? ` en-summary-pnl-${profitTone(data.estimatedProfitYuan)}` : ' en-summary-amount-na'}`}>
                  {data.profitDisplayable
                    ? (data.estimatedProfitYuan != null
                      ? <><span className="en-cur">¥</span>{money(data.estimatedProfitYuan).slice(1)}</>
                      : '当前暂不计算估算毛利')
                    : (data.profitBlockedReason === 'PRODUCTION_NOT_COMPLETED'
                      ? '待生产完成后计算'
                      : (data.profitBlockedReason === 'COST_INCOMPLETE' ? '待成本项补齐'
                        : (profitReason ? '暂不计算估算毛利' : '当前暂不计算估算毛利')))}
                </p>

                <p className="en-summary-line">
                  {data.profitDisplayable
                    ? <>{data.amount.applicableAmountYuan != null
                        ? `结算金额 ${money(data.amount.applicableAmountYuan)}`
                        : '结算金额未确认'}
                        {' − 材料与能源成本 '}
                        {data.cost.totalCostAmountYuan != null ? money(data.cost.totalCostAmountYuan) : '待补充'}
                        {'。人工、折旧、租金未计入，不是净利润。'}</>
                    : (data.profitBlockedReason === 'PRODUCTION_NOT_COMPLETED'
                      ? '该订单尚未生产结束，暂不计算估算毛利。'
                      : (data.profitBlockedReason === 'COST_INCOMPLETE'
                        ? '原因：成本项待补齐。'
                        : (profitReason
                          ? `原因：${profitReason}。`
                          : (blockedReason ? `原因：${blockedReason}。` : '当前暂不计算估算毛利。'))))}
                </p>

                {showFacts && (
                  <dl className="en-summary-facts">
                    {!sameAmount && (
                      <div>
                        <dt>合同金额</dt>
                        <dd>{money(data.amount.contractAmountYuan)}</dd>
                      </div>
                    )}
                    {!sameAmount && (
                      <div>
                        <dt>约定金额</dt>
                        <dd>
                          {money(data.amount.agreedAmountYuan)}
                          {data.amount.confirmed
                            ? <span className="en-scope-tag">已确认</span>
                            : <span className="en-scope-tag en-scope-tag-warn">未确认</span>}
                        </dd>
                      </div>
                    )}
                    {sameAmount && !data.profitDisplayable && (
                      <div>
                        <dt>结算金额</dt>
                        <dd>{money(data.amount.contractAmountYuan)}</dd>
                      </div>
                    )}
                    {!data.profitDisplayable && (
                      <div>
                        <dt>成本合计</dt>
                        <dd>
                          {data.cost.totalCostAmountYuan != null
                            ? money(data.cost.totalCostAmountYuan)
                            : <span className="en-missing">待补充</span>}
                        </dd>
                      </div>
                    )}
                  </dl>
                )}
              </section>

              {/* 成本构成：与上面「成本合计」是同一笔钱的两个视角。合计回答多少，
                  构成回答来自自产还是外购。每一行都是加数，加起来必须等于成本合计。

                  能源因此不能写成「含在材料成本内」的注脚：它是材料之外的另一块钱，
                  写成注脚，上面几行加起来就比成本合计少一块，差额会被读成算错了。
                  （2026-12-08 修：此前正是这样，¥126.69 只出现在小字里，两行相加对不上合计。） */}
              {data.costComposition && hasComposition(data.costComposition) && (
                <section className="en-sheet-section">
                  {/* 成本依据不全时，这笔构成只是「可追溯到的部分」，标题直接写明，
                      不再只在「自产能源成本」一行后面挂小旗子。 */}
                  <p className="en-sheet-subtitle">
                    成本构成{!data.costComposition.complete && '（仅可追溯部分）'}
                  </p>
                  <div className="en-composition">
                    {Number(data.costComposition.selfMaterialYuan ?? 0) > 0 && (
                      <div className="en-composition-row">
                        <span>自产材料成本</span>
                        <strong>{money(data.costComposition.selfMaterialYuan)}</strong>
                      </div>
                    )}
                    {Number(data.costComposition.selfEnergyYuan ?? 0) > 0 && (
                      <div className="en-composition-row">
                        <span>自产能源成本</span>
                        <strong>{money(data.costComposition.selfEnergyYuan)}</strong>
                      </div>
                    )}
                    {Number(data.costComposition.purchasedYuan ?? 0) > 0 && (
                      <div className="en-composition-row">
                        <span>外购成品采购成本</span>
                        <strong>{money(data.costComposition.purchasedYuan)}</strong>
                      </div>
                    )}
                    {Number(data.costComposition.otherYuan ?? 0) > 0 && (
                      <div className="en-composition-row">
                        <span>期初与其他来源</span>
                        <strong>{money(data.costComposition.otherYuan)}</strong>
                      </div>
                    )}
                  </div>
                  {compositionGap > 0.005 && (
                    <p className="en-composition-note">
                      另有 {money(compositionGap.toFixed(2))} 的成本项查不到入库来源，
                      没有硬摊到上面某一行，所以几行相加小于成本合计。
                    </p>
                  )}
                  {/* 脚注只留读者要用的计价口径。「每行都是加数」「能源不从材料成本里倒挤」
                      是这条规则当初出错的补丁说明，业务读者不需要，压成一行。 */}
                  <p className="en-sheet-foot">
                    自产按投入材料与能源计价，外购只按采购价、不含生产能耗。
                  </p>
                </section>
              )}

              {/* 一点来源都拆不出来的订单（例如从没有入库依据的存货发货）：不静默省略整节，
                  否则读者会以为这单发生了 0 元成本。只说明「知道合计、不知道来自哪」。 */}
              {!data.costComposition && data.costItems.length > 0 && (
                <section className="en-sheet-section">
                  <p className="en-sheet-subtitle">成本构成</p>
                  <p className="en-sheet-row-text">
                    本单的成本项没有来源拆分记录，只知道合计
                    {data.cost.totalCostAmountYuan != null && ` ${money(data.cost.totalCostAmountYuan)}`}，
                    拆不出自产与外购。
                  </p>
                </section>
              )}

              <section className="en-sheet-section">
                {data.costItems.length === 0 ? (
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">成本明细</span>
                    <span className="en-sheet-row-text">
                      当前无可核算成本项。已排产，但尚未形成产出、领料或能源归属。
                    </span>
                    {recordsTarget && onOpenRecords && (
                      <button type="button" className="en-link en-sheet-row-link"
                              onClick={() => onOpenRecords(recordsTarget)}>
                        {`去生产记录补登（${recordsTarget.actualDate}）`}
                      </button>
                    )}
                    {!recordsTarget && pendingDate && (
                      <span className="en-sheet-row-note">
                        {`计划生产日期 ${pendingDate} 尚未到，到期后再补登。`}
                      </span>
                    )}
                  </p>
                ) : shownCostItems.length === 0 ? (
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">成本明细</span>
                    <span className="en-sheet-row-text">本单计费项金额均为 0，无实际成本。</span>
                  </p>
                ) : (
                  // 明细默认收起：业务员要的是上面那个数；要追账的人点一下再展开。
                  <details className="en-sheet-details">
                    <summary>
                      <span className="en-sheet-summary-title">成本明细</span>
                      <span className="en-sheet-summary-aside">
                        {shownCostItems.length} 笔
                      </span>
                    </summary>
                    <div className="en-table-wrap">
                      <table className="en-table en-table-statement">
                        <thead>
                          <tr>
                            <th>类型</th><th>日期</th><th>来源</th>
                            <th className="en-col-money">金额</th><th className="en-col-ref">依据</th>
                          </tr>
                        </thead>
                        <tbody>
                          {shownCostItems.map(line => (
                            <CostItemRow key={line.orderCostItemId} line={line} onOpenDay={onOpenDay} />
                          ))}
                        </tbody>
                      </table>
                    </div>
                  </details>
                )}
              </section>

              {data.missingItems.length > 0 && (
                <section className="en-sheet-section">
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">缺失项</span>
                    <span className="en-sheet-row-text">
                      缺失 {data.missingItems.length} 项：{data.missingItems.map(missingBrief).join('；')}。
                      确认并补齐成本后重新核算。
                    </span>
                  </p>
                </section>
              )}

            </>
          )}
        </div>
      </aside>
    </div>
  );
}

/** 依据格的悬停说明：把「成本流水 / 能源分摊」的全称补出来，行内只留编号。 */
function refTitle(line: CostOrderCostItem): string | undefined {
  if (line.stockCostLedgerId) return `库存成本记录 #${line.stockCostLedgerId}（成本流水抽屉可查这笔钱怎么算出来）`;
  if (line.energyAllocationId) return `能源分摊记录 #${line.energyAllocationId}（点击查看当日结算单）`;
  return undefined;
}

function CostItemRow({line, onOpenDay}: {
  line: CostOrderCostItem;
  onOpenDay?: (workshopId: string, actualDate: string) => void;
}) {
  return (
    <tr className={line.missingItems.length > 0 ? 'en-row-gap' : undefined}>
      <td>{labelOf(COST_ITEM_LABELS, line.itemType)}</td>
      <td className="en-mono">{line.businessDate}</td>
      <td className="en-mono" title={line.sourceKey}>{sourceKeyText(line.sourceKey)}</td>
      <td className="en-mono en-col-money">{money(line.amountYuan)}
        {line.missingItems.length > 0 && <span className="en-scope-detail en-missing">已知部分</span>}
      </td>
      {/* 这里不能用 en-scope-detail：那个类是 display:block，套在 td 上会让浏览器
          另建匿名单元格，整张表行高被拉到 84px。单元格里只用颜色与字号。 */}
      {/* 列头已经叫「依据」，格子里再写「库存成本记录 #94」等于把列名重复一遍，
          还挤得别的格子没地方。只留编号；想知道是哪种记录，悬停看全称。 */}
      <td className="en-cost-ref" title={refTitle(line)}>
        {line.stockCostLedgerId && <span>成本流水 #{line.stockCostLedgerId}</span>}
        {line.energyAllocationId && (
          line.allocationWorkshopId && onOpenDay
            ? <button type="button" className="en-link"
                      title={`${refTitle(line) ?? ''}；查看当日能源分摊明细`}
                      onClick={() => onOpenDay(line.allocationWorkshopId as string, line.businessDate)}>
                能源分摊 #{line.energyAllocationId}
              </button>
            : <span>能源分摊 #{line.energyAllocationId}</span>
        )}
        {!line.stockCostLedgerId && !line.energyAllocationId && <span className="en-muted">无</span>}
      </td>
    </tr>
  );
}

