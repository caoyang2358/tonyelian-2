import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, COST_MATERIAL_TYPES, api } from '../../lib/api';
import type { CostLedgerItem, CostLedgerPage, CostStockItem, CostStockPage, CostMissingItem } from '../../lib/api';
import { LEDGER_ENTRY_LABELS, SOURCE_TYPE_LABELS, labelOf, missingText, money, ton, unitCost } from './costingFormat';
import { MaterialPriceDrawer } from './MaterialPriceDrawer';
import { planningApi } from '../planning/planningApi';
import { useResource } from '../../lib/useResource';
import './costing.css';
import './energy.css';

/**
 * 「库存价值」视图：S2-K01 物料价值 + S2-K02 价值明细。
 *
 * <p>表格七格：物料、库存数量、订单占用、可用数量、账面在库价值、按物料价估值、
 * 按铜价估值，外加价值明细入口。平均单价、已归集价值、未归属订单价值、缺失项四列已撤：
 * 均价是总价值除数量得来的派生数，三处金额并列时读者要先判断哪个是准的，
 * 而缺项信息本就在表格上方统一列一次。</p>
 *
 * <p><b>账面与估值必须同时在场</b>。账面在库价值是成本流水累计的历史投入（材料 + 车间能源），
 * 按物料价估值是「数量 × 维护单价」，按铜价估值是「数量 × 纯铜基准价」。
 * 只留估值会让读者把今天值多少当成花了多少；只留账面则看不到与市价的偏离。
 * 2026-12-07 之前账面只在抽屉里，因为当时维护价恰好等于账面单价，两个数看着一样；
 * 一旦维护价改成真实市场价，这个巧合就没了，混在一起会直接算出错的结论。</p>
 *
 * <p>三件事必须分开说清楚，否则这一页会误导人：</p>
 * <ul>
 *   <li><b>数量和金额不是一回事</b>。实物量来自库存余额，金额来自维护价；没有维护价时
 *       数量照常显示，金额留空——不能给「0 元库存」。</li>
 *   <li><b>未单独定价不等于没有价</b>。物料没自己的价时借用纯铜基准价，行内标「借用铜原材料价」，
 *       不能让人以为这就是它自己的市价。价格按物料维护，不同规格的铜丝各有各的价。</li>
 *   <li><b>三个金额口径不同，不能相减当盈亏</b>。账面是投入，两个估值一个含加工、一个只算纯铜，
 *       都不是会计利润。</li>
 * </ul>
 */

const PAGE_SIZE = 20;

export function CostingStocksPanel() {
  const [materialType, setMaterialType] = useState('');
  const [page, setPage] = useState(1);
  const [data, setData] = useState<CostStockPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [ledger, setLedger] = useState<CostStockItem | null>(null);
  const [priceOpen, setPriceOpen] = useState(false);
  const [estimateOpen, setEstimateOpen] = useState(false);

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


  // 按铜价估值那一列乘的是全库同一个纯铜基准价（不对应任何物料），与行数据分开发，这里取一份传给行。
  const rawPrice = data?.copperPrices?.find(price => price.materialId == null)?.unitPriceYuanPerTon ?? null;

  // 本页合计：这一页最常被问的就是「仓库总共值多少」，原来得自己拿计算器加三行。
  // 与订单页同一规矩：有一行算不出来就退成「2/3 项可算」，不拿 0 顶。
  const pageTotal = (() => {
    let value = 0; let n = 0; let qty = 0;
    let book = 0; let bookN = 0;
    items.forEach(item => {
      qty += Number(item.physicalQuantityTon);
      if (item.estimatedTotalValueYuan != null) { value += Number(item.estimatedTotalValueYuan); n += 1; }
      // 账面与估值分开累加：两者口径不同，混在一起加出来的数没有含义。
      if (item.totalValueYuan != null) { book += Number(item.totalValueYuan); bookN += 1; }
    });
    return {value, n, qty, book, bookN};
  })();
  const fmtSum = (v: number) => `¥${v.toLocaleString('zh-CN', {minimumFractionDigits: 2, maximumFractionDigits: 2})}`;
  return (
    <div className="en-cost">
      <details className="en-run-tools" onToggle={event => setEstimateOpen(event.currentTarget.open)}>
        <summary>按参考铜价估算库存</summary>
        {estimateOpen && <StockEstimate/>}
      </details>
      <div className="en-toolbar">
        <label className="en-field">
          <span>物料类型</span>
          <select value={materialType} onChange={event => { setMaterialType(event.target.value); setPage(1); }}>
            <option value="">全部物料</option>
            {COST_MATERIAL_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <button type="button" className="button button-small" onClick={load} disabled={loading}>
          {loading ? '读取中…' : '刷新'}
        </button>
        {/* 与「能源价格」页的「维护价格」同一位置、同样式：工具栏右端的主按钮。
            原来它挂在铜原材料价条右侧，位置随价格条长度浮动，且价格条本身信息太杂。 */}
        <button type="button" className="button button-primary en-add" onClick={() => setPriceOpen(true)}>
          维护单价
        </button>
      </div>

      {error && <p className="en-error">{error}</p>}

      {/* 「核算记录 #31」与铜原材料价条（单价、生效日、计价方法、借用提示）都已撤：
          价格本身在「维护单价」抽屉里看得全，页面上留一条横条只是把抽屉里的字抄一遍。
          抽屉入口现在是工具栏右端的「维护单价」主按钮，与「能源价格」页同一位置。 */}
      {noRun && (
        <p className="en-notice">
          尚无核算记录：库存数量照常显示；账面金额须经核算方可确定，
          按维护单价估的两列不受影响。
        </p>
      )}

      {data && data.missingItems.length > 0 && !noRun && (
        <MissingList items={data.missingItems} />
      )}

      <p className="en-hint en-stock-relation">
        三个金额口径不同，不能相减当盈亏：账面在库价值是成本流水累计的投入（含材料与车间能源）；
        按物料价估值 = 数量 × 该物料维护单价；按铜价估值 = 数量 × 纯铜基准价。
        后两者之差是加工增值。
      </p>

      <div className="en-table-wrap">
        <table className="en-table">
          <thead>
            <tr>
              <th>物料</th>
              <th>库存数量</th>
              <th title="已被订单占用、不可再分配的数量">订单占用</th>
              <th title="库存数量扣除订单占用">可用数量</th>
              <th className="en-col-money"
                  title="成本流水累计的实际投入，含材料与车间能源。这是历史成本，不是当前市价；未完成核算时为空。">
                账面在库价值
              </th>
              <th className="en-col-money" title="库存数量 × 该物料维护单价；未维护时不给数值，也不记为 0">
                按物料价估值
              </th>
              <th className="en-col-money" title="库存数量 × 铜原材料基准价；未维护时不给数值">按铜价估值</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && <tr><td className="en-empty" colSpan={8}>读取中…</td></tr>}
            {data && items.length === 0 && (
              <tr><td className="en-empty" colSpan={8}>无匹配物料。</td></tr>
            )}
            {items.map(item => (
              <StockRow key={item.materialId} item={item} rawPriceYuanPerTon={rawPrice}
                        onLedger={() => setLedger(item)} />
            ))}
          </tbody>
          {items.length > 1 && (
            <tfoot>
              <tr className="en-sum-row">
                {/* 同订单页：空 <td /> 会塌宽，导致合计金额落不到对应那一列上。 */}
                <td>合计（{items.length} 项）</td>
                <td className="en-mono en-col-money">{pageTotal.qty.toFixed(3)}</td>
                <td colSpan={2} />
                <td className="en-mono en-col-money">
                  {pageTotal.bookN === items.length
                    ? fmtSum(pageTotal.book)
                    : <span className="en-muted">{pageTotal.bookN}/{items.length} 项已核算</span>}
                </td>
                <td className="en-mono en-col-money">
                  {pageTotal.n === items.length
                    ? fmtSum(pageTotal.value)
                    : <span className="en-muted">{pageTotal.n}/{items.length} 项可算</span>}
                </td>
                <td />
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
          <span className="en-hint">共 {data.total ?? 0} 项物料</span>
        </div>
      )}

      {ledger && (
        <StockValueDrawer item={ledger} onClose={() => setLedger(null)} />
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
 * 按参考铜价试算：手输一个铜价，看各规格库存按它值多少。
 *
 * <p>与表里的「按铜价估值」不是一回事：那一列乘的是已维护的铜原材料单价，回答「现在账面按铜价值多少」；
 * 这里乘的是手输价，回答「铜价到某个数时会值多少」。试算不写回，账面价值与订单盈亏照旧用实际成本。</p>
 */
function StockEstimate() {
  const inventory = useResource(planningApi.inventory);
  const [referencePrice, setReferencePrice] = useState('');
  const price = /^\d+(?:\.\d{1,2})?$/.test(referencePrice) ? Number(referencePrice) : 0;
  const validPrice = Number.isFinite(price) && price > 0;
  const rows = (inventory.data ?? []).filter(row => COST_MATERIAL_TYPES.some(type => type.code === row.type));
  const totalTon = rows.reduce((sum, row) => sum + Number(row.physicalQuantityTon), 0);
  const estimate = (weight: number) => validPrice ? money((weight * price).toFixed(2)) : '—';
  return <section aria-label="参考铜价试算">
    <div className="en-toolbar">
      <label className="en-field">参考铜价（元/吨）
        <input type="number" inputMode="decimal" min="0.01" step="0.01" placeholder="输入参考价"
          value={referencePrice} onChange={event => setReferencePrice(event.target.value)}/>
      </label>
      <button className="button button-small" disabled={inventory.loading} onClick={inventory.reload}>刷新库存</button>
    </div>
    <p className="en-hint">按各规格的实物库存重量乘以手输参考价试算。账面价值和订单盈亏沿用实际成本。</p>
    {referencePrice && !validPrice && <p role="alert">请输入大于零的参考价，最多保留两位小数。</p>}
    {inventory.loading ? <p role="status">正在读取库存…</p> : inventory.error ? <p role="alert">{inventory.error}</p> :
      !rows.length ? <p>暂无铜材库存记录。</p> : <div className="en-table-wrap"><table className="en-table">
        <thead><tr><th>物料 / 规格</th><th>实物库存（吨）</th><th>参考估值（元）</th></tr></thead>
        <tbody>{rows.map(row => <tr key={row.materialId}><td>{row.name}<small className="en-scope-detail">{row.specification}</small></td>
          <td>{ton(row.physicalQuantityTon)}</td><td>{estimate(Number(row.physicalQuantityTon))}</td></tr>)}</tbody>
        <tfoot><tr><th>全部规格合计</th><td>{ton(totalTon.toFixed(3))}</td><td>{estimate(totalTon)}</td></tr></tfoot>
      </table></div>}
  </section>;
}

/**
 * 页头的铜价条。
 *
 * <p>没维护铜价时不给「¥0.00」，而是明说没有——零元库存和「不知道值多少」是两件事。
 * 铜杆铜丝借用铜原材料价时也在这里说清，避免有人拿它当结算价。</p>
 */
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
      {/* 账面价值来自成本流水，是历史投入；它与右边两列估值各算各的，不会被价格改动带偏。
          不完整时不给部分金额当总额——那会把「还有缺项」读成「就值这么多」。 */}
      <td className="en-mono">
        {item.totalValueYuan != null
          ? <span title="成本流水累计：材料 + 车间能源">{money(item.totalValueYuan)}</span>
          : (
            <span className="en-muted"
                  title={item.costRunId == null
                    ? '尚无核算记录，账面金额待核算'
                    : `本次核算仍有缺项；已计入 ${money(item.knownValueYuan)}，不等于完整成本`}>
              未完成核算
            </span>
          )}
      </td>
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
        {/* 按钮说的必须是点开之后看到的东西：抽屉里现在是「值多少、怎么算的」，
            再叫「成本流水」，等于承诺一个里面没有的内容。 */}
        <button type="button" className="en-link" onClick={onLedger}>价值明细</button>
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
/**
 * 库存价值抽屉：回答「仓库里这批货值多少钱」，不是「做它花了多少钱」。
 *
 * <p>原先这个抽屉叫「成本流水」，抬头写「账面金额（铜料 + 车间能源）」，第一句是
 * 「这是实际发生的投入」——那是成本视角。但这一页的问题是价值，所以改成三层：</p>
 * <ol>
 *   <li><strong>值多少</strong>：按物料价估值 = 数量 × 该物料维护价，下面拆成「已占用」与「可用」；</li>
 *   <li><strong>单价哪来的</strong>：维护价、生效日、是否借用铜原材料价，一句话说清；</li>
 *   <li><strong>凭什么这么算</strong>：逐笔流水——每一笔进了多少吨、按什么单价计、给谁。</li>
 * </ol>
 *
 * <p>单价那一层必须留着：价值 = 数量 × 单价，只说结果不说乘的是哪个价，
 * 读者没法判断这个数可不可信。但它降为一行说明，不再充当主角。</p>
 */
function StockValueDrawer({item, onClose}: {item: CostStockItem; onClose: () => void}) {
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
    api.costingStockLedger({materialId: item.materialId, page, pageSize: 20}, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取价值明细失败。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
    return () => current.abort();
  }, [item.materialId, page]);

  const rows = data?.items ?? [];
  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / 20)) : 1;
  const firstLoad = loading && data == null;

  // 数量与金额都取该库存行自己的值：表格里算过一遍，抽屉不再重算，
  // 免得两处四舍五入不同出现「抽屉 822,000.00、表格 822,000.00」这类对不上的数。
  const physical = item.physicalQuantityTon;
  const reserved = item.reservedQuantityTon;
  const available = item.availableQuantityTon;
  const reservedYuan = item.estimatedReservedValueYuan;
  const availableYuan = item.estimatedAvailableValueYuan;

  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer en-sheet en-order-sheet" onClick={event => event.stopPropagation()}
             role="dialog" aria-label={`${item.materialName} 库存价值`}>
        <header className="en-sheet-head">
          <div>
            <h3>{item.materialName}</h3>
            <p className="en-sheet-meta">
              {item.materialCode} · 库存 {ton(physical)} 吨
            </p>
          </div>
          <div className="en-sheet-head-right">
            {/* 状态只说这一行价值可不可信，不说「已核算」——那是过程，不是结论。 */}
            {item.estimatedTotalValueYuan != null
              ? <span className="en-state en-state-ok">已按单价估值</span>
              : <span className="en-state en-state-warn">尚未维护单价</span>}
            <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
          </div>
        </header>
        <div className="en-drawer-body en-sheet-body">
          {error && <p className="en-error">{error}</p>}
          {firstLoad && <p className="en-hint">读取中…</p>}

          <section className="en-summary">
            <p className="en-summary-label">按物料价估值</p>
            <p className={`en-summary-amount${item.estimatedTotalValueYuan != null ? '' : ' en-summary-amount-na'}`}>
              {item.estimatedTotalValueYuan != null
                ? <><span className="en-cur">¥</span>{money(item.estimatedTotalValueYuan).slice(1)}</>
                : '尚未维护单价'}
            </p>

            {/* 一句话说清它是怎么来的：数量 × 单价。只给结果不给乘法，读者没法判断这个数可不可信。 */}
            <p className="en-summary-line">
                  {item.valuationPriceYuanPerTon != null
                    ? <>
                        {ton(physical)} 吨 × {unitCost(item.valuationPriceYuanPerTon)} 元/吨（
                        {item.valuationInherited ? '借用铜原材料价' : '该物料维护价'}
                        {item.valuationEffectiveDate ? `，${item.valuationEffectiveDate} 起` : ''}）。
                        {item.valuationInherited && '该物料尚未单独定价，按纯铜基准价估算。'}
                      </>
                    : '该物料与铜原材料都未维护单价，因此暂不给出金额。'}
            </p>

            {/* 三行各占整行：两列排布时「已占用 / 可用」会挤在一条线上，金额和说明
                糊成一团。价值这块本来就只有三个数，一行一个反而读得快。 */}
            <dl className="en-summary-facts en-facts-stack">
              <div>
                <dt>库存数量</dt>
                <dd>{ton(physical)} 吨<span className="en-fact-rule">含已被订单占用的部分</span></dd>
              </div>
              <div>
                <dt>其中已占用</dt>
                <dd>
                  {ton(reserved)} 吨
                  {reservedYuan != null && <span className="en-fact-rule">{money(reservedYuan)}</span>}
                </dd>
              </div>
              <div>
                <dt>可用</dt>
                <dd>
                  {ton(available)} 吨
                  {availableYuan != null && <span className="en-fact-rule">{money(availableYuan)}</span>}
                </dd>
              </div>
            </dl>
          </section>

          <section className="en-sheet-section">
            {rows.length === 0 ? (
              <p className="en-sheet-row">
                <span className="en-sheet-row-title">价值明细</span>
                <span className="en-sheet-row-text">这次核算没有为这个物料记录数量与金额。</span>
              </p>
            ) : (
              <details className="en-sheet-details" open>
                <summary>
                  <span className="en-sheet-summary-title">价值明细</span>
                  <span className="en-sheet-summary-aside">
                    {/* 合计用流水自己加出来的数，不引用页头那个估值：两者口径不同
                        （一张是逐笔入库与领用的余额，一张是数量 × 现价）。混用会出现
                        「明细加起来 632,266.67、摘要写 600,000」这种看不懂的差。 */}
                    {data?.total ?? rows.length} 笔
                  </span>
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
                      </tr>
                    </thead>
                    <tbody>
                      {rows.map(row => <LedgerRow key={row.stockCostLedgerId} row={row} />)}
                    </tbody>
                  </table>
                </div>
                <p className="en-sheet-foot">
                  金额＝数量 × 单价，逐笔相加即这批货的入库价值；领用记负数，所以合计是余额而不是累计投入。
                </p>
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
      {/* 「算给谁」一列已撤（2026-12-03）：这一页的流水是「货进库、货出库」，
          订单归属发生在库存之外——库里 52 条成本流水的 order_id 全是 NULL，
          这一列永远只有「未归属」，却占了一列的宽度。
          要追「这批货归了哪张单」，去订单盈亏的「测算依据」（K04）。 */}
    </tr>
  );
}
