import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { MaterialPriceItem, MaterialPricePage } from '../../lib/api';
import { money, unitCost } from './costingFormat';
import './costing.css';
import './energy.css';

/**
 * 物料单价的维护抽屉：铜板、铜杆、铜丝，外加一条铜原材料基准价。
 *
 * <p>三个动作对应三件事：看当前用哪个价、登记一条新价、把录错的价更正掉。
 * 没有「删除」——价格是估值的依据，删掉一条，按它估过的数就再也解释不清了。</p>
 *
 * <p>四种价回答两个问题：各物料自己的价用来算「库存总价值」，铜原材料价用来算
 * 「按铜价估值」，两者之差是加工增值。铜板、铜杆、铜丝没单独定价时会借用铜原材料价，
 * 这个借用关系必须在录入前就看见，而不是算完才发现口径不对。</p>
 */

const OPERATOR_STORAGE_KEY = 'en-operator-name';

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
  materialType: string;
  effectiveDate: string;
  unitPrice: string;
  reason: string;
  operatorName: string;
}

/** 正在更正的原价；为空表示当前是「新增」模式。 */
interface Editing {
  priceId: string;
  version: number;
  materialTypeLabel: string;
  effectiveDate: string;
  unitPrice: string;
}

const EMPTY_FORM: FormState = {
  materialType: 'COPPER_PLATE',
  effectiveDate: '',
  unitPrice: '',
  reason: '',
  operatorName: '',
};

export function MaterialPriceDrawer({asOfDate, onClose, onSaved}: {
  asOfDate: string | null; onClose: () => void; onSaved: () => void;
}) {
  const [data, setData] = useState<MaterialPricePage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [form, setForm] = useState<FormState>({...EMPTY_FORM, operatorName: rememberedOperator()});
  const [editing, setEditing] = useState<Editing | null>(null);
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

  const startCorrect = (item: MaterialPriceItem) => {
    setEditing({
      priceId: item.priceId,
      version: item.version,
      materialTypeLabel: item.materialTypeLabel,
      effectiveDate: item.effectiveDate,
      unitPrice: String(Number(item.unitPriceYuanPerTon)),
    });
    setFieldErrors({});
    setNotice(null);
    setForm(value => ({...value, reason: '', operatorName: value.operatorName || rememberedOperator()}));
  };

  const cancelCorrect = () => { setEditing(null); setFieldErrors({}); setNotice(null); };

  const validate = (): boolean => {
    const errors: Record<string, string> = {};
    if (!editing && !form.materialType) errors.materialType = '请选择物料类型。';
    if (!editing && !form.effectiveDate) errors.effectiveDate = '请填写生效日。';
    if (editing && !form.reason.trim()) errors.reason = '更正必须填写原因。';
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
    const done = (message: string) => {
      rememberOperator(operatorName);
      setNotice(message);
      setEditing(null);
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

    if (editing) {
      api.correctMaterialPrice(editing.priceId, {unitPriceYuanPerTon: price},
        {requestId, operatorName, expectedVersion: editing.version, reason: form.reason.trim()})
        .then(result => done(`已更正为 ${money(result.data.unitPriceYuanPerTon)} 元/吨，原价保留在历史里。`))
        .catch(fail);
      return;
    }

    api.createMaterialPrice({
      materialType: form.materialType,
      effectiveDate: form.effectiveDate,
      unitPriceYuanPerTon: price,
      reason: form.reason.trim() || undefined,
    }, {requestId, operatorName})
      .then(result => done(`已登记 ${result.data.materialTypeLabel} ${result.data.effectiveDate} 起 `
        + `${money(result.data.unitPriceYuanPerTon)} 元/吨。`))
      .catch(fail);
  };

  const current = data?.currentPrices ?? [];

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
                  <tr key={price.materialType}>
                    <td>{price.materialTypeLabel}</td>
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
              各物料自己的价用来算「库存总价值」；铜原材料价是纯铜基准，用来算「按铜价估值」，
              两者之差是加工增值。没单独定价的物料会借用铜原材料价，并在来源列标出。
            </p>
          </section>

          <section className="en-price-form">
            <h4>{editing ? `更正「${editing.materialTypeLabel}」的价` : '登记新价'}</h4>
            {editing && (
              <p className="en-notice">
                原价 {editing.effectiveDate} 起 {money(editing.unitPrice)} 元/吨 将保留在历史里并退出当前有效，
                由新价承接后续估值。
              </p>
            )}
            <div className="en-price-grid">
              {!editing && (
                <>
                  <label className="en-field">
                    <span>物料</span>
                    <select value={form.materialType}
                            onChange={event => update({materialType: event.target.value})}>
                      <option value="COPPER_PLATE">铜板</option>
                      <option value="COPPER_ROD">铜杆</option>
                      <option value="FINISHED_WIRE">铜丝</option>
                      <option value="COPPER_RAW">铜原材料（纯铜基准）</option>
                    </select>
                    {fieldErrors.materialType && <em className="en-field-error">{fieldErrors.materialType}</em>}
                  </label>
                  <label className="en-field">
                    <span>生效日</span>
                    <input type="date" value={form.effectiveDate}
                           onChange={event => update({effectiveDate: event.target.value})} />
                    {fieldErrors.effectiveDate && <em className="en-field-error">{fieldErrors.effectiveDate}</em>}
                  </label>
                </>
              )}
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
                <span>{editing ? '更正原因（必填）' : '备注'}</span>
                <input value={form.reason} placeholder={editing ? '例如：按合同价更正' : '例如：12 月首周采购价'}
                       onChange={event => update({reason: event.target.value})} />
                {fieldErrors.reason && <em className="en-field-error">{fieldErrors.reason}</em>}
              </label>
            </div>
            <div className="en-price-actions">
              <button type="button" className="button button-small" onClick={submit} disabled={submitting}>
                {submitting ? '提交中…' : editing ? '确认更正' : '登记'}
              </button>
              {editing && (
                <button type="button" className="en-link" onClick={cancelCorrect}>取消更正</button>
              )}
              {notice && <span className="en-price-notice">{notice}</span>}
            </div>
          </section>

          <section>
            <h4>价格历史</h4>
            <div className="en-table-wrap">
              <table className="en-table en-table-compact">
                <thead>
                  <tr><th>生效日</th><th>物料</th><th>单价</th><th>状态</th><th>操作人</th><th>说明</th><th>操作</th></tr>
                </thead>
                <tbody>
                  {loading && !data && <tr><td className="en-empty" colSpan={7}>读取中…</td></tr>}
                  {data && data.items.length === 0 && (
                    <tr><td className="en-empty" colSpan={7}>还没有维护过物料单价。</td></tr>
                  )}
                  {data?.items.map(item => (
                    <tr key={item.priceId} className={item.current ? undefined : 'en-row-gap'}>
                      <td className="en-mono">{item.effectiveDate}</td>
                      <td>{item.materialTypeLabel}</td>
                      <td className="en-mono">{money(item.unitPriceYuanPerTon)}</td>
                      <td>
                        {item.current
                          ? <span className="en-badge en-badge-current">当前有效</span>
                          : <span className="en-muted">已更正</span>}
                      </td>
                      <td>{item.operatorName}</td>
                      <td className="en-price-reason-cell" title={item.reason ?? ''}>{item.reason || '—'}</td>
                      <td>
                        {item.current
                          ? <button type="button" className="en-link" onClick={() => startCorrect(item)}>更正</button>
                          : <span className="en-muted">—</span>}
                      </td>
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
