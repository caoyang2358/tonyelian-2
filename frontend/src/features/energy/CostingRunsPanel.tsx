import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { CostRecalcReceipt, CostRunDetail, CostRunSummary } from '../../lib/api';
import {
  RUN_STATUS_LABELS, TRIGGER_TYPE_LABELS, labelOf, missingText, money, ton,
} from './costingFormat';
import './costing.css';
import './energy.css';

/**
 * 「核算运行」视图：S2-K05 受控补算 + S2-K06 运行查询。
 *
 * <p>页面上的说明只讲用户能感知的事：点一次出结果、失败不留半成品、留下一条可查的记录。
 * 同步执行、没有发布指针、来源修订号未落地这些实现细节留在注释里，不印在界面上——
 * 用户既无法据此操作，也读不懂。</p>
 */

/** 从价格页带过来的待补算区间。人仍需点确认，这里只填好范围与原因。 */
export interface RecalcPreset {
  from: string;
  to: string | null;
  reason: string;
}

export function CostingRunsPanel({preset, onPresetUsed}: {
  preset?: RecalcPreset | null;
  /** 预设被表单取走后通知上层清掉，避免切走再切回又填一遍、导致重复提交。 */
  onPresetUsed?: () => void;
} = {}) {
  const [current, setCurrent] = useState<CostRunSummary | null>(null);
  const [currentReady, setCurrentReady] = useState(false);
  // 快照只存物料编号，界面上「物料 #9002」没人认得出是哪批货，所以要拿一次物料名来对照。
  const [materialNames, setMaterialNames] = useState<Record<string, string>>({});

  const loadCurrent = useCallback(() => {
    // 顺带取物料清单：只多一次请求，换来运行详情里能显示名称而不是内部编号。
    api.costingStocks({pageSize: 50})
      .then(result => {
        setCurrent(result.data.costRun);
        const names: Record<string, string> = {};
        result.data.items.forEach(item => { names[item.materialId] = item.materialName; });
        setMaterialNames(names);
      })
      .catch(() => setCurrent(null))
      .finally(() => setCurrentReady(true));
  }, []);

  useEffect(() => { loadCurrent(); }, [loadCurrent]);

  return (
    <div className="en-cost en-runs">
      {/* 顺序回答三件事：现在的成本是哪次算的 → 要不要重算 → 以前算过几次。
          原来开头是一段 60 字的流程说明，读完还不知道「当前成本可不可信」；
          现在第一屏就是结论。 */}
      <CurrentRunCard current={current} ready={currentReady} />

      <RecalcForm onDone={() => loadCurrent()} preset={preset} onPresetUsed={onPresetUsed} />

      <RunLookup current={current} currentReady={currentReady} materialNames={materialNames} />
    </div>
  );
}

// ------------------------------------------------------------------ 当前成本

/**
 * 「当前成本」结论卡。
 *
 * <p>这一页最先要回答的是「现在账上的成本是哪次算的、可不可信」，而不是「怎么点重算」。
 * 原来页首是一段 60 字流程说明，读完仍不知道当前结果的状态，所以改成一张结论卡。</p>
 */
function CurrentRunCard({current, ready}: {current: CostRunSummary | null; ready: boolean}) {
  // 摘要里只有批次、状态、完成时间；经办人与原因要从运行详情取一次。
  // 与其在卡上留两个「—」，不如多请求一次把它们填实——这两项是判断「这次重算该不该信」的依据。
  const [detail, setDetail] = useState<CostRunDetail | null>(null);
  const id = current?.costRunId ?? null;
  useEffect(() => {
    if (!id) { setDetail(null); return; }
    let alive = true;
    api.costingRun(id)
      .then(result => { if (alive) setDetail(result.data); })
      .catch(() => { if (alive) setDetail(null); });
    return () => { alive = false; };
  }, [id]);

  if (!ready) return <p className="en-hint">读取当前成本…</p>;

  if (!current || current.costRunId == null) {
    return (
      <section className="en-summary">
        <p className="en-summary-label">当前成本</p>
        <p className="en-summary-amount en-summary-amount-na">尚未核算</p>
        <p className="en-summary-line">
          订单一栏的「估算毛利」与库存页的账面金额都取自核算结果，因此现在只显示数量、不显示金额。
          在下方点「开始重算」即可生成第一次结果。
        </p>
      </section>
    );
  }

  const complete = current.status === 'COMPLETED';
  return (
    <section className="en-summary">
      <div className="en-summary-head">
        <p className="en-summary-label">当前成本</p>
        <span className={`en-state en-state-${complete ? 'ok' : 'warn'}`}>
          {complete ? '已算全' : labelOf(RUN_STATUS_LABELS, current.status)}
        </span>
      </div>
      {/* 主位给「这次算到什么时候」而不是批次号：批次号是审计编号，放大当标题读起来
          像在强调一个没有业务含义的序号。时间才是「数据新不新」的判断依据，批次跟在旁边。 */}
      <p className="en-summary-amount en-summary-date">
        {current.completedAt ? current.completedAt.replace('T', ' ').slice(0, 16) : '—'}
      </p>
      <p className="en-summary-line">
        {complete
          ? '订单盈亏与库存价值里的金额都来自这次核算。数据补齐或价格改动后，需在这里重算才会更新。'
          : '这次核算有缺失项，金额只覆盖已能归集的部分；补齐后可重算。'}
      </p>
      <dl className="en-summary-facts">
        <div>
          <dt>核算批次</dt>
          <dd>第 {current.costRunId} 次</dd>
        </div>
        <div>
          <dt>经办人</dt>
          <dd>{detail?.operatorName ?? '—'}</dd>
        </div>
        <div className="en-fact-wide">
          <dt>重算原因</dt>
          <dd>{detail?.reason ?? '—'}</dd>
        </div>
      </dl>
    </section>
  );
}

// ------------------------------------------------------------------ 补算

function RecalcForm({onDone, preset, onPresetUsed}: {
  onDone: () => void; preset?: RecalcPreset | null; onPresetUsed?: () => void;
}) {
  // 从价格页过来时带好受影响区间：范围已经算出来了，不该让人再自己回想。
  const [from, setFrom] = useState(preset?.from ?? '');
  const [to, setTo] = useState(preset?.to ?? '');
  const [reason, setReason] = useState(preset?.reason ?? '');
  // 预设只消费一次：初始值已取走，通知上层清空，切回来不会再填一遍。
  useEffect(() => {
    if (preset) onPresetUsed?.();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
  const [operator, setOperator] = useState('');
  const [materialIds, setMaterialIds] = useState('');
  const [orderIds, setOrderIds] = useState('');
  const [armed, setArmed] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [receipt, setReceipt] = useState<CostRecalcReceipt | null>(null);

  // 改任何一个输入都要退出「待确认」：确认的是那一次的具体范围，不是这个按钮。
  const touch = () => { setArmed(false); setError(null); };

  const submit = async () => {
    const operatorName = operator.trim();
    const why = reason.trim();
    if (!operatorName) { setError('请填写经办人，重算须可追溯至操作人。'); return; }
    if (!why) { setError('请填写重算原因，以便事后追溯。'); return; }
    if (from && to && from > to) { setError('开始日期不能晚于结束日期。'); return; }

    const materials = splitIds(materialIds);
    const orders = splitIds(orderIds);
    const scope = {
      ...(materials.length ? {materialIds: materials} : {}),
      ...(orders.length ? {orderIds: orders} : {}),
      ...(from ? {from} : {}),
      ...(to ? {to} : {}),
    };

    setSubmitting(true);
    setError(null);
    try {
      const result = await api.costingRecalculate({
        // 幂等键：同一请求重试不会产生第二个运行。与生产模块那个同名工具等价，
        // 但不跨模块引用，避免能源视图依赖生产客户端。
        requestId: crypto.randomUUID(),
        operatorName,
        reason: why,
        // 范围必须放 requestedScope：顶层传 from/to 后端不读，会静默算全区间。
        ...(Object.keys(scope).length ? {requestedScope: scope} : {}),
      });
      setReceipt(result.data);
      setArmed(false);
      onDone();
    } catch (cause) {
      setError(cause instanceof ApiError ? cause.message : '重算未完成，请稍后重试。');
      setArmed(false);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section className="en-run-form">
      <header className="en-run-form-head">
        <h3>重算成本</h3>
        <p>日期留空即重算全部。范围由系统按数据来源自动追溯，这里只能缩小，不能指定金额。</p>
      </header>

      <div className="en-run-fields">
        <label className="en-field">
          <span>开始日期（可空）</span>
          <input type="date" value={from} onChange={event => { setFrom(event.target.value); touch(); }} />
        </label>
        <label className="en-field">
          <span>结束日期（可空）</span>
          <input type="date" value={to} onChange={event => { setTo(event.target.value); touch(); }} />
        </label>
        <label className="en-field en-field-wide">
          <span>原因（必填，会记进这次记录）</span>
          <input value={reason} placeholder="例如：补录 11-18 铜板投料金额"
                 onChange={event => { setReason(event.target.value); touch(); }} />
        </label>
        <label className="en-field">
          <span>经办人（必填）</span>
          <input value={operator} placeholder="姓名或工号"
                 onChange={event => { setOperator(event.target.value); touch(); }} />
        </label>
      </div>

      <details className="en-run-advanced">
        <summary>只重算指定物料或订单（可选）</summary>
        <div className="en-run-fields">
          <label className="en-field">
            <span>物料编号，逗号分隔</span>
            <input value={materialIds} placeholder="例如 1,2"
                   onChange={event => { setMaterialIds(event.target.value); touch(); }} />
          </label>
          <label className="en-field">
            <span>订单编号，逗号分隔</span>
            <input value={orderIds} placeholder="留空表示全部订单"
                   onChange={event => { setOrderIds(event.target.value); touch(); }} />
          </label>
        </div>
        <p className="en-hint">填的是系统内部编号，只有排查个别物料时才需要。</p>
      </details>

      {error && <p className="en-error" role="alert">{error}</p>}

      <div className="en-run-actions">
        {armed
          ? (
            <>
              <button type="button" className="button button-small en-run-confirm"
                      onClick={submit} disabled={submitting}>
                {submitting ? '重算中…' : '确认重算'}
              </button>
              <button type="button" className="button button-small" onClick={() => setArmed(false)}
                      disabled={submitting}>
                取消
              </button>
              <span className="en-hint">上一次的记录与结果会保留，不会被覆盖。</span>
            </>
          )
          : (
            <>
              <button type="button" className="button button-small button-primary"
                      onClick={() => { setError(null); setArmed(true); }} disabled={submitting}>
                开始重算
              </button>
              <span className="en-hint">
                只重算成本与分摊，不会新增投料、产出或领用记录。
              </span>
            </>
          )}
      </div>

      {receipt && <RecalcReceiptCard receipt={receipt} onDismiss={() => setReceipt(null)} />}
    </section>
  );
}

function RecalcReceiptCard({receipt, onDismiss}: {receipt: CostRecalcReceipt; onDismiss: () => void}) {
  return (
    <div className="en-run-receipt" role="status">
      <header>
        <span className={`en-badge ${statusBadge(receipt.status)}`}>{labelOf(RUN_STATUS_LABELS, receipt.status)}</span>
        <strong>已生成核算记录 #{receipt.costRunId}</strong>
        {receipt.previousCostRunId && <span className="en-muted">上一次 #{receipt.previousCostRunId}</span>}
        <button type="button" className="en-link" onClick={onDismiss}>收起</button>
      </header>
      <dl className="en-run-grid">
        <div><dt>库存成本记录</dt><dd className="en-mono">{receipt.ledgerRows} 条</dd></div>
        <div><dt>订单成本明细</dt><dd className="en-mono">{receipt.orderItemRows} 条</dd></div>
        <div><dt>能源分摊记录</dt><dd className="en-mono">{receipt.energyAllocationRows} 条</dd></div>
        <div>
          <dt>上游数据版本校验</dt>
          <dd>
            {receipt.sourceRevisionChecked === false
              ? <span className="en-missing">未做（上游没有版本号）</span>
              : <span className="en-muted">本次未要求</span>}
          </dd>
        </div>
      </dl>
      <p className="en-hint">{receipt.note}</p>
      {receipt.missingItems.length > 0 && <GapList items={receipt.missingItems} />}
    </div>
  );
}

// ------------------------------------------------------------------ 查询

function RunLookup({current, currentReady, materialNames}: {
  current: CostRunSummary | null; currentReady: boolean; materialNames: Record<string, string>;
}) {
  const [runIdInput, setRunIdInput] = useState('');
  const [detail, setDetail] = useState<CostRunDetail | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const autoLoaded = useRef<string | null>(null);

  const open = useCallback(async (rawId: string) => {
    const target = rawId.trim();
    if (!target) { setError('请输入核算记录号。'); return; }
    setLoading(true);
    setError(null);
    try {
      const result = await api.costingRun(target);
      setDetail(result.data);
      setRunIdInput(target);
    } catch (cause) {
      setDetail(null);
      setError(cause instanceof ApiError ? cause.message : '读取核算运行失败，请稍后重试。');
    } finally {
      setLoading(false);
    }
  }, []);

  // 首屏直接展示当前运行：K06 的用途就是「现在的成本是哪个版本算的」。
  useEffect(() => {
    const id = current?.costRunId;
    if (!id || autoLoaded.current === id) return;
    autoLoaded.current = id;
    void open(id);
  }, [current, open]);

  return (
    <section className="en-run-lookup">
      <header className="en-run-form-head">
        <h3>历次核算</h3>
        <p>每次重算都会留下一条记录。可按编号查任一次的范围与结果。</p>
      </header>

      <div className="en-toolbar">
        <label className="en-field">
          <span>核算记录号</span>
          <input value={runIdInput} placeholder="例如 29"
                 onChange={event => { setRunIdInput(event.target.value); setError(null); }}
                 onKeyDown={event => { if (event.key === 'Enter') void open(runIdInput); }} />
        </label>
        <button type="button" className="button button-small" onClick={() => void open(runIdInput)}
                disabled={loading}>
          {loading ? '查询中…' : '查询'}
        </button>
        {current?.costRunId && (
          <button type="button" className="button button-small en-run-current"
                  onClick={() => void open(String(current.costRunId))}
                  disabled={loading || detail?.costRunId === current.costRunId}>
            回到最近一次 #{current.costRunId}
          </button>
        )}
        {currentReady && !current?.costRunId && (
          <span className="en-hint">还没有核算记录。完成一次重算后即可查询。</span>
        )}
      </div>

      {error && <p className="en-error" role="alert">{error}</p>}
      {detail && <RunDetailCard run={detail} materialNames={materialNames} onOpen={id => void open(id)} />}
      {!detail && !error && (
        <p className="en-notice">没有可显示的结果。先在上方重算一次，或输入记录号查询。</p>
      )}
    </section>
  );
}

function RunDetailCard({run, materialNames, onOpen}: {
  run: CostRunDetail; materialNames: Record<string, string>; onOpen: (id: string) => void;
}) {
  const snapshot = run.inputSnapshot;
  return (
    <article className="en-run-card">
      <header className="en-run-card-head">
        <div>
          <h3>核算记录 #{run.costRunId}</h3>
          <p className="en-cost-runline">
            <span className={`en-badge ${statusBadge(run.status)}`}>{labelOf(RUN_STATUS_LABELS, run.status)}</span>
            <span>{labelOf(TRIGGER_TYPE_LABELS, run.triggerType)}</span>
            {/* 后端 retryable 的语义是「补齐后可再算」，本版没有重试按钮，别让人去找。 */}
            {run.retryable && (
              <span className="en-badge en-badge-partial" title="补齐缺失项后重算即可">
                补齐后可重算
              </span>
            )}
          </p>
        </div>
        <div className="en-run-links">
          {run.previousCostRunId && (
            <button type="button" className="en-link"
                    onClick={() => onOpen(String(run.previousCostRunId))}>
              上一次 #{run.previousCostRunId}
            </button>
          )}
          {run.nextCostRunId && (
            <button type="button" className="en-link"
                    onClick={() => onOpen(String(run.nextCostRunId))}>
              下一次 #{run.nextCostRunId}
            </button>
          )}
        </div>
      </header>

      <dl className="en-run-grid">
        <div><dt>提交时间</dt><dd className="en-mono">{when(run.requestedAt)}</dd></div>
        <div><dt>开始时间</dt><dd className="en-mono">{when(run.startedAt)}</dd></div>
        <div><dt>完成时间</dt><dd className="en-mono">{when(run.completedAt)}</dd></div>
        <div><dt>经办人</dt><dd>{run.operatorName}</dd></div>
        <div className="en-run-grid-wide"><dt>重算原因</dt><dd>{run.reason ?? '—'}</dd></div>
      </dl>

      <h4 className="en-run-subtitle">核算范围</h4>
      <dl className="en-run-grid">
        <div><dt>物料</dt><dd className="en-mono">{nameList(run.affectedScope.materialIds, materialNames)}</dd></div>
        <div><dt>订单</dt><dd className="en-mono">{orderList(run.affectedScope.orderIds)}</dd></div>
        <div>
          <dt>日期范围</dt>
          <dd className="en-mono">
            {run.affectedScope.from || run.affectedScope.to
              ? `${run.affectedScope.from ?? '最早'} 至 ${run.affectedScope.to ?? '最新'}`
              : '全部'}
          </dd>
        </div>
      </dl>

      <h4 className="en-run-subtitle">核算结果</h4>
      <dl className="en-run-grid">
        <div><dt>库存成本记录</dt><dd className="en-mono">{run.result.ledgerRows} 条</dd></div>
        <div><dt>订单成本明细</dt><dd className="en-mono">{run.result.orderItemRows} 条</dd></div>
        <div><dt>期末库存价值</dt><dd className="en-mono">{money(run.result.costDeltaYuan)}</dd></div>
        <div><dt>订单成本合计</dt><dd className="en-mono">{money(run.result.orderAmountYuan)}</dd></div>
        <div><dt>涉及物料</dt><dd className="en-mono">{run.result.materialCount} 种</dd></div>
        <div>
          <dt>缺失项</dt>
          <dd>{run.result.missingRows > 0
            ? <span className="en-missing">{run.result.missingRows} 笔成本记录存在缺失</span>
            : <span className="en-muted">无</span>}</dd>
        </div>
      </dl>

      {run.missingItems.length > 0 && <GapList items={run.missingItems} />}

      <h4 className="en-run-subtitle">读取的源数据</h4>
      <dl className="en-run-grid">
        <div><dt>库存出入库</dt><dd className="en-mono">{countText(snapshot.movementCount)}</dd></div>
        <div><dt>产出记录</dt><dd className="en-mono">{countText(snapshot.outputCount)}</dd></div>
        <div><dt>投料记录</dt><dd className="en-mono">{countText(snapshot.plateInputCount)}</dd></div>
        <div><dt>铜杆交接</dt><dd className="en-mono">{countText(snapshot.handoverCount)}</dd></div>
      </dl>

      <p className="en-hint">以下为各物料核算后的期末数量与价值。名称取自当前物料主数据，数量与金额为当时核算结果。</p>

      <div className="en-table-wrap">
        <table className="en-table en-table-compact">
          <thead>
            <tr>
              <th>物料</th>
              <th>期末数量</th>
              <th>已归集价值</th>
              <th>是否完整</th>
              <th>缺失项</th>
            </tr>
          </thead>
          <tbody>
            {snapshot.materials.length === 0 && (
              <tr><td className="en-empty" colSpan={5}>本次核算未读取到物料。</td></tr>
            )}
            {snapshot.materials.map(item => (
              <tr key={item.materialId} className={item.complete ? undefined : 'en-row-gap'}>
                <td>
                  {materialNames[item.materialId] ?? `物料 #${item.materialId}`}
                  <span className="en-scope-detail">编号 {item.materialId}</span>
                </td>
                <td className="en-mono">{ton(item.endQuantityTon)}<span className="en-unit">吨</span></td>
                <td className="en-mono">{snapshotMoney(item)}</td>
                <td>
                  {item.complete
                    ? <span className="en-badge en-badge-complete">完整</span>
                    : <span className="en-badge en-badge-partial">存在缺失</span>}
                </td>
                <td>
                  {item.missingItems.length === 0
                    ? <span className="en-muted">—</span>
                    : (
                      <ul className="en-gap-list en-cost-missing">
                        {item.missingItems.map(code => (
                          <li key={code}>
                            <span title={code}>{missingText(code)}</span>
                          </li>
                        ))}
                      </ul>
                    )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </article>
  );
}

// ------------------------------------------------------------------ 小件

function GapList({items}: {items: {code: string; message: string}[]}) {
  return (
    <ul className="en-gap-list en-cost-missing en-run-gaps">
      {items.map((item, index) => (
        <li key={`${item.code}-${index}`}>
          <span title={item.code}>{missingText(item.code, item.message)}</span>
        </li>
      ))}
    </ul>
  );
}

/**
 * 快照里的「已知价值」。
 *
 * <p>不完整、且已知部分恰好是 0 时显示「—」：期初只有数量没有金额的物料，
 * `knownValue` 就是 0，可那个 0 的意思是「还不知道」，写成 ¥0.00 等于说这批铜板不值钱。
 * 只有「完整且确实是 0」（比如用光了的库存）才显示 ¥0.00。</p>
 */
function snapshotMoney(item: {knownValueYuan: string | null; complete: boolean}) {
  if (item.knownValueYuan == null) return <span className="en-muted">—</span>;
  if (!item.complete && Number(item.knownValueYuan) === 0) {
    return <span className="en-missing" title="有数量但没有成本依据，补齐前不给 0">—</span>;
  }
  return <>{money(item.knownValueYuan)}</>;
}

function statusBadge(status: string): string {
  if (status === 'COMPLETED') return 'en-badge-complete';
  if (status === 'INCOMPLETE') return 'en-badge-partial';
  if (status === 'FAILED') return 'en-badge-missing';
  return '';
}

/** 日期字符串是 YYYY-MM-DD，可以直接按字典序切分；同时接受逗号、中文逗号与空白。 */
function splitIds(text: string): string[] {
  return text.split(/[,，\s]+/).map(item => item.trim()).filter(Boolean);
}

/** 物料优先显示名称：光给编号，看的人还得去别的页面查这是哪批货。 */
function nameList(ids: string[], names: Record<string, string>): string {
  if (ids.length === 0) return '全部';
  return ids.map(value => names[value] ?? `物料 #${value}`).join('、');
}

function orderList(ids: string[]): string {
  return ids.length === 0 ? '全部订单' : ids.map(value => `订单 #${value}`).join('、');
}

function countText(value: number | null): string {
  return value == null ? '—' : `${value} 条`;
}

function when(value: string | null): string {
  if (!value) return '—';
  return value.replace('T', ' ').slice(0, 19);
}
