import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type {
  CostEnergyPool, CostOrderCostItem, CostOrderDetail, CostOrderItem, CostOrderPage, CostMissingItem,
} from '../../lib/api';
import {
  ACCOUNTING_STATE_LABELS, COST_ITEM_LABELS, DELIVERY_RESULT_LABELS,
  PRODUCTION_RESULT_LABELS, PROFIT_BLOCKED_LABELS, RUN_STATUS_LABELS,
  labelOf, missingText, money, profitText, profitTone, sourceKeyText, ton,
} from './costingFormat';
import './costing.css';
import './energy.css';

/**
 * 「订单成本测算」视图：S2-K03 列表 + S2-K04 依据。
 *
 * <p>差额不是一个数字，是四道门都通过之后才给的结论：金额确认、成本完整、生产结束、
 * 订单未取消。任一道没过，页面就显示「—」并说明卡在哪——显示 0 元差额会被当成真实结果。</p>
 *
 * <p>口径也要写在脸上：本页只算材料与能源（{@code MATERIAL_AND_ENERGY_ONLY}），
 * 不含人工、折旧、厂房租金、其他制造费用。所以页面上不出现「利润」「盈亏」这两个词：
 * 它们承诺的是完整经营结果，而这里的数是这两项之后的结余。同一个意思换一种说法，
 * 免得有人拿它去签合同。</p>
 */

const PAGE_SIZE = 20;

const ACCOUNTING_OPTIONS = [
  {code: 'PENDING', label: '待核算'},
  {code: 'COMPLETED', label: '已核算'},
  {code: 'INCOMPLETE', label: '存在缺失项'},
];

export function CostingOrdersPanel() {
  const [accountingState, setAccountingState] = useState('');
  const [page, setPage] = useState(1);
  const [data, setData] = useState<CostOrderPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [detailOrderId, setDetailOrderId] = useState<string | null>(null);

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
        setError(cause instanceof ApiError ? cause.message : '读取订单成本测算失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
  }, [accountingState, page]);

  useEffect(() => { load(); }, [load]);
  useEffect(() => () => { controller.current?.abort(); }, []);

  const items = data?.items ?? [];
  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / PAGE_SIZE)) : 1;
  const run = data?.costRun;
  const noRun = !run || run.costRunId == null;

  // 车间一能源去向与订单列表分开取：它按批次算，不随筛选条件变化，
  // 若塞进列表响应，翻页时会被重复计算一遍，且某一页为空时会连带看不到去向。
  const [pool, setPool] = useState<CostEnergyPool | null>(null);
  useEffect(() => {
    const current = new AbortController();
    api.costingEnergyPool(null, current.signal)
      .then(result => { if (!current.signal.aborted) setPool(result.data); })
      // 去向是补充信息：取不到就整块不显示，不拿它把整页变成错误页。
      .catch(() => { if (!current.signal.aborted) setPool(null); });
    return () => current.abort();
  }, [load]);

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

      {/* 口径放在表格之前、常驻显示：无论本次有没有核算运行，读者先要知道这个差额算的是什么。
          两件事必须同时说到——算进了什么（材料 + 水电煤），以及没算进什么（人工、折旧、租金）。
          只说前者会让人高估完整度，只说后者又讲不清这个数到底含什么。 */}
      <p className="en-scope-banner" role="note">
        <span className="en-scope-banner-tag">成本测算范围</span>
        <span>
          本页只计入<strong>材料费（铜板、铜杆）与车间水电煤</strong>；
          人工、折旧、厂房租金及其他制造费用<strong>均未计入</strong>。
          因此下方的「材料与能源差额」只是这两类成本的比较结果，<strong>不是订单利润</strong>，
          可用于横向比较订单的料、能成本高低，不能作为对外报价或结算依据。
        </span>
      </p>

      {noRun
        ? (
          <p className="en-notice">
            尚无核算记录：成本与差额暂不显示。订单数量与交付日期正常显示；未核算不代表成本为零。
          </p>
        )
        : (
          <p className="en-cost-run">
            <span className="en-badge en-badge-current">核算记录 #{run.costRunId}</span>
            <span>{labelOf(RUN_STATUS_LABELS, run.status)}</span>
            {run.completedAt && <span className="en-muted">完成于 {run.completedAt.replace('T', ' ').slice(0, 19)}</span>}
          </p>
        )}

      {pool && <EnergyPoolStrip pool={pool} />}

      <div className="en-table-wrap">
        <table className="en-table">
          <thead>
            <tr>
              <th>订单</th>
              <th>需求数量</th>
              <th>交付日期</th>
              <th>生产完成情况</th>
              <th>核算状态</th>
              <th title="用于与成本比较的金额：约定金额已确认则采用约定金额，否则采用合同金额">结算金额</th>
              <th title="材料费与车间能源成本之和；依据齐全时即为最终数，仍缺项时会在差额一列注明">成本合计</th>
              <th title="结算金额 − 成本合计。口径仅材料与能源，不含人工、折旧、租金，不是订单利润">材料与能源差额</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && <tr><td className="en-empty" colSpan={9}>读取中…</td></tr>}
            {data && items.length === 0 && (
              <tr><td className="en-empty" colSpan={9}>无匹配订单。</td></tr>
            )}
            {items.map(item => (
              <OrderRow key={item.orderId} item={item} onDetail={() => setDetailOrderId(item.orderId)} />
            ))}
          </tbody>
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
        <OrderCostDrawer orderId={detailOrderId} onClose={() => setDetailOrderId(null)} />
      )}
    </div>
  );
}

/**
 * 车间一能源去向：一条等式，右端四项相加应等于左端投入。
 *
 * <p>为什么不做成四张指标卡：四个数并不是四个独立指标，它们是一次分配的结果。
 * 排成等式，读的人自然会去看「加起来对不对」；排成卡片，只会去比较哪个数大。</p>
 *
 * <p>两处必须说出来：差额不为 0（链条有环节未记账）与依据不完整（只能还原可追溯的部分）。
 * 反过来，这两件都成立时也不能装作没看见——所以它们各自占一行，而不是塞进悬停提示。</p>
 */
function EnergyPoolStrip({pool}: {pool: CostEnergyPool}) {
  // 没核算过时页面上已经有「尚无核算记录」，这里不再重复一遍。
  if (!pool.available) {
    if (pool.status === 'NOT_RUN') return null;
    return (
      <p className="en-pool-note">
        本批次未记录车间一能源去向，重新核算后生成。
      </p>
    );
  }
  return (
    <div className={`en-pool${pool.balanced ? '' : ' en-pool-off'}`}>
      <div className="en-pool-head">
        <span className="en-pool-title">车间一能源去向</span>
        <span className="en-pool-sub">
          累计至核算记录 #{pool.costRunId}
          {pool.rule ? ` · 规则 v${pool.rule.version}` : ''}
        </span>
      </div>
      <div className="en-pool-line">
        <span className="en-pool-item en-pool-in">
          <span>投入</span>
          <b>{money(pool.investedYuan)}</b>
        </span>
        <span className="en-pool-eq">=</span>
        <span className="en-pool-item">
          <span>进入订单</span>
          <b>{money(pool.toOrdersYuan)}</b>
        </span>
        <span className="en-pool-plus">+</span>
        <span className="en-pool-item">
          <span>铜丝在库</span>
          <b>{money(pool.inWireStockYuan)}</b>
        </span>
        <span className="en-pool-plus">+</span>
        <span className="en-pool-item">
          <span>铜杆在库</span>
          <b>{money(pool.inRodStockYuan)}</b>
        </span>
        <span className="en-pool-plus">+</span>
        <span className="en-pool-item">
          <span>已领未入库</span>
          <b>{money(pool.inProgressYuan)}</b>
        </span>
      </div>
      {!pool.balanced && (
        <p className="en-pool-warn">
          四个去向相加与投入相差 {money(pool.differenceYuan)}，说明链条上有环节没有记账。
        </p>
      )}
      {!pool.complete && (
        <p className="en-pool-note">
          还原额只包含可追溯的部分，去向合计可能小于实际投入。
          {pool.missingItems.length > 0 && (
            <span className="en-pool-missing" title={pool.missingItems.map(item => item.message).join('；')}>
              {' '}缺项 {pool.missingItems.length} 项
            </span>
          )}
        </p>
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
      <td className="en-mono">{item.dueDate}</td>
      <td>
        {labelOf(PRODUCTION_RESULT_LABELS, item.productionResult)}
        <span className="en-scope-detail">{labelOf(DELIVERY_RESULT_LABELS, item.deliveryResult)}</span>
      </td>
      <td>
        <span className={`en-badge ${item.accountingState === 'COMPLETED' ? 'en-badge-complete'
          : item.accountingState === 'INCOMPLETE' ? 'en-badge-partial' : ''}`}>
          {labelOf(ACCOUNTING_STATE_LABELS, item.accountingState)}
        </span>
      </td>
      <td className="en-mono">
        {item.applicableAmountYuan != null ? money(item.applicableAmountYuan) : '—'}
        {amountUnconfirmed && <span className="en-scope-detail en-missing">尚未确认</span>}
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

function OrderCostDrawer({orderId, onClose}: {orderId: string; onClose: () => void}) {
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
        setError(cause instanceof ApiError ? cause.message : '读取成本测算依据失败。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
    return () => current.abort();
  }, [orderId]);

  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer" onClick={event => event.stopPropagation()}
             role="dialog" aria-label="订单成本测算依据">
        <header className="en-drawer-head">
          <div>
            <h3>{data ? `${data.orderNo} · ${data.customerName}` : `订单 #${orderId}`}</h3>
            <p className="en-detail-basis">
              {data && `需求 ${ton(data.requiredQuantityTon)} 吨 · 交期 ${data.dueDate} · `}
              {data && labelOf(PRODUCTION_RESULT_LABELS, data.productionResult)}
              {data && ` · ${labelOf(ACCOUNTING_STATE_LABELS, data.accountingState)}`}
            </p>
          </div>
          <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
        </header>
        <div className="en-drawer-body">
          {error && <p className="en-error">{error}</p>}
          {loading && !data && <p className="en-hint">读取中…</p>}

          {data && (
            <>
              {data.cancelled && (
                <p className="en-notice">订单已取消：保留历史实际与已发生成本，不计算也不展示差额。</p>
              )}
              {data.recalculationPending && (
                <p className="en-notice">
                  成本依据仍有缺失，下方显示的是已归集部分。补齐数据后重新核算，方可给出成本合计与差额。
                </p>
              )}

              <section className="en-detail-block">
                <h4>金额</h4>
                <dl className="en-detail-pairs">
                  <dt>合同金额</dt><dd>{money(data.amount.contractAmountYuan)}</dd>
                  <dt>约定金额</dt>
                  <dd>
                    {money(data.amount.agreedAmountYuan)}
                    {data.amount.confirmed
                      ? <span className="en-scope-tag">已确认</span>
                      : <span className="en-scope-tag en-scope-tag-warn">未确认</span>}
                  </dd>
                  {/* 只写「用的是哪一个」，不把金额再抄一遍：同一个数字在屏上出现两次，
                      读者要花时间去确认它们是不是同一个数。 */}
                  <dt>与成本比较采用</dt>
                  <dd>{data.amount.agreedAmountYuan != null ? '约定金额' : '合同金额（未填约定金额）'}</dd>
                </dl>
              </section>

              <section className="en-detail-block">
                <h4>
                  成本
                  {/* 口径只在这里点一下，不再另起一行写整句：表格上方那面横幅已经把范围说全了，
                      抽屉里重复一遍只是让每张单都多读一句同样的话。 */}
                  {data.calculationScope === 'MATERIAL_AND_ENERGY_ONLY'
                    ? <span className="en-scope-chip" title="人工、折旧、厂房租金及其他制造费用均未计入">材料 + 能源口径</span>
                    : <span className="en-scope-chip">{data.calculationScope}</span>}
                </h4>
                <dl className="en-detail-pairs">
                  {/* 与列表同一规矩：两者相等时只写「成本合计」。相等说明依据齐全，
                      再把同一个数抄成两行，读者还得先判断哪一行是准的。 */}
                  {data.cost.knownCostAmountYuan !== data.cost.totalCostAmountYuan && (
                    <>
                      <dt>已归集成本</dt><dd>{money(data.cost.knownCostAmountYuan)}</dd>
                    </>
                  )}
                  <dt>成本合计</dt>
                  <dd>{data.cost.totalCostAmountYuan != null
                    ? money(data.cost.totalCostAmountYuan)
                    : <span className="en-missing">待补充</span>}</dd>
                  {data.restoredCost && (
                    <>
                      <dt title="已包含在材料成本里，不另计一笔">其中</dt>
                      <dd>
                        车间一能源 <span className="en-mono">{money(data.restoredCost.amountYuan)}</span>
                        {!data.restoredCost.complete && (
                          <span className="en-scope-tag"
                                title={data.restoredCost.missingItems.map(item => item.message).join('；')}>
                            部分还原
                          </span>
                        )}
                        <span className="en-cost-within-note">
                          含在铜杆成本内 · 规则 v{data.restoredCost.rule?.version ?? 1}
                        </span>
                      </dd>
                    </>
                  )}
                </dl>
              </section>

              <section className="en-detail-block">
                <h4>成本明细（{data.costItems.length} 笔）</h4>
                {data.costItems.length === 0
                  ? <p className="en-hint">本次核算未为本订单生成成本明细：无可核算的领料或能源归属，不代表成本为零。</p>
                  : (
                    <table className="en-table en-table-compact">
                      <thead>
                        <tr><th>类型</th><th>业务日期</th><th>来源</th><th>金额</th><th>对应记录</th></tr>
                      </thead>
                      <tbody>
                        {data.costItems.map(line => <CostItemRow key={line.orderCostItemId} line={line} />)}
                      </tbody>
                    </table>
                  )}
              </section>

              {data.missingItems.length > 0 && (
                <section className="en-detail-block">
                  <h4>缺失项（{data.missingItems.length}）</h4>
                  <MissingList items={data.missingItems} />
                </section>
              )}
            </>
          )}
        </div>
      </aside>
    </div>
  );
}

function CostItemRow({line}: {line: CostOrderCostItem}) {
  return (
    <tr className={line.missingItems.length > 0 ? 'en-row-gap' : undefined}>
      <td>{labelOf(COST_ITEM_LABELS, line.itemType)}</td>
      <td className="en-mono">{line.businessDate}</td>
      <td className="en-mono" title={line.sourceKey}>{sourceKeyText(line.sourceKey)}</td>
      <td className="en-mono">
        {money(line.amountYuan)}
        {line.missingItems.length > 0 && <span className="en-scope-detail en-missing">已知部分</span>}
        {line.restored && (
          <span className="en-cost-within">
            其中车间一能源 {money(line.restored.amountYuan)}
          </span>
        )}
      </td>
      {/* 这里不能用 en-scope-detail：那个类是 display:block，套在 td 上会让浏览器
          另建匿名单元格，整张表行高被拉到 84px。单元格里只用颜色与字号。 */}
      <td className="en-cost-ref">
        {line.stockCostLedgerId && <span>库存成本记录 #{line.stockCostLedgerId}</span>}
        {line.energyAllocationId && <span>能源分摊记录 #{line.energyAllocationId}</span>}
        {!line.stockCostLedgerId && !line.energyAllocationId && <span className="en-muted">无对应记录</span>}
      </td>
    </tr>
  );
}

function MissingList({items}: {items: CostMissingItem[]}) {
  return (
    <ul className="en-gap-list en-cost-missing">
      {items.map((item, index) => (
        <li key={`${item.code}-${index}`}>
          <span title={item.code}>{missingText(item.code, item.message)}</span>
        </li>
      ))}
    </ul>
  );
}
