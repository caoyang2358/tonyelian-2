import { Fragment, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { EnergyAllocationShare, EnergyDaySource, EnergyWorkshopDayAllocation } from '../../lib/api';
import { formatPrice } from './energyPriceFormat';
import {
  moneyText, pendingTodo, quantityText, reconciliationGap, ruleNote, scopeLabel,
  settlementHeadline, settlementState,
} from './dayDetailText';
import './energy.css';

/**
 * S2-E03 当日来源与分摊详情。
 *
 * <p>从总量表里点某一天进来，所以顶部固定车间与实际日，不再提供筛选——换一天就回列表点，
 * 这里再放一层日期选择只会让人忘记自己在看哪一天。</p>
 *
 * <p>版式按「财务结算单」组织，而不是把接口字段逐个铺开：抬头 → 结论与金额 → 消耗明细 →
 * 分摊明细 → 待办。业务员先看钱和结论，要追数的人再展开表格，两边都不用翻另一段。</p>
 *
 * <p>三条展示规则，都来自「不能把不确定说成确定」：</p>
 * <ul>
 *   <li>分母不成立时不显示比例列，只显示「未建立分母」和缺项；</li>
 *   <li>分摊合计与源总量的差额只有在三项都算得出来时才给，缺一项就整行留空；</li>
 *   <li>金额算不出来就写「—」，不写 ¥0.00。</li>
 * </ul>
 */

const ENERGY_LABELS: Record<string, string> = {
  ELECTRICITY: '电',
  WATER: '水',
  GAS: '煤气',
};

const COMPLETENESS_LABELS: Record<string, string> = {
  COMPLETE: '完整',
  PARTIAL: '部分缺失',
  MISSING: '无读数',
};

function percent(ratio: string | null): string {
  if (!ratio) return '—';
  const value = Number(ratio);
  if (!Number.isFinite(value)) return '—';
  return `${(value * 100).toFixed(2)}%`;
}

/** `2026-11-15` → `11-15`：生效日期在单价下面只做补充，年份同一年里重复没有信息量。 */
function shortenDate(iso: string | null | undefined): string | null {
  if (!iso) return null;
  const hit = /^(\d{4})-(\d{2})-(\d{2})/.exec(iso);
  return hit ? `${hit[2]}-${hit[3]}` : null;
}

export function EnergyDayDetail({workshopId, actualDate, onClose, onOpenRecords, onOpenOrder}: {
  workshopId: string;
  actualDate: string;
  onClose: () => void;
  /** 跳到「生产记录」并带上同一车间与实际日；不传就不显示入口，不做一个点了没反应的按钮。 */
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
  /** 点分摊到订单的订单号时，跳到订单盈亏并打开该单的测算依据。 */
  onOpenOrder?: (orderId: string) => void;
}) {
  const [data, setData] = useState<EnergyWorkshopDayAllocation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const controller = useRef<AbortController | null>(null);

  useEffect(() => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    setError(null);
    api.energyDayAllocation(workshopId, actualDate, current.signal)
      .then(result => { if (!current.signal.aborted) setData(result.data); })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取当天的用量与分摊失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
    return () => current.abort();
  }, [workshopId, actualDate]);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') onClose(); };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [onClose]);

  const shares = data
    ? (data.publicShare ? [...data.allocations, data.publicShare] : data.allocations)
    : [];
  const state = settlementState(data?.status ?? '', data?.allocationBasis ?? '');
  // 核对表只收真有差额的能源：都分完时整块不出现，出现时也只列没对上的那几项。
  const gapRows = data?.reconciliation.filter(row => reconciliationGap([row])) ?? [];
  const amount = moneyText(data?.totalAmountYuan);
  const todo = pendingTodo(data?.missingItems.map(item => item.code) ?? []);
  // 没有待办但当期还没分摊到成本（分摊为空、状态不是已分摊）：底部卡片写「当前核算尚未生成分摊行…」，
  // 不写「本期无待处理事项」——那会和下方「核算尚未生成分摊行」的提示自相矛盾。
  // 只有状态已分摊且无缺项时才真的无事可做。
  const awaitingAllocation = !todo && shares.length === 0 && data?.status !== 'ALLOCATED';
  // 待办卡片只放一条主事项，其余缺项原样列在下面：合并成「数据不完整」等于把处置办法也吞掉了。
  const restTodos = (data?.missingItems ?? []).filter(item => item.code !== todo?.code);
  // 连「已确认到多少」都拿不到时，表格三行只会是「— / 无读数 / 未定价」，占半屏却零信息，退化成一话。
  // 只要有一项给得出已确认量，就得留表：那一格「已知 xxx」和单价是别处看不到的依据，
  // 换成一句话只会把「读数不齐」说成「没有读数」。
  const allSources = data?.sources ?? [];
  // 完整但读数为 0 的能源（如铜丝车间的煤气总表常年走 0）不进表，也不在每份份额里重复。
  const isZeroComplete = (source: EnergyDaySource) => source.completeness === 'COMPLETE'
    && source.consumption != null && Number(source.consumption) === 0;
  const visibleSources = allSources.filter(source => !isZeroComplete(source));
  const zeroOnly = allSources.length > 0 && visibleSources.length === 0;
  const hasReading = data
    ? allSources.some(source => quantityText(source.consumption) !== null
        || quantityText(source.knownConsumption) !== null)
    : false;

  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer en-sheet" onClick={event => event.stopPropagation()}
             aria-label="当日能源费用结算单">
        <header className="en-sheet-head">
          <div>
            <h3>{data?.workshopName ?? `车间 ${workshopId}`}</h3>
            <p className="en-sheet-meta">能源费用结算单 · 核算日 {actualDate}</p>
          </div>
          <div className="en-sheet-head-right">
            {/* 状态跟着抬头走：先看「这笔钱分出去没有」，再往下看金额与依据。 */}
            {data && <span className={`en-state en-state-${state.tone}`}>{state.label}</span>}
            <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
          </div>
        </header>

        <div className="en-drawer-body en-sheet-body">
          {loading && !data && <p className="en-hint">读取中…</p>}
          {error && <p className="en-error">{error}</p>}

          {data && (
            <>
              <section className="en-summary">
                <p className="en-summary-label">当期能源费用合计</p>
                <p className={`en-summary-amount${amount ? '' : ' en-summary-amount-na'}`}>
                  {/* 币种符号与小一号的数字分开：¥ 跟数字同高会把整块读成「¥」开头的一串字。 */}
                  {amount ? <><span className="en-cur">¥</span>{amount.slice(1)}</> : '当前暂不计算'}
                </p>

                {/* 金额之下只留一句结论：为什么卡住、钱暂时记在哪。
                    原来金额旁还有一句「当日读数未齐」，与这句说的不是同一件事，且这天主因是缺称重，
                    两句并排会让人以为缺的是读数，故只保留这一句。 */}
                <p className="en-summary-line">
                  当前状态：{state.label}。原因：
                  {settlementHeadline(data.status, data.allocationBasis, amount != null)}
                </p>

                {/* 金额下面只补一件事：这笔钱是按多少产量摊的。
                    记录确认人/时间与核算批次号是系统内部留痕（演示数据里确认人还是「开发演示」），
                    摆在结算单上让人对着一个跟金额无关的编号核，只会稀释结论；真要追，去核算页看批次。
                    「未确认」这个例外仍然留在产量后面，因为它改变的是「这个 6.00 吨算不算数」。 */}
                <p className="en-summary-basis">
                  <span>产量依据</span>
                  {data.denominator.quantityTon
                    ? <span className="en-basis-value">
                        {quantityText(data.denominator.quantityTon)} 吨
                        {!data.denominator.complete && <span className="en-fact-flag">未确认</span>}
                      </span>
                    : <span className="en-muted">未登记</span>}
                </p>
              </section>

              <section className="en-sheet-section">
                {zeroOnly ? (
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">能源消耗明细</span>
                    <span className="en-sheet-row-text">{zeroSourcesText(allSources)}</span>
                  </p>
                ) : hasReading ? (
                  <details className="en-sheet-details">
                    <summary>
                      <span className="en-sheet-summary-title">能源消耗明细</span>
                      {/* 当期合计已在摘要大字里给过，这里不再抄一遍同一个数。 */}
                      <span className="en-sheet-summary-aside">{visibleSources.length} 项</span>
                    </summary>
                    <div className="en-table-wrap">
                      <table className="en-table en-table-statement">
                        <thead>
                          <tr>
                            <th>能源</th>
                            <th>表计名称</th>
                            <th>用量</th>
                            <th>单价</th>
                            <th className="en-col-money">费用</th>
                          </tr>
                        </thead>
                        <tbody>
                          {visibleSources.map(source => {
                            const consumption = quantityText(source.consumption);
                            const price = source.price;
                            const priceNote = price
                              ? [scopeLabel(price.scope), `编号 ${price.priceId}`,
                                  shortenDate(price.effectiveDate) && `${shortenDate(price.effectiveDate)} 生效`]
                                .filter(Boolean).join(' · ')
                              : null;
                            // 表码起止只放进 title：追数时鼠标一悬停就够，常态摆出来是开发日志。
                            const spanTitle = source.meterSpan
                              ? (source.meterSpan.segments > 1
                                  ? `期间换过表，${source.meterSpan.segments} 块表分段相减`
                                  : `起 ${source.meterSpan.startCode} → 止 ${source.meterSpan.endCode}`
                                    + (source.meterSpan.multiplier && Number(source.meterSpan.multiplier) !== 1
                                      ? ` × 倍率 ${source.meterSpan.multiplier}` : ''))
                              : undefined;
                            return (
                              <tr key={source.energyType}>
                                <td>{source.energyTypeName ?? ENERGY_LABELS[source.energyType] ?? source.energyType}</td>
                                <td>
                                  {source.meter
                                    ? <>{source.meter.sensorName}
                                        <span className="en-table-code">{source.meter.sensorCode}</span></>
                                    : <span className="en-muted">未装表</span>}
                                </td>
                                <td className="en-mono" title={spanTitle}>
                                  {consumption
                                    ? <>{consumption}<span className="en-unit">{source.unit}</span></>
                                    : <>
                                        <span className="en-muted">—</span>
                                        {source.knownConsumption && (
                                          <span className="en-table-code">
                                            已知 {quantityText(source.knownConsumption)}{source.unit}
                                          </span>
                                        )}
                                      </>}
                                  {source.completeness !== 'COMPLETE' && (
                                    <span className="en-table-code">
                                      {COMPLETENESS_LABELS[source.completeness] ?? '数据未齐'}
                                    </span>
                                  )}
                                </td>
                                <td className="en-mono">
                                  {price
                                    ? <>{formatPrice(price.unitPriceYuanPerUnit)}
                                        <span className="en-unit">元/{price.unitCode}</span>
                                        {priceNote && <span className="en-table-code">{priceNote}</span>}
                                      </>
                                    : <span className="en-muted">未定价</span>}
                                </td>
                                <td className="en-mono en-col-money">
                                  {moneyText(source.amountYuan) ?? <span className="en-muted">—</span>}
                                </td>
                              </tr>
                            );
                          })}
                        </tbody>
                      </table>
                    </div>
                    <p className="en-sheet-foot">
                      用量按当日两端表码差值计算；费用 = 用量 × 单价，单价按生效日期匹配。
                    </p>
                  </details>
                ) : (
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">能源消耗明细</span>
                    <span className="en-sheet-row-text">{unpricedSourcesText(data)}</span>
                  </p>
                )}
              </section>

              <section className="en-sheet-section">
                {shares.length === 0 ? (
                  // 为什么没分摊，上方结论已经说了；这里再说一遍就是同一件事写两处。
                  <p className="en-sheet-row">
                    <span className="en-sheet-row-title">分摊明细</span>
                    <span className="en-sheet-row-text">{noShareText(data)}</span>
                  </p>
                ) : (
                  <details className="en-sheet-details">
                    <summary>
                      <span className="en-sheet-summary-title">分摊明细</span>
                      <span className="en-sheet-summary-aside">
                        {shares.length} 份
                        {/* 规则版本原来挂在「分摊口径」那一格后面。口径那行已撤，版本挪到这里——
                            它解释的正是这张表怎么分出来的，放在份额旁边比放在抬头更挨着它管的东西。 */}
                        {data.allocationRule && (
                          <span className="en-fact-rule" title={ruleNote(data.allocationRule) ?? undefined}>
                            规则 v{data.allocationRule.version}
                          </span>
                        )}
                      </span>
                    </summary>
                    <div className="en-table-wrap">
                      <table className="en-table en-table-statement">
                        <thead>
                          <tr>
                            <th>分给谁</th>
                            <th>对应合格产量</th>
                            <th>占比</th>
                            <th>分到的用量</th>
                            <th className="en-col-money">分到的费用</th>
                          </tr>
                        </thead>
                        <tbody>
                          {shares.map(share => {
                            // 分到 0 的能源（如铜丝车间的煤气）不逐份重复，只列真正有消耗的项。
                            const lines = share.energies.filter(item =>
                              (item.allocatedConsumption != null && Number(item.allocatedConsumption) > 0)
                              || (item.amountYuan != null && Number(item.amountYuan) > 0));
                            return (
                              <tr key={`${share.targetType}-${share.targetKey ?? share.orderId ?? 'PUBLIC'}`}>
                                <td>
                                  {share.targetType === 'PUBLIC'
                                    ? '尚未分到订单'
                                    : share.targetType === 'ROD_STOCK'
                                      ? <>入库单 #{share.targetKey}</>
                                      : share.orderId && onOpenOrder
                                        ? <button type="button" className="en-link"
                                                  title="查看该订单的成本与费用"
                                                  onClick={() => onOpenOrder(share.orderId as string)}>
                                            {share.orderNo ?? `订单 ${share.orderId}`}
                                          </button>
                                        : <>{share.orderNo ?? `订单 ${share.orderId}`}</>}
                                </td>
                                <td className="en-mono">
                                  {share.qualifiedQuantityTon
                                    ? `${quantityText(share.qualifiedQuantityTon)} 吨`
                                    : <span className="en-muted">—</span>}
                                </td>
                                <td className="en-mono">{percent(share.ratio)}</td>
                                <td className="en-mono">
                                  {lines.length === 0
                                    ? <span className="en-muted">—</span>
                                    : lines.map(item => (
                                      <span key={item.energyType} className="en-share-line">
                                        {ENERGY_LABELS[item.energyType] ?? item.energyType}
                                        {' '}{quantityText(item.allocatedConsumption)}
                                        <span className="en-unit">{item.unit}</span>
                                      </span>
                                    ))}
                                </td>
                                <td className="en-mono en-col-money">
                                  {moneyText(share.amountYuan) ?? <span className="en-muted">—</span>}
                                </td>
                              </tr>
                            );
                          })}
                        </tbody>
                      </table>
                    </div>

                    {/* 都分完了就不摆这张表：三项能源 × 两行「已分完」只证明了一件本该成立的事，
                        却要占半屏。有差额才出现，那时它才是这张单上唯一的警报。 */}
                    {gapRows.length > 0 && (
                      <>
                        <p className="en-sheet-subtitle">用量与金额核对</p>
                        <div className="en-table-wrap">
                          <table className="en-table en-table-statement">
                            <thead>
                              <tr>
                                <th>能源</th>
                                <th>项目</th>
                                <th>总量</th>
                                <th>{data.allocationBasis === 'STOCK_COST' ? '已分到入库单' : '已分到订单'}</th>
                                <th>{data.allocationBasis === 'STOCK_COST' ? '未分配余量' : '尚未分到订单'}</th>
                                <th>核对</th>
                              </tr>
                            </thead>
                            <tbody>
                              {gapRows.map(row => (
                                <Fragment key={row.energyType}>
                                  <tr>
                                    <td rowSpan={2} className="en-recon-energy">
                                      {ENERGY_LABELS[row.energyType] ?? row.energyType}
                                    </td>
                                    <td className="en-recon-kind">用量</td>
                                    <td className="en-mono">
                                      {quantityText(row.sourceConsumption)}<span className="en-unit">{row.unit}</span>
                                    </td>
                                    <td className="en-mono">{quantityText(row.allocatedConsumption) ?? '—'}</td>
                                    <td className="en-mono">{quantityText(row.publicConsumption) ?? '—'}</td>
                                    <td className="en-mono">
                                      {row.difference === '0.000000'
                                        ? <span className="en-ok">已分完</span>
                                        : <span className="en-missing">差 {quantityText(row.difference) ?? '—'}</span>}
                                    </td>
                                  </tr>
                                  <tr>
                                    <td className="en-recon-kind">金额</td>
                                    <td className="en-mono">
                                      {moneyText(row.sourceAmountYuan) ?? <span className="en-muted">—</span>}
                                    </td>
                                    <td className="en-mono">
                                      {moneyText(row.allocatedAmountYuan) ?? <span className="en-muted">—</span>}
                                    </td>
                                    <td className="en-mono">
                                      {moneyText(row.publicAmountYuan) ?? <span className="en-muted">—</span>}
                                    </td>
                                    <td className="en-mono">
                                      {row.amountDifferenceYuan == null
                                        ? <span className="en-muted">—</span>
                                        : row.amountDifferenceYuan === '0.00'
                                          ? <span className="en-ok">已分完</span>
                                          : <span className="en-missing">差 {moneyText(row.amountDifferenceYuan)}</span>}
                                    </td>
                                  </tr>
                                </Fragment>
                              ))}
                            </tbody>
                          </table>
                        </div>
                      </>
                    )}

                    <p className="en-sheet-foot">
                      {data.allocationBasis === 'STOCK_COST'
                        // 只给去处、不给数字：累计去向是另一张表上的事，搬一份数过来就会出现
                        // 两个地方各写一个「投入金额」，改天只更新了其中一处。
                        ? '同一次投料即使被多条记录引用也只算一次，不重复累加。这笔能源随铜杆入库、领用、成品归属一路带进订单成本。'
                        : '按当日实际合格产量分摊，包含待机时的消耗，属于经营估算。'}
                    </p>
                  </details>
                )}
              </section>

              <section className={`en-todo${todo ? '' : ' en-todo-clear'}`}>
                <p className="en-todo-head">
                  {todo && <span className="en-todo-kicker">待处理</span>}
                  <span className="en-todo-title">
                    {todo?.title
                      ?? (awaitingAllocation
                        ? '当前核算尚未生成分摊行，请确认当天生产记录后重新执行核算。'
                        : '本期无待处理事项')}
                  </span>
                </p>
                {/* 没有待办时不写「均已齐备」这类总结句：结论句已经说过费用按什么口径结清了。 */}
                {todo && <p className="en-todo-detail">{todo.detail}</p>}
                {restTodos.length > 0 && (
                  <ul className="en-todo-rest">
                    {restTodos.map((item, index) => (
                      <li key={`${item.code}-${index}`}>{item.message}</li>
                    ))}
                  </ul>
                )}
                {onOpenRecords && (
                  <button type="button"
                          className={`button en-todo-cta${todo ? ' button-primary' : ''}`}
                          onClick={() => onOpenRecords({workshopId, actualDate})}>
                    {todo ? '前往生产记录' : '查看当日生产记录'}
                  </button>
                )}
              </section>
            </>
          )}
        </div>
      </aside>
    </div>
  );
}

/**
 * 三类能源都完整且读数为 0 时，用一句话顶掉三行占位——
 * 表格三行只会重复「0.000 / 完整 / ¥0.00」，没有任何可核的信息。
 */
function zeroSourcesText(sources: EnergyDaySource[]): string {
  const names = sources
    .map(source => source.energyTypeName ?? ENERGY_LABELS[source.energyType] ?? source.energyType)
    .join('、');
  return `${names}当天读数无变化，用量均为 0，未产生能源费用。`;
}

/**
 * 连已确认量都没有时，用一句话顶掉整张表。
 *
 * <p>三行「无读数 / 未定价 / —」占掉半个屏，读完什么都没得到；但缺的是读数还是单价必须说清，
 * 因为补的地方不一样（一个去补抄表，一个去补价格）。</p>
 */
function unpricedSourcesText(data: EnergyWorkshopDayAllocation): string {
  const names = data.sources
    .map(source => source.energyTypeName ?? ENERGY_LABELS[source.energyType] ?? source.energyType)
    .join('、');
  if (!names) return '当天没有任何能源计量。';
  const noReading = data.sources.every(source => quantityText(source.consumption) === null);
  const noPrice = data.sources.every(source => !source.price);
  if (noReading && noPrice) return `${names}无读数且无生效单价，当前暂不计算费用。`;
  if (noReading) return `${names}暂无读数，当前暂不计算费用。`;
  if (noPrice) return `${names}缺生效单价，当前暂不计算费用。`;
  return `${names}用量已采到，费用待后续结算。`;
}

/**
 * 分摊为空时的一句话。
 *
 * <p>不解释原因——结论句已经说了卡在哪；这里只回答「有没有份额」。唯一要分开的是
 * 「压根没有产量」和「产量登记了但还没归到订单」，因为后者不是等别人补数据，是等归属。</p>
 */
function noShareText(data: EnergyWorkshopDayAllocation): string {
  if (data.status !== 'NO_OUTPUT_CONFIRMED' && data.denominator.quantityTon) {
    return '产量已登记，待归属到订单';
  }
  return '本期没有分摊记录';
}

/** 单据里的比例列只在分母成立时才有意义，这一层判断由调用方保证顺序。 */
export function shareSummary(share: EnergyAllocationShare): string {
  return `${share.orderNo ?? share.targetType} ${percent(share.ratio)}`;
}
