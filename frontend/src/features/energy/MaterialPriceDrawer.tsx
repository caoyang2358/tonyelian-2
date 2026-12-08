import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { MaterialPricePage } from '../../lib/api';
import { money, unitCost } from './costingFormat';
import './costing.css';
import './energy.css';

/**
 * 物料单价的维护抽屉：按<strong>具体物料</strong>维护，外加一条铜原材料基准价。
 *
 * <p>两个动作：看当前用哪个价、登记一条新价。录错价就直接同日重录一遍——
 * 「更正」已于 2026-12-03 停用（物料价只用于估值、不参与核算，且这一列答的是
 * 「现在值多少」不是「历史上值多少」，更正只服务「改一条还没生效的录入错误」，
 * 而这件事重录一遍就解决了）。
 * 没有「删除」——价格是估值的依据，删掉一条，按它估过的数就再也解释不清了。</p>
 *
 * <p>为什么按物料而不是按物料类型：铜丝有 Φ2.0、Φ2.6 等多个规格，它们是不同的物料，
 * 价格也不一样。挂在类型上，新增一个规格就会直接拿到另一个规格的价，页面还看不出来。</p>
 *
 * <p>两类价回答两个问题：各物料自己的价用来算「按物料价估值」，铜原材料价是纯铜基准，
 * 用来算「按铜价估值」，两者之差是加工增值。物料没单独定价时会借用基准价，
 * 这个借用关系必须在录入前就看见，而不是算完才发现口径不对。</p>
 */

const OPERATOR_STORAGE_KEY = 'en-operator-name';

/** 下拉里的占位项。与空字符串区分开：空串是「纯铜基准价」，占位是「还没选」。 */
const PICK_PLACEHOLDER = '__pick__';

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, char => {
    const random = Math.floor(Math.random() * 16);
    return (char === 'x' ? random : (random & 0x3) | 0x8).toString(16);
  });
}

function rememberedOperator(): string {
  try { return window.localStorage.getItem(OPERATOR_STORAGE_KEY) || ''; } catch { return ''; }
}

function rememberOperator(name: string) {
  try { window.localStorage.setItem(OPERATOR_STORAGE_KEY, name); } catch { /* 隐私模式下忽略 */ }
}

interface FormState {
  /** 具体物料编号；空字符串表示纯铜基准价，占位值表示还没选。 */
  materialId: string;
  effectiveDate: string;
  unitPrice: string;
  reason: string;
  operatorName: string;
}

const EMPTY_FORM: FormState = {
  materialId: PICK_PLACEHOLDER,
  effectiveDate: '',
  unitPrice: '',
  reason: '',
  operatorName: '',
};

/** 物料名带上规格：两个铜丝规格同名不同规格，只写「铜丝」分不出是哪一件。 */
function materialLabel(name: string | null, specification: string | null): string {
  if (!name) return '—';
  return specification ? `${name}（${specification}）` : name;
}

/**
 * 纯铜基准价不是物料，用固定文案，避免它看起来像一件库存。
 *
 * <p>2026-12-08 会议第 4 条：铜板、铜杆、各规格铜丝是实际物料，铜市场参考价只是
 * 用于估值的价格信息，<b>不应作为额外库存物料</b>。库里的铜原料只有铜板，
 * 这一条不进库存表、不占库存数量，只回答「这些铜还原成纯铜值多少」。</p>
 */
const RAW_LABEL = '铜原材料（估值基准，非库存物料）';

export function MaterialPriceDrawer({asOfDate, onClose, onSaved}: {
  asOfDate: string | null; onClose: () => void; onSaved: () => void;
}) {
  const [data, setData] = useState<MaterialPricePage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [form, setForm] = useState<FormState>({...EMPTY_FORM, operatorName: rememberedOperator()});
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);
  const controller = useRef<AbortController | null>(null);

  const load = useCallback(() => {
    controller.current?.abort();
    const current = new AbortController();
    controller.current = current;
    setLoading(true);
    api.materialPrices({includeHistory: true, pageSize: 50}, current.signal)
      .then(result => { if (!current.signal.aborted) { setData(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取物料单价失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoading(false); });
  }, []);

  useEffect(() => { load(); }, [load]);
  useEffect(() => () => { controller.current?.abort(); }, []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => { if (event.key === 'Escape') onClose(); };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const update = (patch: Partial<FormState>) => setForm(value => ({...value, ...patch}));

  const validate = (): boolean => {
    const errors: Record<string, string> = {};
    if (form.materialId === PICK_PLACEHOLDER) errors.materialId = '请选择要定价的物料。';
    if (!form.effectiveDate) errors.effectiveDate = '请填写生效日。';
    const price = Number(form.unitPrice);
    if (!form.unitPrice.trim() || !Number.isFinite(price) || price <= 0) {
      errors.unitPrice = '单价必须大于 0。';
    }
    if (!form.operatorName.trim()) errors.operatorName = '请填写操作人。';
    setFieldErrors(errors);
    return Object.keys(errors).length === 0;
  };

  const submit = () => {
    setNotice(null);
    if (!validate()) return;
    setSubmitting(true);
    const operatorName = form.operatorName.trim();
    const price = Number(form.unitPrice);
    const requestId = newRequestId();
    // 空串是「纯铜基准价」，它不是物料，只给类型不给物料编号。
    const target = form.materialId === ''
      ? {materialType: 'COPPER_RAW' as const}
      : {materialId: form.materialId};
    const done = (message: string) => {
      rememberOperator(operatorName);
      setNotice(message);
      update({unitPrice: '', reason: ''});
      setSubmitting(false);
      load();
      onSaved();
    };
    const fail = (cause: unknown) => {
      setSubmitting(false);
      if (cause instanceof ApiError) {
        // 字段级错误放在 details 里由后端给；这里只需要一句能读的话。
        setError(cause.message);
        return;
      }
      setError('提交失败，请稍后重试。');
    };

    api.createMaterialPrice({
      ...target,
      effectiveDate: form.effectiveDate,
      unitPriceYuanPerTon: price,
      reason: form.reason.trim() || undefined,
    }, {requestId, operatorName})
      .then(result => done(
        `已登记 ${result.data.materialName ?? result.data.materialTypeLabel} `
        + `${result.data.effectiveDate} 起 ${money(result.data.unitPriceYuanPerTon)} 元/吨。`
        + '库存页的估值列按新价重算；已核算的成本不受影响——材料价只用于估值，不参与核算。'))
      .catch(fail);
  };

  const current = data?.currentPrices ?? [];
  // 基准价不是物料，不进「物料」下拉的物料分组，单独放在最后一项。
  const materialTargets = current.filter(price => price.materialId != null);

  return (
    <div className="en-drawer-mask" onClick={onClose} role="presentation">
      <aside className="en-drawer" onClick={event => event.stopPropagation()}
             role="dialog" aria-label="物料单价">
        <header className="en-drawer-head">
          <div>
            <h3>物料单价</h3>
            <p className="en-detail-basis">
              {asOfDate ? `按 ${asOfDate} 取值` : '按数据日期取值'}
              <span> · 价格按生效日生效，改价新增一条，旧价留档</span>
            </p>
          </div>
          <button type="button" className="en-drawer-close" onClick={onClose} aria-label="关闭">×</button>
        </header>

        <div className="en-drawer-body">
          {error && <p className="en-error">{error}</p>}

          <section className="en-price-current">
            <h4>当日采用的价</h4>
            <table className="en-table en-table-compact">
              <thead>
                <tr><th>物料</th><th>单价</th><th>生效日</th><th>来源</th></tr>
              </thead>
              <tbody>
                {current.map(price => (
                  <tr key={price.materialId ?? 'raw'}>
                    <td>
                      {price.materialId == null
                        ? RAW_LABEL
                        : materialLabel(price.materialName, price.specification)}
                    </td>
                    <td className="en-mono">
                      {price.unitPriceYuanPerTon != null
                        ? <>{unitCost(price.unitPriceYuanPerTon)}<span className="en-unit">元/吨</span></>
                        : <span className="en-missing">尚未维护</span>}
                    </td>
                    <td className="en-mono">{price.effectiveDate ?? '—'}</td>
                    <td>
                      {price.unitPriceYuanPerTon == null
                        ? <span className="en-muted">—</span>
                        : price.inherited
                          ? <span className="en-scope-chip">借用{price.sourceMaterialTypeLabel ?? '铜原材料'}价</span>
                          : <span className="en-badge en-badge-complete">单独维护</span>}
                    </td>
                  </tr>
                ))}
                {loading && current.length === 0 && (
                  <tr><td className="en-empty" colSpan={4}>读取中…</td></tr>
                )}
              </tbody>
            </table>
            <p className="en-hint">
              库里的铜原料只有铜板一件；铜原材料是「估值基准」，只用来回答「这些铜还原成纯铜值多少」，
              它不出现在库存表里，也不占库存数量。各物料自己的价算「按物料价估值」，基准价算「按铜价估值」，
              两者之差是加工增值。价格按物料维护——同一类型的不同规格是两件物料，各有各的价，不会互相套用。
              没单独定价的物料会借用基准价，并在来源列标出。
            </p>
          </section>

          <section className="en-price-form">
            <h4>登记新价</h4>
            <div className="en-price-grid">

                  <label className="en-field">
                    <span>物料</span>
                    <select value={form.materialId}
                            onChange={event => update({materialId: event.target.value})}>
                      <option value={PICK_PLACEHOLDER}>请选择物料</option>
                      {materialTargets.map(price => (
                        <option key={price.materialId!} value={price.materialId!}>
                          {materialLabel(price.materialName, price.specification)}
                        </option>
                      ))}
                      <option value="">{RAW_LABEL}</option>
                    </select>
                    {fieldErrors.materialId && <em className="en-field-error">{fieldErrors.materialId}</em>}
                  </label>
                  <label className="en-field">
                    <span>生效日</span>
                    <input type="date" value={form.effectiveDate}
                           onChange={event => update({effectiveDate: event.target.value})} />
                    {fieldErrors.effectiveDate && <em className="en-field-error">{fieldErrors.effectiveDate}</em>}
                  </label>

              <label className="en-field">
                <span>单价（元/吨）</span>
                <input type="number" min="0" step="0.01" value={form.unitPrice}
                       onChange={event => update({unitPrice: event.target.value})} />
                {fieldErrors.unitPrice && <em className="en-field-error">{fieldErrors.unitPrice}</em>}
              </label>
              <label className="en-field">
                <span>操作人</span>
                <input value={form.operatorName} placeholder="填写操作人姓名"
                       onChange={event => update({operatorName: event.target.value})} />
                {fieldErrors.operatorName && <em className="en-field-error">{fieldErrors.operatorName}</em>}
              </label>
              <label className="en-field en-price-reason">
                <span>备注</span>
                <input value={form.reason} placeholder="例如：12 月首周采购价"
                       onChange={event => update({reason: event.target.value})} />
                {fieldErrors.reason && <em className="en-field-error">{fieldErrors.reason}</em>}
              </label>
            </div>
            <div className="en-price-actions">
              <button type="button" className="button button-small" onClick={submit} disabled={submitting}>
                {submitting ? '提交中…' : '登记'}
              </button>
              {notice && <span className="en-price-notice">{notice}</span>}
            </div>
          </section>

          <section>
            <h4>价格历史</h4>
            <div className="en-table-wrap">
              <table className="en-table en-table-compact">
                <thead>
                  <tr><th>生效日</th><th>物料</th><th>单价</th><th>状态</th><th>操作人</th><th>说明</th></tr>
                </thead>
                <tbody>
                  {loading && !data && <tr><td className="en-empty" colSpan={6}>读取中…</td></tr>}
                  {data && data.items.length === 0 && (
                    <tr><td className="en-empty" colSpan={6}>还没有维护过物料单价。</td></tr>
                  )}
                  {data?.items.map(item => (
                    <tr key={item.priceId} className={item.current ? undefined : 'en-row-gap'}>
                      <td className="en-mono">{item.effectiveDate}</td>
                      <td>
                        {item.materialId == null
                          ? RAW_LABEL
                          : materialLabel(item.materialName, item.specification)}
                      </td>
                      <td className="en-mono">{money(item.unitPriceYuanPerTon)}</td>
                      <td>
                        {item.current
                          ? <span className="en-badge en-badge-current">当前有效</span>
                          : <span className="en-muted">已失效</span>}
                      </td>
                      <td>{item.operatorName}</td>
                      <td className="en-price-reason-cell" title={item.reason ?? ''}>{item.reason || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        </div>
      </aside>
    </div>
  );
}
