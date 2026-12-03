import { useCallback, useEffect, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { CostRecalcReceipt, CostRunDetail, CostRunSummary } from '../../lib/api';
import {
  RUN_STATUS_LABELS, labelOf, missingText, money, ton,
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
  // 当前批次的结果只在上面那张卡里出现一次，所以详情提到这里取，不再由下方重复拉一遍。
  const [currentDetail, setCurrentDetail] = useState<CostRunDetail | null>(null);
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

  const currentId = current?.costRunId ?? null;
  useEffect(() => {
    if (!currentId) { setCurrentDetail(null); return; }
    let alive = true;
    api.costingRun(currentId)
      .then(result => { if (alive) setCurrentDetail(result.data); })
      .catch(() => { if (alive) setCurrentDetail(null); });
    return () => { alive = false; };
  }, [currentId]);

  return (
    <div className="en-cost en-runs">
      {/* 三块各自只回答一个问题，不重复：
          当前成本（现在账上是哪次算的、算出多少、缺不缺）→ 重算成本（要做就做）→ 历次核算（翻旧账）。
          原来「当前成本」和下方「第 31 次核算」各出一次同样的数，是同一件事说两遍。 */}
      <CurrentRunCard current={current} ready={currentReady} detail={currentDetail} />

      <RecalcForm onDone={() => { loadCurrent(); setCurrentDetail(null); }}
                  preset={preset} onPresetUsed={onPresetUsed} />

      <RunLookup current={current} currentReady={currentReady} materialNames={materialNames} />
    </div>
  );
}

// ------------------------------------------------------------------ 当前成本

/**
 * 「当前成本」结论卡：这一页最重要的一块，回答「现在账上的成本是什么样」。
 *
 * <p>四件事，一行一件：算到什么时候 · 算出多少 · 全不全 · 缺什么。
 * 原来批次号、经办人、原因、期末价值、订单合计分在页首卡与下方详情两处，
 * 同一批数出现两次；现在只在卡片里出现一次，下方「历次核算」只负责翻旧账。</p>
 */
function CurrentRunCard({current, ready, detail}: {
  current: CostRunSummary | null; ready: boolean; detail: CostRunDetail | null;
}) {
  if (!ready) return <p className="en-hint">读取当前成本…</p>;

  if (!current || current.costRunId == null) {
    return (
      <section className="en-summary">
        <p className="en-summary-label">当前成本</p>
        <p className="en-summary-amount en-summary-amount-na">尚未核算</p>
        <p className="en-summary-line">
          订单盈亏与库存价值里的金额都取自核算结果，因此现在只显示数量、不显示金额。
          点下方「开始重算」即可生成第一次结果。
        </p>
      </section>
    );
  }

  const complete = current.status === 'COMPLETED';
  const result = detail?.result;
  return (
    <section className="en-summary">
      <div className="en-summary-head">
        <p className="en-summary-label">当前成本 · 第 {current.costRunId} 次</p>
        <span className={`en-state en-state-${complete ? 'ok' : 'warn'}`}>
          {complete ? '已算全' : labelOf(RUN_STATUS_LABELS, current.status)}
        </span>
      </div>

      {/* 主位给「算到什么时候」：这是判断「账新不新」的唯一依据。批次号已在标签里。 */}
      <p className="en-summary-amount en-summary-date">
        {current.completedAt ? current.completedAt.replace('T', ' ').slice(0, 16) : '—'}
      </p>

      {/* 两个结论数并排，与「缺失项」同居一行：只报价值不说全不全，等于给一个不可信的精确。 */}
      <dl className="en-run-outcome">
        <div>
          <dt>期末库存价值</dt>
          <dd className="en-mono">{money(result?.costDeltaYuan ?? null)}</dd>
        </div>
        <div>
          <dt>订单成本合计</dt>
          <dd className="en-mono">{money(result?.orderAmountYuan ?? null)}</dd>
        </div>
        <div>
          <dt>缺失项</dt>
          <dd>
            {!result ? '—'
              : result.missingRows > 0
                ? <span className="en-missing">{result.missingRows} 笔</span>
                : <span className="en-muted">无</span>}
          </dd>
        </div>
      </dl>

      <p className="en-summary-line">
        {complete
          ? '订单盈亏与库存价值里的金额都来自这次核算。数据补齐或价格改动后，需在这里重算才会更新。'
          : '这次核算有缺失项，金额只覆盖已能归集的部分；补齐后可重算。'}
      </p>

      {detail && detail.missingItems.length > 0 && <GapList items={detail.missingItems} />}

      <p className="en-summary-byline">
        {current.completedAt ? `完成于 ${when(current.completedAt)}` : ''}
        {detail?.operatorName ? ` · ${detail.operatorName}` : ''}
        {detail?.reason ? ` · ${detail.reason}` : ''}
      </p>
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

  // 首屏不再自动打开当前批次：它已经在页首「当前成本」卡里完整呈现过一遍。
  // 这里只在用户主动查编号时才出结果，避免同一批数在一屏里出现两次。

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
      {!detail && !error && currentReady && current?.costRunId && (
        <p className="en-hint">
          输入记录号可查看任一次的范围与结果；最近一次（第 {current.costRunId} 次）见页首。
        </p>
      )}
    </section>
  );
}

/**
 * 一次核算的结果卡。
 *
 * <p>只留三样东西：这一次覆盖了什么、算出多少、缺不缺。原来还有「读取的源数据」四个计数、
 * 逐物料期末表、物料与订单编号清单——十六个数字摊在一屏上，业务员看不出哪个是该看的。
 * 那些属于审计口径，收进「技术细节」，需要的人一层点开。</p>
 */
function RunDetailCard({run, materialNames, onOpen}: {
  run: CostRunDetail; materialNames: Record<string, string>; onOpen: (id: string) => void;
}) {
  const snapshot = run.inputSnapshot;
  const scope = run.affectedScope;
  const rangeText = scope.from || scope.to
    ? `${scope.from ?? '最早'} 至 ${scope.to ?? '最新'}`
    : '全部历史';

  return (
    <article className="en-run-card">
      <header className="en-run-card-head">
        <div>
          <h3>
            第 {run.costRunId} 次核算
            <span className={`en-badge ${statusBadge(run.status)}`}>{labelOf(RUN_STATUS_LABELS, run.status)}</span>
          </h3>
          <p className="en-cost-runline">
            <span className="en-mono">{when(run.completedAt)}</span>
            <span>{run.operatorName}</span>
            {run.reason && <span>{run.reason}</span>}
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

      {/* 一句范围、两个结论数。范围和结果本来就是「这次算的什么、算出多少」，
          分四段列反而要读者自己拼。 */}
      <p className="en-run-scope">
        范围：{rangeText} · {scope.materialIds.length === 0 ? '全部物料' : `${scope.materialIds.length} 种物料`}
        {scope.orderIds.length > 0 && ` · ${scope.orderIds.length} 张订单`}
      </p>

      <dl className="en-run-outcome">
        <div>
          <dt>期末库存价值</dt>
          <dd className="en-mono">{money(run.result.costDeltaYuan)}</dd>
        </div>
        <div>
          <dt>订单成本合计</dt>
          <dd className="en-mono">{money(run.result.orderAmountYuan)}</dd>
        </div>
        <div>
          <dt>缺失项</dt>
          <dd>
            {run.result.missingRows > 0
              ? <span className="en-missing">{run.result.missingRows} 笔</span>
              : <span className="en-muted">无</span>}
          </dd>
        </div>
      </dl>

      {run.missingItems.length > 0 && <GapList items={run.missingItems} />}

      {/* 以下属审计口径：真要有争议时能追到每一笔，但日常不用看。 */}
      <details className="en-run-tech">
        <summary>技术细节（数据来源与逐物料结果）</summary>

        <h4 className="en-run-subtitle">读取的源数据</h4>
        <dl className="en-run-grid">
          <div><dt>库存出入库</dt><dd className="en-mono">{countText(snapshot.movementCount)}</dd></div>
          <div><dt>产出记录</dt><dd className="en-mono">{countText(snapshot.outputCount)}</dd></div>
          <div><dt>投料记录</dt><dd className="en-mono">{countText(snapshot.plateInputCount)}</dd></div>
          <div><dt>铜杆交接</dt><dd className="en-mono">{countText(snapshot.handoverCount)}</dd></div>
          <div><dt>规则版本</dt><dd className="en-mono">{run.ruleVersion}</dd></div>
        </dl>

        <h4 className="en-run-subtitle">各物料期末结果</h4>
        <div className="en-table-wrap">
          <table className="en-table en-table-compact">
            <thead>
              <tr>
                <th>物料</th>
                <th className="en-col-money">期末数量（吨）</th>
                <th className="en-col-money">已归集价值</th>
                <th>是否完整</th>
              </tr>
            </thead>
            <tbody>
              {snapshot.materials.length === 0 && (
                <tr><td className="en-empty" colSpan={4}>本次核算未读取到物料。</td></tr>
              )}
              {snapshot.materials.map(item => (
                <tr key={item.materialId} className={item.complete ? undefined : 'en-row-gap'}>
                  <td>{materialNames[item.materialId] ?? `物料 #${item.materialId}`}</td>
                  <td className="en-mono en-col-money">{ton(item.endQuantityTon)}</td>
                  <td className="en-mono en-col-money">{snapshotMoney(item)}</td>
                  <td>
                    {item.complete
                      ? <span className="en-badge en-badge-complete">完整</span>
                      : (
                        <span className="en-badge en-badge-partial" title={item.missingItems.map(c => missingText(c)).join('；')}>
                          有 {item.missingItems.length} 项缺失
                        </span>
                      )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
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

function countText(value: number | null): string {
  return value == null ? '—' : `${value} 条`;
}

function when(value: string | null): string {
  if (!value) return '—';
  return value.replace('T', ' ').slice(0, 19);
}
