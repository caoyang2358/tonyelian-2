import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, COST_MATERIAL_TYPES, api } from '../../lib/api';
import type { CostLedgerItem, CostLedgerPage, CostStockItem, CostStockPage, CostMissingItem } from '../../lib/api';
import { LEDGER_ENTRY_LABELS, SOURCE_TYPE_LABELS, labelOf, missingText, money, ton, unitCost } from './costingFormat';
import { MaterialPriceDrawer } from './MaterialPriceDrawer';
import './costing.css';
import './energy.css';

/**
 * 「库存价值」视图：S2-K01 物料价值 + S2-K02 成本流水。
 *
 * <p>表格只留六格：物料、库存数量、订单占用、可用数量、库存总价值、按铜价估值，外加成本流水入口。
 * 平均单价、已归集价值、未归属订单价值、缺失项四列已撤：均价是总价值除数量得来的派生数，
 * 三处金额并列时读者要先判断哪个是准的，而缺项信息本就在表格上方统一列一次。</p>
 *
 * <p>两列金额都是「数量 × 维护价」，只差乘的是哪个价：库存总价值乘该物料自己的价（含加工），
 * 按铜价估值乘铜原材料基准价（纯铜），两者之差是加工增值。实际投入的账面金额不在表里，
 * 放进成本流水抽屉抬头——它回答的是另一个问题，混在一起会让人拿估值当成本。</p>
 *
 * <p>三件事必须分开说清楚，否则这一页会误导人：</p>
 * <ul>
 *   <li><b>数量和金额不是一回事</b>。实物量来自库存余额，金额来自维护价；没有维护价时
 *       数量照常显示，金额留空——不能给「0 元库存」。</li>
 *   <li><b>未单独定价不等于没有价</b>。物料没自己的价时借用铜原材料价，行内标「借用铜原材料价」，
 *       不能让人以为这就是它自己的市价。</li>
 *   <li><b>两个估算都不能当盈亏</b>。一个含加工、一个只算纯铜，都不是实际投入，也不是会计利润。</li>
 * </ul>
 */

const PAGE_SIZE = 20;

export function CostingStocksPanel() {
  const [materialType, setMaterialType] = useState('');
  const [page, setPage] = useState(1);
  const [data, setData] = useState<CostStockPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [ledger, setLedger] = useState<{materialId: string; materialName: string;
    bookValueYuan: string | null} | null>(null);
  const [priceOpen, setPriceOpen] = useState(false);

  const controller = useRef<AbortController | null>(null);

  const load = useCallback(() => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    api.costingStocks({
      materialType: materialType || undefined,
      page,
      pageSize: PAGE_SIZE,
    }, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取库存价值失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
  }, [materialType, page]);

  useEffect(() => { load(); }, [load]);
  useEffect(() => () => { controller.current?.abort(); }, []);

  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / PAGE_SIZE)) : 1;
  const items = data?.items ?? [];
  const run = data?.costRun;
  const noRun = !run || run.costRunId == null;


  // 按铜价估值那一列乘的是全库同一个铜原材料价，与行数据分开发，这里取一份传给行。
  const rawPrice = data?.copperPrices?.find(price => price.materialType === 'COPPER_RAW')?.unitPriceYuanPerTon ?? null;
  return (
    <div className="en-cost">
      <div className="en-toolbar">
        <label className="en-field">
          <span>物料类型</span>
          <select value={materialType} onChange={event => { setMaterialType(event.target.value); setPage(1); }}>
            <option value="">全部物料</option>
            {COST_MATERIAL_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <button type="button" className="button button-small en-add" onClick={load} disabled={loading}>
          {loading ? '读取中…' : '刷新'}
        </button>
      </div>

      {error && <p className="en-error">{error}</p>}

      {/* 「核算记录 #31 · 已完成 · 完成于…」已按 2026-12-03 评审撤下：批次号是审计信息，
          看库存值多少钱的人不需要。批次仍在成本流水抽屉里按批次查得到。
          「计价方法」没有跟着删——它解释的是账面单价为什么是这个数，与批次无关；
          但只剩一句话，独占一条灰底横条太单薄，改挂在铜原材料价条的右侧，
          与「哪些物料借用此价」并排，两件事都属「这两列怎么算出来的」。 */}
      {noRun && (
        <p className="en-notice">
          尚无核算记录：库存数量照常显示；账面金额须经核算方可确定，
          按维护单价估的两列不受影响。
        </p>
      )}

      {data && data.missingItems.length > 0 && !noRun && (
        <MissingList items={data.missingItems} />
      )}

      <CopperPriceBar page={data} onMaintain={() => setPriceOpen(true)}
                      unitCostBasis={data?.unitCostBasis ?? null} />

      <p className="en-hint en-stock-relation">
        实物数量 = 订单占用 + 可用数量；库存总价值 = 数量 × 该物料单价（含加工），
        按铜价估值 = 数量 × 铜原材料单价（纯铜）。两者之差是加工增值，都不能相减当盈亏；
        实际投入的账面成本在「成本流水」里。
      </p>

      <div className="en-table-wrap">
        <table className="en-table">
          <thead>
            <tr>
              <th>物料</th>
              <th>库存数量</th>
              <th title="已被订单占用、不可再分配的数量">订单占用</th>
              <th title="库存数量扣除订单占用">可用数量</th>
              <th title="库存数量 × 该物料维护单价；未维护时不给数值，也不记为 0">库存总价值</th>
              <th title="库存数量 × 铜原材料单价；未维护时不给数值">按铜价估值</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && <tr><td className="en-empty" colSpan={7}>读取中…</td></tr>}
            {data && items.length === 0 && (
              <tr><td className="en-empty" colSpan={7}>无匹配物料。</td></tr>
            )}
            {items.map(item => (
              <StockRow key={item.materialId} item={item} rawPriceYuanPerTon={rawPrice}
                        onLedger={() => setLedger({materialId: item.materialId, materialName: item.materialName,
                          bookValueYuan: item.totalValueYuan})} />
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
          <span className="en-hint">共 {data.total ?? 0} 项物料</span>
        </div>
      )}

      {ledger && (
        <CostLedgerDrawer materialId={ledger.materialId} materialName={ledger.materialName}
                          bookValueYuan={ledger.bookValueYuan}
                          onClose={() => setLedger(null)} />
      )}

      {priceOpen && (
        <MaterialPriceDrawer asOfDate={data?.asOfDate ?? null}
                             onClose={() => setPriceOpen(false)}
                             onSaved={load} />
      )}
    </div>
  );
}

/**
 * 页头的铜价条。
 *
 * <p>没维护铜价时不给「¥0.00」，而是明说没有——零元库存和「不知道值多少」是两件事。
 * 铜杆铜丝借用铜原材料价时也在这里说清，避免有人拿它当结算价。</p>
 */
function CopperPriceBar({page, onMaintain, unitCostBasis}: {
  page: CostStockPage | null; onMaintain: () => void; unitCostBasis: string | null;
}) {
  const raw = page?.copperPrices?.find(price => price.materialType === 'COPPER_RAW');
  const inherited = (page?.copperPrices ?? []).filter(price => price.inherited && price.unitPriceYuanPerTon != null);
  const maintained = raw?.unitPriceYuanPerTon != null;

  return (
    <div className={`en-copper-bar ${maintained ? '' : 'en-copper-bar-missing'}`}>
      <div className="en-copper-main">
        <span className="en-copper-label">铜原材料单价</span>
        {maintained && raw
          ? (
            <>
              <strong className="en-copper-price">
                {money(raw.unitPriceYuanPerTon)}<span className="en-unit">元/吨</span>
              </strong>
              <span className="en-muted">{raw.effectiveDate} 起生效</span>
            </>
          )
          : <span className="en-copper-empty">尚未维护：按铜价估值暂不给出</span>}
      </div>
      <div className="en-copper-side">
        {maintained && inherited.length > 0 && (
          <span className="en-hint">
            {inherited.map(price => price.materialTypeLabel).join('、')}未单独定价，库存总价值按铜原材料价估算
          </span>
        )}
        {unitCostBasis && (
          <span className="en-hint" title="每入库一批，按当时金额与数量重新计算单价">
            计价方法 {unitCostBasis === 'MOVING_WEIGHTED_AVERAGE' ? '移动加权平均' : unitCostBasis}
          </span>
        )}
        <button type="button" className="button button-small" onClick={onMaintain}>
          {maintained ? '维护单价' : '去维护单价'}
        </button>
      </div>
    </div>
  );
}

function StockRow({item, rawPriceYuanPerTon, onLedger}: {
  item: CostStockItem; rawPriceYuanPerTon: string | null; onLedger: () => void;
}) {
  // 两列金额都是「数量 × 单价」，只差乘哪个价。悬停给出算式，读者不必去抽屉里
  // 反查这一格用了哪个价——尤其当维护价恰好等于账面单价时，页面上看不出差别。
  const ownFormula = item.valuationPriceYuanPerTon != null
    ? `${ton(item.physicalQuantityTon)} 吨 × ${unitCost(item.valuationPriceYuanPerTon)} 元/吨`
      + `（${item.valuationInherited ? '借用铜原材料价' : '该物料维护价'}）= ${money(item.estimatedTotalValueYuan)}`
    : '';
  const rawFormula = rawPriceYuanPerTon != null
    ? `${ton(item.physicalQuantityTon)} 吨 × ${unitCost(rawPriceYuanPerTon)} 元/吨（铜原材料价）= ${money(item.rawEstimatedTotalValueYuan)}`
    : '';
  return (
    <tr className={item.knownOnly ? 'en-row-gap' : undefined}>
      <td>
        <strong>{item.materialName}</strong>
        {/* 编码只作追溯键，规格不再拼一遍：物料名称本身已经含规格（Φ8铜杆、Φ2.6 铜丝），
            再写「· Φ8」是同一个信息在同一格里出现两次。编码保留，因为成本流水要按它对照。 */}
        <span className="en-scope-detail">{item.materialCode}</span>
      </td>
      <td className="en-mono">{ton(item.physicalQuantityTon)}<span className="en-unit">吨</span></td>
      <td className="en-mono">{ton(item.reservedQuantityTon)}</td>
      <td className="en-mono">{ton(item.availableQuantityTon)}</td>
      <td className="en-mono">
        {item.estimatedTotalValueYuan != null
          ? (
            <>
              <span title={ownFormula}>{money(item.estimatedTotalValueYuan)}</span>
              {item.valuationInherited && <span className="en-scope-detail">借用铜原材料价</span>}
            </>
          )
          : <span className="en-muted" title="该物料与铜原材料都未维护单价">未维护单价</span>}
      </td>
      <td className="en-mono">
        {item.rawEstimatedTotalValueYuan != null
          ? (
            <span title={rawFormula}>
              {money(item.rawEstimatedTotalValueYuan)}
            </span>
          )
          : <span className="en-muted" title="尚未维护铜原材料价，无法按铜价折算">未维护铜价</span>}
      </td>
      <td>
        <button type="button" className="en-link" onClick={onLedger}>成本流水</button>
      </td>
    </tr>
  );
}

function MissingList({items}: {items: CostMissingItem[]}) {
  return (
    <ul className="en-gap-list en-cost-missing">
      {items.slice(0, 6).map((item, index) => (
        <li key={`${item.code}-${index}`}>
          <span title={item.code}>{missingText(item.code, item.message)}</span>
        </li>
      ))}
    </ul>
  );
}

/** K02：一件物料的成本怎么流进来的。数量事实仍以库存流水为准，这里只解释价值。 */
function CostLedgerDrawer({materialId, materialName, bookValueYuan, onClose}: {
  materialId: string; materialName: string; bookValueYuan: string | null; onClose: () => void;
}) {
  const [page, setPage] = useState(1);
  const [data, setData] = useState<CostLedgerPage | null>(null);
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
    api.costingStockLedger({materialId, page, pageSize: 20}, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取成本流水失败。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
    return () => current.abort();
  }, [materialId, page]);

  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / 20)) : 1;

  const rows = data?.items ?? [];
  const firstLoad = loading && data == null;

  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer en-sheet en-order-sheet" onClick={event => event.stopPropagation()}
             role="dialog" aria-label={`${materialName} 成本流水`}>
        <header className="en-sheet-head">
          <div>
            <h3>{materialName}</h3>
            <p className="en-sheet-meta">
              成本流水{data?.costRunId ? ` · 第 ${data.costRunId} 批核算` : ' · 尚未核算'}
            </p>
          </div>
          <div className="en-sheet-head-right">
            {/* 抬头只回答一个问题：这个物料在账上值多少钱。批次号放在副标题里，
                它解释的是「这笔账是哪次算的」，不是业务员要的主数。 */}
            {data && <span className="en-state en-state-ok">已核算</span>}
            <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
          </div>
        </header>
        <div className="en-drawer-body en-sheet-body">
          {error && <p className="en-error">{error}</p>}
          {firstLoad && <p className="en-hint">读取中…</p>}

          <section className="en-summary">
            <p className="en-summary-label">账面金额（铜料 + 车间能源）</p>
            <p className={`en-summary-amount${bookValueYuan != null ? '' : ' en-summary-amount-na'}`}>
              {bookValueYuan != null
                ? <><span className="en-cur">¥</span>{money(bookValueYuan).slice(1)}</>
                : '待补充'}
            </p>
            <p className="en-summary-line">
              {bookValueYuan != null
                ? '这是实际发生的投入，不是按单价估出来的价值。下面每一笔都能加回到这个数。'
                : '尚缺成本依据，补齐并重新核算后才有账面金额。'}
            </p>
          </section>

          <section className="en-sheet-section">
            {rows.length === 0 ? (
              <p className="en-sheet-row">
                <span className="en-sheet-row-title">流水明细</span>
                <span className="en-sheet-row-text">这次核算没有为这个物料产生流水。</span>
              </p>
            ) : (
              <details className="en-sheet-details" open>
                <summary>
                  <span className="en-sheet-summary-title">流水明细</span>
                  <span className="en-sheet-summary-aside">{data?.total ?? rows.length} 笔</span>
                </summary>
                <div className="en-table-wrap">
                  <table className="en-table en-table-statement">
                    <thead>
                      <tr>
                        <th>日期</th>
                        <th>类型</th>
                        <th>来源</th>
                        <th className="en-col-money">数量（吨）</th>
                        <th className="en-col-money">单价（元/吨）</th>
                        <th className="en-col-money">金额</th>
                        <th>算给谁</th>
                      </tr>
                    </thead>
                    <tbody>
                      {rows.map(row => <LedgerRow key={row.stockCostLedgerId} row={row} />)}
                    </tbody>
                  </table>
                </div>
                {totalPages > 1 && (
                  <div className="en-pager">
                    <div>
                      <button type="button" className="button button-small" disabled={page <= 1}
                              onClick={() => setPage(value => Math.max(1, value - 1))}>上一页</button>
                      <span className="en-pager-index">第 {page} / {totalPages} 页</span>
                      <button type="button" className="button button-small" disabled={page >= totalPages}
                              onClick={() => setPage(value => Math.min(totalPages, value + 1))}>下一页</button>
                    </div>
                  </div>
                )}
              </details>
            )}
          </section>
        </div>
      </aside>
    </div>
  );
}

function LedgerRow({row}: {row: CostLedgerItem}) {
  return (
    <tr className={row.missingItems.length > 0 ? 'en-row-gap' : undefined}>
      <td className="en-mono">{row.businessDate}</td>
      <td>{labelOf(LEDGER_ENTRY_LABELS, row.entryType)}</td>
      {/* 来源只说「跟着哪张单进来的」，编号退到悬停。
          原先写「期初录入无关联单据 · 出入库 #9312」，三截拼在一起没有主语，
          像报错信息；业务员要知道的是「这条是投料来的」，不是 #9312。 */}
      <td title={row.movementId ? `对应出入库记录 #${row.movementId}` : undefined}>
        {labelOf(SOURCE_TYPE_LABELS, row.sourceType)}
      </td>
      <td className="en-mono en-col-money">{ton(row.quantityBasisTon)}</td>
      <td className="en-mono en-col-money">{unitCost(row.unitCostYuanPerTon)}</td>
      <td className="en-mono en-col-money">
        {money(row.costDeltaYuan)}
        {row.missingItems.length > 0 && <span className="en-scope-detail en-missing">只是已算到的部分</span>}
      </td>
      {/* 「算给谁」原本写「#9303」；订单号本身可读，编号对不上人眼。列表页已有订单号，
          这里给不出来的写「未归属」，不写「未归属订单」四个字占一格。 */}
      <td>{row.orderId ? `订单 #${row.orderId}` : <span className="en-muted">未归属</span>}</td>
    </tr>
  );
}
