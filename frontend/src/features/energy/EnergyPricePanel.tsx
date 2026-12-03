import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ApiError, ENERGY_SCOPE_LABELS, ENERGY_TYPES, api } from '../../lib/api';
import type {
  AffectedScope, CostingStatus, EnergyPricePageResult, EnergyPriceSummary, EnergyType, WorkshopOption,
} from '../../lib/api';
import { formatPrice, priceError } from './energyPriceFormat';
import { today } from '../../lib/dataClock';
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
 * <p>录错价不改行：走「更正原价格」，原值原样留在历史里。价格是核算依据，
 * 改掉它会让已经算过的账无法复算。</p>
 */

const OPERATOR_STORAGE_KEY = 'en-operator-name';

/** 更正后受影响区间的核算状态。三值来自接口校验，未知值原样回退，不吞信息。 */
const CORRECTION_STATUS_LABELS: Record<string, string> = {
  PENDING: '该区间需重新核算',
  COMPLETE: '该区间已核算',
  NOT_APPLICABLE: '该区间无能源消耗记录',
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

export interface EnergyPricePanelProps {
  /**
   * 把「这次改动影响到哪一段」变成可执行的动作：带着范围与原因跳到补算页。
   *
   * <p>价格变更不自动触发补算——重不重算由人决定（K05 的区间是显式入参）。
   * 这里只负责把人需要的信息递过去，不替他按下执行。</p>
   */
  onRequestRecalc?: (range: {from: string; to: string | null}) => void;
}

export function EnergyPricePanel({onRequestRecalc}: EnergyPricePanelProps = {}) {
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

  const handleSaved = (message: string, scope: AffectedScope, status: CostingStatus) => {
    setDialogOpen(false);
    setNotice({text: message, scope, status});
    setPage(1);
    reload(1);
  };

  // 表格只列价、不再挂操作列，所以「哪几条还能改」必须由这里备齐：只取当前有效的行，
  // 已更正的历史行是只读的审计痕迹，不能在弹窗里选到、再改一次。
  const changeable = (data?.items ?? []).filter(row => row.current);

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
          <span>含被更正的旧价格</span>
        </label>
        <button type="button" className="button button-primary en-add" onClick={() => setDialogOpen(true)}>
          维护价格
        </button>
      </div>

      <p className="en-hint en-scope-note">
        「通用」对所有车间生效，车间未单独定价时适用；「车间专用」仅对所选车间生效，优先级高于通用价。
      </p>
      {/* 「单价」两个字本身有歧义：可以填电费单上的目录电价，也可以填账单均价，两者差着
          基本电费、力调电费、污水处理费等一整块固定与附加费用。页面此前没说该填哪个，
          等于把口径留给录入人凭习惯决定——而成本是用这个数直接乘用量的，填错就是整月失真。 */}
      <p className="en-hint en-scope-note">
        单价填<strong>到户综合单价</strong>：当月能源费用总额 ÷ 当月用量，含基本电费、力调电费、
        污水处理费、水资源税、超额加价等全部附加，<strong>不是目录电价</strong>。
        只抄目录电价，基本电费等固定费用不会进入成本。
      </p>

      <div className="en-match">
        <p className="en-match-title">查询指定日期适用价格</p>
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
            ? <span className="en-muted">
                请先选择能源类型。价格按能源分别维护，未选择则无法匹配。
              </span>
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
      </div>

      {notice && <p className="en-notice" role="status">{notice.text}
        {/* 只有确有耗用的区间才有可补的核算。未涉及核算区间时不放这个按钮，
            否则会把人引向一次什么都不改变的空补算。 */}
        {notice.status === 'PENDING' && onRequestRecalc && (
          <button type="button" className="en-link"
            onClick={() => onRequestRecalc({from: notice.scope.from, to: notice.scope.to})}>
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
              <th scope="col">状态</th>
              <th scope="col">经办人</th>
            </tr>
          </thead>
          <tbody>
            {loading && !data && (
              <tr><td colSpan={6} className="en-empty">读取中…</td></tr>
            )}
            {!loading && data && data.items.length === 0 && (
              <tr><td colSpan={6} className="en-empty">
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
                <td className="en-mono">{row.effectiveDate}</td>
                <td className="en-mono" title={`${row.unitPriceYuanPerUnit} 元/${row.unitCode}`}>
                  {formatPrice(row.unitPriceYuanPerUnit)}
                  <span className="en-unit">元/{row.unitCode}</span>
                </td>
                <td>
                  {row.current
                    ? <span className="en-badge en-badge-current">当前有效</span>
                    : <span className="en-badge">已被更正</span>}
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

      {dialogOpen && (
        <PriceDialog workshops={workshops} changeable={changeable}
          onClose={() => setDialogOpen(false)} onSaved={handleSaved} />
      )}
    </div>
  );
}

interface PriceDialogProps {
  workshops: WorkshopOption[];
  /** 当前有效、可以被更正的价格；弹窗里直接选一条进入更正模式。 */
  changeable: EnergyPriceSummary[];
  onClose: () => void;
  onSaved: (message: string, scope: AffectedScope, status: CostingStatus) => void;
}

/**
 * 新增与更正共用一个弹窗：两者字段相同，差别只在「从空白开始」还是「从原价带出」，
 * 以及提交走哪个接口。分成两个组件会把同一套校验写两遍。
 *
 * <p>入口也合并了：列表不再为每行配一个「更正」按钮，改价先进这个弹窗，
 * 在「维护方式」里选一条已有价格。这样删除列表操作列之后，改价的路径不但没丢，
 * 反而只剩一条——登记和更正不会因为点错位置而走岔。</p>
 */
function PriceDialog({workshops, changeable, onClose, onSaved}: PriceDialogProps) {
  const [selectedId, setSelectedId] = useState('');
  const origin = changeable.find(row => row.priceId === selectedId) ?? null;
  const correcting = origin !== null;
  const [energyType, setEnergyType] = useState<EnergyType>('ELECTRICITY');
  const [workshopId, setWorkshopId] = useState<string>('');
  const [effectiveDate, setEffectiveDate] = useState(today());
  const [unitPrice, setUnitPrice] = useState('');
  const [reason, setReason] = useState('');
  const [operatorName, setOperatorName] = useState(rememberedOperator());
  const [saving, setSaving] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});

  const unit = ENERGY_TYPES.find(item => item.code === energyType)?.unit ?? '';

  const scopeLabel = (id: string | null) =>
    id ? (workshops.find(item => item.id === id)?.name ?? `车间 ${id}`) : '通用';

  /** 切换维护方式：选中已有价就带出它的四个字段，退回「新增」则清空成一张白纸。 */
  const pick = (id: string) => {
    setSelectedId(id);
    setFieldErrors({});
    setFailure(null);
    setReason('');
    const row = changeable.find(item => item.priceId === id);
    if (row) {
      setEnergyType(row.energyType);
      setWorkshopId(row.workshopId ?? '');
      setEffectiveDate(row.effectiveDate);
      setUnitPrice(row.unitPriceYuanPerUnit);
      return;
    }
    setEnergyType('ELECTRICITY');
    setWorkshopId('');
    setEffectiveDate(today());
    setUnitPrice('');
  };

  const submit = () => {
    const errors: Record<string, string> = {};
    const priceProblem = priceError(unitPrice);
    if (priceProblem) errors.unitPriceYuanPerUnit = priceProblem;
    if (!effectiveDate) errors.effectiveDate = '生效日期为必填项。';
    if (!operatorName.trim()) errors.operatorName = '经办人为必填项。';
    if (correcting && !reason.trim()) errors.reason = '更正原因不得为空，该内容将写入变更记录。';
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

    if (origin) {
      api.correctEnergyPrice(origin.priceId, {
        energyType,
        // 空字符串即"改为通用范围"，必须显式传 null，漏传会被当成"范围不变"。
        workshopId: workshopId || null,
        effectiveDate,
        unitCode: unit,
        unitPriceYuanPerUnit: unitPrice.trim(),
      }, {requestId, operatorName: operatorName.trim(), expectedVersion: origin.version, reason: reason.trim()})
        .then(result => {
          const scope = result.data.affectedScope;
          const range = scope.to ? `${scope.from} 至 ${scope.to}` : `${scope.from} 起`;
          done(`已更正：原价格 ${result.data.previousPriceId} 不再适用，新价格 ${result.data.priceId} 自 ${range} 起用；`
            + `${CORRECTION_STATUS_LABELS[result.data.status] ?? result.data.status}。`,
            scope, result.data.status);
        })
        .catch(fail);
    } else {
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
          done(`已新增价格 ${result.data.priceId}，自 ${range} 起用；`
            + `${CORRECTION_STATUS_LABELS[result.data.status] ?? result.data.status}。`
            + '已经算过的历史成本仍按原价格，不会跟着变。', scope, result.data.status);
        })
        .catch(fail);
    }
  };

  return (
    <div className="en-overlay" role="dialog" aria-modal="true" aria-label={correcting ? '更正原价格' : '新增价格'}>
      <div className="en-dialog">
        <header>
          <h3>{correcting ? '更正原价格' : '新增价格'}</h3>
          <button type="button" className="en-close" aria-label="关闭" onClick={onClose}>×</button>
        </header>

        {/* 登记与更正都从这里进：选「新增一条价格」是白纸，选某一条是把它的现值带出来。
            列表里已经不挂更正按钮，这是改价的唯一入口，所以放在最前面，不藏在角落。
            它决定下面这张表单是新登记还是改旧的，与字段不同层级，用一条分隔线隔开，
            免得被当成第一个待填字段。 */}
        <div className="en-mode">
          <label className="en-field">
            <span>维护方式</span>
            <select value={selectedId} onChange={event => pick(event.target.value)}>
              <option value="">新增一条价格</option>
              {changeable.length > 0 && (
                <optgroup label="更正已有价格">
                  {changeable.map(row => (
                    <option key={row.priceId} value={row.priceId}>
                      {ENERGY_TYPES.find(item => item.code === row.energyType)?.label ?? row.energyType}
                      {' · '}{scopeLabel(row.workshopId)}
                      {' · '}{formatPrice(row.unitPriceYuanPerUnit)} 元/{row.unitCode}
                      {' · '}{row.effectiveDate} 起
                    </option>
                  ))}
                </optgroup>
              )}
            </select>
            <em className="en-hint">
              {correcting
                ? '要改登记新价，请在上面选回「新增一条价格」。'
                : changeable.length > 0
                  ? `当前可改的有效价 ${changeable.length} 条；选一条即进入更正，原价留档、需填原因。`
                  : '当前没有可更正的价格，本次为首次登记。'}
            </em>
          </label>
        </div>

        {correcting && origin && (
          <div className="en-origin">
            <p>原价格 {origin.priceId}：{formatPrice(origin.unitPriceYuanPerUnit)} 元/{origin.unitCode}，
              自 {origin.effectiveDate} 起用，{ENERGY_SCOPE_LABELS[origin.scope]}。</p>
            <p className="en-muted">保存后旧价格会留在历史里，只是不再适用，不会被删掉。</p>
          </div>
        )}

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
          {correcting && (
            <label className="en-field en-field-wide">
              <span>更正原因</span>
              <textarea rows={2} value={reason} placeholder="说明为什么要改，例如：核对约定价格后更正原录入值"
                onChange={event => setReason(event.target.value)} />
              {fieldErrors.reason && <em className="en-field-error">{fieldErrors.reason}</em>}
            </label>
          )}
        </div>

        {/* 单价怎么填放在这条全宽提示里：半宽的输入框下方只容得下一行小字，
            塞进去会折成三行，既挤又没人读。这条提示本来就承担「保存后会发生什么」，
            口径与后果说在一起更连贯。 */}
        <p className="en-dialog-note">
          {correcting
            ? '更正会生成一条新价格，旧价格不再适用；受影响的那段成本需要重新核算。'
            : '按用能日期起用；已经算过的历史成本仍按原价格，不会被这次新增改掉。'}
          {' '}
          单价填<strong>到户综合单价</strong>（当月账单总额 ÷ 用量），不要直接抄账单上的单价。
        </p>

        {failure && <p className="en-error" role="alert">{failure}</p>}

        <footer>
          <button type="button" className="button" onClick={onClose} disabled={saving}>取消</button>
          <button type="button" className="button button-primary" onClick={submit} disabled={saving}>
            {saving ? '保存中…' : correcting ? '确认更正' : '保存'}
          </button>
        </footer>
      </div>
    </div>
  );
}
