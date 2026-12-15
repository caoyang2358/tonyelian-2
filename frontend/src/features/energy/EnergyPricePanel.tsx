import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ApiError, ENERGY_SCOPE_LABELS, ENERGY_TYPES, api } from '../../lib/api';
import type {
  AffectedScope, CostingStatus, EnergyPricePageResult, EnergyType, PendingRecalc,
  PendingRecalcPage, WorkshopOption,
} from '../../lib/api';
import { formatPrice, historicalPriceImpact, priceError } from './energyPriceFormat';
import { money } from './costingFormat';
import { CostingRunsPanel } from './CostingRunsPanel';
import { today } from '../../lib/dataClock';
import type { EnergyPriceTarget } from './EnergyStatisticsPage';
import './energy.css';

/**
 * S2-E04—E06 能源价格维护。
 *
 * <p>这一页要回答两个问题，不能混在一起：</p>
 * <ul>
 *   <li>「录了哪些价」——列表，按生效日倒序，可翻修订历史；</li>
 *   <li>「某天该用哪个价」——选定车间与用能日后的匹配结果，专用优先、无则回退通用。</li>
 * </ul>
 *
 * <p>录错价不改行：同一天同范围再录一次，新价生效、旧价自动留档（2026-12-03 起
 * 不再提供「更正原价格」）。价格是核算依据，改掉它会让已经算过的账无法复算——
 * 而已经算过的账本来也不会因为改价而变。</p>
 */

const OPERATOR_STORAGE_KEY = 'en-operator-name';

/** 登记价格后受影响区间的核算状态。三值来自接口校验，未知值原样回退，不吞信息。 */
const CORRECTION_STATUS_LABELS: Record<string, string> = {
  PENDING: '该区间需重新核算',
  COMPLETE: '该区间已核算',
  NOT_APPLICABLE: '该区间无需补算',
};

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, char => {
    const random = Math.floor(Math.random() * 16);
    return (char === 'x' ? random : (random & 0x3) | 0x8).toString(16);
  });
}

function rememberedOperator(): string {
  try { return window.localStorage.getItem(OPERATOR_STORAGE_KEY) || ''; }
  catch { return ''; }
}

function rememberOperator(name: string) {
  try { window.localStorage.setItem(OPERATOR_STORAGE_KEY, name); } catch { /* 隐私模式下忽略 */ }
}

interface Filters {
  energyType: string;
  scope: string;
  effectiveFrom: string;
  effectiveTo: string;
  includeHistory: boolean;
}

const EMPTY_FILTERS: Filters = {
  energyType: '', scope: '', effectiveFrom: '', effectiveTo: '', includeHistory: false,
};

export function EnergyPricePanel({initialTarget, onConsumeInitialTarget}: {
  /** 从总量统计的缺单价卡片跳过来时，带着能源、车间与缺价日期直接打开登记弹窗。 */
  initialTarget?: EnergyPriceTarget | null;
  onConsumeInitialTarget?: () => void;
} = {}) {
  const [filters, setFilters] = useState<Filters>(EMPTY_FILTERS);
  const [page, setPage] = useState(1);
  const [matchWorkshop, setMatchWorkshop] = useState('');
  const [matchDate, setMatchDate] = useState('');
  const [data, setData] = useState<EnergyPricePageResult | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<{
    text: string; scope: AffectedScope; status: CostingStatus;
  } | null>(null);
  const [workshops, setWorkshops] = useState<WorkshopOption[]>([]);
  const [dialogOpen, setDialogOpen] = useState(false);
  /** 从总量统计跳来时带进来的预填目标，只在首次挂载时消费一次；关闭弹窗后置空。 */
  const [priceTarget, setPriceTarget] = useState<EnergyPriceTarget | null>(initialTarget ?? null);

  // 目标只消费一次：关闭弹窗后父层已清空，重算导致重挂载时不会再自己弹出来。
  useEffect(() => {
    if (initialTarget) onConsumeInitialTarget?.();
  }, []);

  const controller = useRef<AbortController | null>(null);

  useEffect(() => {
    api.referenceData()
      .then(result => setWorkshops(result.data.workshops.filter(item => item.enabled)))
      .catch(() => setWorkshops([]));
  }, []);

  const reload = useCallback((nextPage = page) => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    setError(null);
    api.energyPrices({
      energyType: filters.energyType || undefined,
      scope: filters.scope || undefined,
      effectiveFrom: filters.effectiveFrom || undefined,
      effectiveTo: filters.effectiveTo || undefined,
      includeHistory: filters.includeHistory || undefined,
      // 匹配要能源、车间、用能日三者齐备。能源复用列表筛选的那个值——接口的 energyType
      // 同时作用于列表与匹配，分开设两个下拉必然出现"列表看电、匹配算水"的矛盾。
      actualDate: matchDate && matchWorkshop && filters.energyType ? matchDate : undefined,
      // 通用价不属于任何车间：范围选通用时不能再带 workshopId，
      // 否则后端会按「通用 + 指定车间」判为互斥参数而拒绝整个请求。
      workshopId: matchDate && matchWorkshop && filters.energyType && filters.scope !== 'GENERAL'
        ? matchWorkshop : undefined,
      page: nextPage,
      pageSize: 20,
    }, current.signal)
      .then(result => { if (!current.signal.aborted) setData(result.data); })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取能源价格失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
  }, [filters, matchDate, matchWorkshop, page]);

  useEffect(() => { reload(page); }, [reload, page]);

  // 常驻待办：价目与已核算的账对不对得上，不能只靠「刚保存过」那一条提示。
  // 提示条可以关掉，待办不能——它什么时候消失由数据决定，不由人点关闭。
  const [pending, setPending] = useState<PendingRecalcPage | null>(null);
  const loadPending = useCallback(() => {
    api.pendingRecalculations()
      .then(result => setPending(result.data))
      // 读不到待办不该把整页挡掉：价格列表本身还能看能录。
      .catch(() => setPending(null));
  }, []);
  useEffect(() => { loadPending(); }, [loadPending]);

  useEffect(() => () => controller.current?.abort(), []);

  const matched = data?.matchedPrice ?? null;
  const totalPages = data ? Math.max(1, Math.ceil(Number(data.total ?? 0) / Number(data.pageSize || 20))) : 1;
  // 列表为空时必须是「筛选没命中」还是「一条都没录过」：两者给同一句话会误导——
  // 上面按用能日能查到价，下面却说「尚未录入」，明显自相矛盾。
  const scopedByMatch = Boolean(matchWorkshop && matchDate && filters.energyType);
  const filtersByWorkshop = scopedByMatch && filters.scope !== 'GENERAL';
  const hasFilter = Boolean(filters.energyType || filters.scope || filters.effectiveFrom
    || filters.effectiveTo || filters.includeHistory || scopedByMatch);
  const workshopName = useMemo(
    () => (id: string | null) => {
      if (!id) return '全部车间';
      return workshops.find(item => item.id === id)?.name ?? `车间 ${id}`;
    },
    [workshops]);

  // 补算不自动跟着改价跑：它对整段区间重算一次成本，有副作用，得由人按下按钮。
  // 这里只是把「这次改价影响到哪一段」备好，等读者在提示条上点「重新核算该区间」。
  const [impact, setImpact] = useState<
    {from: string; to: string; operator: string; requestId: string; workshopIds: string[]} | null>(null);
  const [recalculating, setRecalculating] = useState(false);
  const [recalcError, setRecalcError] = useState('');
  const impactDialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    if (impact) impactDialog.current?.showModal();
  }, [impact]);

  const recalculate = async () => {
    if (!impact || recalculating) return;
    // 待办里带了涉及哪些车间：按它们限定范围，不顺手把全库重算一遍。
    const scope = {from: impact.from, to: impact.to, workshopIds: impact.workshopIds};
    setRecalculating(true);
    setRecalcError('');
    try {
      const result = await api.costingRecalculate({
        requestId: impact.requestId, operatorName: impact.operator,
        reason: `能源价格调整（${impact.from} 至 ${impact.to}），更新完整成本台账`,
      });
      setImpact(null);
      const receipt = result.data;
      setNotice({
        text: receipt.status === 'COMPLETED'
          ? `能源调价补算已完成，核算运行 #${receipt.costRunId}。`
          : `核算运行 #${receipt.costRunId} 已登记，仍有成本待核算：`
            + receipt.missingItems.map(item => item.message).join('、'),
        scope,
        status: receipt.status === 'COMPLETED' ? 'COMPLETE' : 'PENDING',
      });
      // 补算完成后待办应当自愈消失；重新拉一次，让页面说的是账上的事实而不是本地推断。
      loadPending();
    } catch (error) {
      setRecalcError(error instanceof Error ? error.message : '补算失败，请重试。');
    } finally { setRecalculating(false); }
  };

  /** 从常驻待办直接发起补算：区间与车间都由待办给出，不用人再填。 */
  const startRecalc = (item: PendingRecalc) => {
    setRecalcError('');
    setImpact({
      from: item.from, to: item.to,
      operator: rememberedOperator() || '未填写经办人',
      requestId: newRequestId(),
      workshopIds: item.workshopIds,
    });
  };

  const handleSaved = (message: string, scope: AffectedScope, status: CostingStatus) => {
    setDialogOpen(false);
    setNotice({text: message, scope, status});
    setPage(1);
    reload(1);
    // 刚改完价，待办可能刚长出来（或刚被同价重录消掉），立刻按账上的事实重算一遍。
    loadPending();
  };

  // 「更正原价格」已停用（2026-12-03）：已算过的账不会因改价而变，改价只会让查价页
  // 与成本页对不上。录错价的出路改为「新增」，同一天同范围直接覆盖，旧行自动留档。

  return (
    <div className="en-price">
      <div className="en-toolbar">
        <label className="en-field">
          <span>能源类型</span>
          <select value={filters.energyType}
            onChange={event => { setFilters({...filters, energyType: event.target.value}); setPage(1); }}>
            <option value="">全部能源</option>
            {ENERGY_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <label className="en-field">
          <span>适用范围</span>
          <select value={filters.scope}
            onChange={event => { setFilters({...filters, scope: event.target.value}); setPage(1); }}>
            <option value="">全部范围</option>
            <option value="GENERAL">通用</option>
            <option value="WORKSHOP">车间专用</option>
          </select>
        </label>
        <label className="en-field">
          <span>生效日期起</span>
          <input type="date" value={filters.effectiveFrom}
            onChange={event => { setFilters({...filters, effectiveFrom: event.target.value}); setPage(1); }} />
        </label>
        <label className="en-field">
          <span>生效日期止</span>
          <input type="date" value={filters.effectiveTo}
            onChange={event => { setFilters({...filters, effectiveTo: event.target.value}); setPage(1); }} />
        </label>
        <label className="en-checkbox">
          <input type="checkbox" checked={filters.includeHistory}
            onChange={event => { setFilters({...filters, includeHistory: event.target.checked}); setPage(1); }} />
          <span>含已失效的旧价格</span>
        </label>
        <button type="button" className="button button-primary en-add" onClick={() => setDialogOpen(true)}>
          维护价格
        </button>
      </div>

      <p className="en-hint en-scope-note">
        「通用」对所有车间生效，车间未单独定价时适用；「车间专用」仅对所选车间生效，优先级高于通用价。
      </p>
      {/* 原先这里还有一段 60 字的「到户综合单价」口径说明。撤掉的理由：同一句话
          在登记弹窗里已经写过一遍（见 PriceDialog 底部提示），页面上再摆一遍，
          等于让人先读一段、填的时候再读一遍。口径该在动手那一刻给，不是进门时给。 */}

      {/* 「查询指定日期适用价格」原先是一整块常驻区域，默认空着，只写一句
          「请先选择能源类型」，占掉一整条横向空间。改成默认收起，需要时点开。 */}
      <details className="en-match">
        <summary className="en-match-title">查询某个日期当天适用的价格</summary>
        <div className="en-match-controls">
          <label className="en-field">
            <span>车间</span>
            <select value={matchWorkshop} onChange={event => setMatchWorkshop(event.target.value)}>
              <option value="">选择车间</option>
              {workshops.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
            </select>
          </label>
          <label className="en-field">
            <span>用能日期</span>
            <input type="date" value={matchDate} max={today()}
              onChange={event => setMatchDate(event.target.value)} />
          </label>
          {matchWorkshop && matchDate && (
            <button type="button" className="button button-small"
              onClick={() => { setMatchWorkshop(''); setMatchDate(''); }}>
              清除
            </button>
          )}
        </div>
        <div className="en-match-result">
          {!filters.energyType
            ? <span className="en-muted">先在上方选择能源类型。</span>
            : !matchWorkshop || !matchDate
              ? <span className="en-muted">选择车间与日期后，此处显示当日适用价格。</span>
              : loading
                ? <span className="en-muted">查询中…</span>
                : matched
                  ? <span>
                      适用价 <strong>{formatPrice(matched.unitPriceYuanPerUnit)}</strong> 元/{matched.unitCode}
                      <span className="en-match-meta">
                        {ENERGY_SCOPE_LABELS[matched.scope]} · 自 {matched.effectiveDate} 起生效 · 价格编号 {matched.priceId}
                      </span>
                    </span>
                  : <span className="en-missing">当日无可用价格：用量照常记录，单价与费用暂为空，请先录入价格。</span>}
        </div>
        {matchWorkshop && matchDate && filters.energyType && (
          <p className="en-match-hint">
            {filters.scope === 'GENERAL'
              ? '当前筛选为通用价，下方列表不按车间过滤；如需查看本车间专用价，请将「适用范围」改为车间专用。'
              : '选择车间后，下方列表仅显示该车间价格；点击「清除」恢复全部车间。'}
          </p>
        )}
      </details>

      {/* 常驻待办：价改过、账还没跟着算的区间。它和下面那条 notice 回答的不是同一个问题——
          notice 说「刚才做了什么」，这条说「还有什么没做」。后者不能靠点关闭消掉：
          什么时候消失由账决定，不由人决定。 */}
      {pending && pending.items.length > 0 && (
        <div className="en-notice en-pending" role="status">
          <strong>待补算 {pending.items.length} 项</strong>
          <span className="en-pending-lede">
            价目已改，但已核算的账仍按旧价。补算完成后本条自动消失。
          </span>
          <ul className="en-pending-list">
            {pending.items.map(item => (
              <li key={item.energyType}>
                <span>
                  {item.energyTypeName}：{item.from}
                  {item.to !== item.from && ` 至 ${item.to}`}，共 {item.staleDays} 天
                  {item.oldUnitPrice != null && item.newUnitPrice != null
                    && `；单价 ${formatPrice(item.oldUnitPrice)} → ${formatPrice(item.newUnitPrice)} 元/${item.unitCode ?? ''}`}
                  {item.estimatedDeltaYuan != null && `；预计差额 ${money(item.estimatedDeltaYuan)}`}
                </span>
                <button type="button" className="en-link" onClick={() => startRecalc(item)}>
                  补算该区间
                </button>
              </li>
            ))}
          </ul>
        </div>
      )}

      {notice && <p className="en-notice" role="status">{notice.text}
        {/* 只有确有耗用的区间才有可补的核算。未涉及核算区间时不放这个按钮，
            否则会把人引向一次什么都不改变的空补算。 */}
        {notice.status === 'PENDING' && (
          <button type="button" className="en-link" onClick={() => {
            const historical = historicalPriceImpact(
              {from: notice.scope.from, to: notice.scope.to ?? null}, today());
            if (!historical) {
              setNotice({...notice, text: notice.text + '受影响区间尚未结束，暂无需补算。'});
              return;
            }
            setRecalcError('');
            setImpact({
              from: historical.from, to: historical.to,
              operator: rememberedOperator() || '未填写经办人',
              requestId: newRequestId(),
              workshopIds: [],
            });
          }}>
            重新核算该区间
          </button>
        )}
        <button type="button" className="en-link" onClick={() => setNotice(null)}>关闭</button>
      </p>}
      {error && <p className="en-error" role="alert">{error}</p>}

      <div className="en-table-wrap">
        <table className="en-table">
          <thead>
            <tr>
              <th scope="col">能源</th>
              <th scope="col">适用范围</th>
              <th scope="col">生效日期</th>
              <th scope="col" title="到户综合单价：含基本电费、力调电费、污水处理费等全部附加，不是目录电价">单价</th>
              <th scope="col">经办人</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && (
              <tr><td colSpan={5} className="en-empty">读取中…</td></tr>
            )}
            {!loading && data && data.items.length === 0 && (
              <tr><td colSpan={5} className="en-empty">
                {hasFilter
                  ? <>
                      当前筛选条件下无价格记录。上方适用价按用能日期单独查询，不受此处筛选影响；
                      可放宽能源类型、适用范围或生效日期
                      {filtersByWorkshop ? '，或点击「清除」恢复全部车间' : ''}后重试。
                    </>
                  : '尚未录入价格。建议先录入一条通用价，再按车间细化；无价格时，用能记录将停留在待核算状态。'}
              </td></tr>
            )}
            {data?.items.map(row => (
              // 变更原因不再占一列：多数行是「—」，偶尔一行有字，却要占掉一格宽。
              // 但它不能消失——价格是核算依据，为什么改这一笔必须能查。挂到整行悬停上：
              // 想追问的人鼠标停一下就有，不追问的人不会被一列横线打扰。
              <tr key={row.priceId} className={row.current ? undefined : 'en-row-history'}
                  title={row.reason ? `变更原因：${row.reason}` : undefined}>
                <td>{ENERGY_TYPES.find(item => item.code === row.energyType)?.label ?? row.energyType}</td>
                <td>
                  {ENERGY_SCOPE_LABELS[row.scope]}
                  <span className="en-scope-detail">{workshopName(row.workshopId)}</span>
                </td>
                {/* 「状态」列已删（2026-12-03）：11 行全是「当前有效」，一列只有一个值。
                    失效行整行变灰并加「已失效」小字，需要时一眼能认出来。 */}
                <td className="en-mono">
                  {row.effectiveDate}
                  {!row.current && <span className="en-scope-detail">已失效</span>}
                </td>
                <td className="en-mono" title={`${row.unitPriceYuanPerUnit} 元/${row.unitCode}`}>
                  {formatPrice(row.unitPriceYuanPerUnit)}
                  <span className="en-unit">元/{row.unitCode}</span>
                </td>
                <td>{row.operatorName ?? '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="en-pager">
        <span>共 {data?.total ?? 0} 条</span>
        <div>
          <button type="button" className="button button-small" disabled={page <= 1} onClick={() => setPage(page - 1)}>上一页</button>
          <span className="en-pager-index">第 {page} / {totalPages} 页</span>
          <button type="button" className="button button-small" disabled={page >= totalPages} onClick={() => setPage(page + 1)}>下一页</button>
        </div>
      </div>

      {impact && <dialog ref={impactDialog} className="price-impact" aria-labelledby="impact-title"
        onCancel={event => {event.preventDefault(); if (!recalculating) setImpact(null);}}>
        <h3 id="impact-title">按新价格重算成本</h3>
        <p>生效区间涉及 {impact.from} 至 {impact.to} 的用能记录。现在按各日适用价格重新生成完整成本台账？</p>
        {recalcError && <p role="alert">{recalcError}</p>}
        <footer>
          <button className="button" disabled={recalculating} onClick={() => setImpact(null)}>稍后处理</button>
          <button className="button button-primary" disabled={recalculating} onClick={recalculate}>
            {recalculating ? '正在补算…' : '确认补算'}
          </button>
        </footer>
      </dialog>}
      {/* 核算记录（S2-K10）放这里，不占页签：调价是账变旧的起因，改完价想追「这一版是谁算的、
          算出多少」就在同一页往下翻，不必记住一个内部版本号再跑别的页签去查。
          默认收起——它属审计口径，平时不占版面。 */}
      <details className="en-sheet-details en-runs-fold">
        <summary>
          <span className="en-sheet-summary-title">核算记录</span>
          <span className="en-sheet-summary-aside">调价后重算的历次结果，含失败的那次</span>
        </summary>
        <CostingRunsPanel showCurrent={false} />
      </details>

      {(dialogOpen || priceTarget) && (
        <PriceDialog workshops={workshops} initialTarget={priceTarget}
          onClose={() => { setDialogOpen(false); setPriceTarget(null); }}
          onSaved={handleSaved} />
      )}
    </div>
  );
}

interface PriceDialogProps {
  workshops: WorkshopOption[];
  /** 从总量统计的缺单价卡片跳来时带的能源、车间与缺价日期，用来预填表单。 */
  initialTarget?: EnergyPriceTarget | null;
  onClose: () => void;
  onSaved: (message: string, scope: AffectedScope, status: CostingStatus) => void;
}

/**
 * 登记能源价格。
 *
 * <p>只有「新增」一种模式：2026-12-03 起「更正原价格」停用。理由是已算过的账不会因为
 * 改价而变（核算把当时的价快照存在分摊行里），改完会出现「查价页显示 0.85、11-19
 * 那张单仍按 0.80 算」的不一致，而且没有任何提示。</p>
 *
 * <p>录错价的出路是「重录一遍」：同一天同范围允许再录，后录入的生效，旧行自动留档。
 * 这比先找原价再改少一步，也不会漏改。</p>
 */
function PriceDialog({workshops, initialTarget, onClose, onSaved}: PriceDialogProps) {
  const initialEnergy = ENERGY_TYPES.some(item => item.code === initialTarget?.energyType)
    ? initialTarget!.energyType as EnergyType
    : 'ELECTRICITY';
  const [energyType, setEnergyType] = useState<EnergyType>(initialEnergy);
  const [workshopId, setWorkshopId] = useState<string>(initialTarget?.workshopId ?? '');
  const [effectiveDate, setEffectiveDate] = useState(initialTarget?.actualDate || today());
  const [unitPrice, setUnitPrice] = useState('');
  const [operatorName, setOperatorName] = useState(rememberedOperator());
  const [saving, setSaving] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});

  const unit = ENERGY_TYPES.find(item => item.code === energyType)?.unit ?? '';

  const submit = () => {
    const errors: Record<string, string> = {};
    const priceProblem = priceError(unitPrice);
    if (priceProblem) errors.unitPriceYuanPerUnit = priceProblem;
    if (!effectiveDate) errors.effectiveDate = '生效日期为必填项。';
    if (!operatorName.trim()) errors.operatorName = '经办人为必填项。';
    setFieldErrors(errors);
    if (Object.keys(errors).length > 0) return;

    setSaving(true);
    setFailure(null);
    rememberOperator(operatorName.trim());
    const requestId = newRequestId();

    const done = (message: string, scope: AffectedScope, status: CostingStatus) => {
      setSaving(false);
      onSaved(message, scope, status);
    };
    const fail = (cause: unknown) => {
      setSaving(false);
      setFailure(cause instanceof ApiError ? cause.message : '保存失败，请稍后重试。');
    };

    api.createEnergyPrice({
      energyType,
      workshopId: workshopId || null,
      effectiveDate,
      unitCode: unit,
      unitPriceYuanPerUnit: unitPrice.trim(),
    }, {requestId, operatorName: operatorName.trim()})
      .then(result => {
        const scope = result.data.affectedScope;
        const range = scope.to ? `${scope.from} 至 ${scope.to}` : `${scope.from} 起`;
        done(`已登记价格 ${result.data.priceId}，自 ${range} 起用；`
          + `${CORRECTION_STATUS_LABELS[result.data.status] ?? result.data.status}。`
          + '已经算过的历史成本仍按原价格，不会跟着变。', scope, result.data.status);
      })
      .catch(fail);
  };

  return (
    <div className="en-overlay" role="dialog" aria-modal="true" aria-label="登记能源价格">
      <div className="en-dialog">
        <header>
          <h3>登记能源价格</h3>
          <button type="button" className="en-close" aria-label="关闭" onClick={onClose}>×</button>
        </header>

        <div className="en-form">
          <label className="en-field">
            <span>能源</span>
            <select value={energyType} onChange={event => setEnergyType(event.target.value as EnergyType)}>
              {ENERGY_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
            </select>
          </label>
          <label className="en-field">
            <span>范围</span>
            <select value={workshopId} onChange={event => setWorkshopId(event.target.value)}>
              <option value="">通用（全部车间）</option>
              {workshops.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
            </select>
          </label>
          <label className="en-field">
            <span>生效日期</span>
            <input type="date" value={effectiveDate} onChange={event => setEffectiveDate(event.target.value)} />
            {fieldErrors.effectiveDate && <em className="en-field-error">{fieldErrors.effectiveDate}</em>}
          </label>
          <label className="en-field">
            <span>单价（元/{unit}）</span>
            <input inputMode="decimal" value={unitPrice} placeholder="例如 0.8"
              onChange={event => setUnitPrice(event.target.value)} />
            {fieldErrors.unitPriceYuanPerUnit
              ? <em className="en-field-error">{fieldErrors.unitPriceYuanPerUnit}</em>
              : <em className="en-hint">可填 0（自产或免费）；单位自动带出。</em>}
          </label>
          <label className="en-field en-field-wide">
            <span>经办人</span>
            <input value={operatorName} placeholder="填写操作人姓名"
              onChange={event => setOperatorName(event.target.value)} />
            {fieldErrors.operatorName && <em className="en-field-error">{fieldErrors.operatorName}</em>}
          </label>
        </div>

        {/* 只留一条提醒，说两件事：这条价怎么生效、单价填什么。
            顺带交代「同一天再录一次会覆盖」——这是录错价唯一的修正方式，
            不写出来，用户会以为又录重了。 */}
        <p className="en-dialog-note">
          按用能日生效，已算过的历史成本不受影响；同一天同范围再录一次会覆盖旧价。
          {' '}
          单价填<strong>账单总额 ÷ 用量</strong>。
        </p>

        {failure && <p className="en-error" role="alert">{failure}</p>}

        <footer>
          <button type="button" className="button" onClick={onClose} disabled={saving}>取消</button>
          <button type="button" className="button button-primary" onClick={submit} disabled={saving}>
            {saving ? '保存中…' : '保存'}
          </button>
        </footer>
      </div>
    </div>
  );
}
