import { useCallback, useEffect, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { CostRecalcReceipt, CostRunDetail, CostRunListItem, CostRunSummary } from '../../lib/api';
import {
  RUN_STATUS_LABELS, labelOf, missingText, money,
} from './costingFormat';
import './costing.css';
import './energy.css';

/**
 * 「核算运行」区：S2-K05 受控补算 + S2-K06 运行查询 + S2-K10 历次列表。
 *
 * <p>2026-12-09 起挂在「能源价格」页底部的「核算记录」折叠区里，不再单占视图：
 * 调价是账变旧的起因，改完价想追「这一版是谁算的」就在同一页往下翻。
 * 重算入口仍统一在页首账龄条——这一区默认不显示重算表单，只负责看记录。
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

export function CostingRunsPanel({preset, onPresetUsed, showForm = false, showCurrent = true}: {
  preset?: RecalcPreset | null;
  /** 预设被表单取走后通知上层清掉，避免切走再切回又填一遍、导致重复提交。 */
  onPresetUsed?: () => void;
  /** 是否显示重算表单。默认不显示：入口统一在页首账龄条，这里只负责看记录。 */
  showForm?: boolean;
  /** 是否显示「当前成本」大卡。挂进折叠区时关掉，列表第一行已经标着「当前」。 */
  showCurrent?: boolean;
} = {}) {
  const [current, setCurrent] = useState<CostRunSummary | null>(null);
  const [currentReady, setCurrentReady] = useState(false);
  // 当前批次的结果只在上面那张卡里出现一次，所以详情提到这里取，不再由下方重复拉一遍。
  const [currentDetail, setCurrentDetail] = useState<CostRunDetail | null>(null);
  // 快照只存物料编号，界面上「物料 #9002」没人认得出是哪批货，所以要拿一次物料名来对照。

  const loadCurrent = useCallback(() => {
    api.costingStocks({pageSize: 1})
      .then(result => setCurrent(result.data.costRun))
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
      {/* 「当前成本」卡只在没有外层折叠标题时才出。挂到「核算记录」折叠区后，
          第 9 次的结果紧跟在表格第一行（标着「当前」），再单独摆一张大卡是同一件事说两遍。 */}
      {showCurrent && (
        <CurrentRunCard current={current} ready={currentReady} detail={currentDetail} />
      )}

      {/* 重算表单只在有人从别处带上预设区间时才出现（如价格页的历史区间提示）。
          平时这一区只负责看记录：重算入口统一在页首账龄条，且只在账真的过期时出现，
          这里再摆一个常驻的「重算成本」会让它退化成例行操作。 */}
      {(preset || showForm) && (
        <RecalcForm onDone={() => { loadCurrent(); setCurrentDetail(null); }}
                    preset={preset} onPresetUsed={onPresetUsed} />
      )}

      <RunLookup current={current} currentReady={currentReady} onChanged={loadCurrent}
                 showCurrent={showCurrent} />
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
          订单盈亏和库存价值里的金额都来自核算，所以现在还只显示数量。
          点下方「重算成本」生成第一次结果。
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
        {/* 完整性只在徽标上说一次。原来下面还有一格「缺失项」，没有缺失时只显示「无」，
            白占三分之一宽度；有缺失时又和徽标说同一件事。 */}
        <span className={`en-state en-state-${complete ? 'ok' : 'warn'}`}
              title={detail && detail.missingItems.length > 0
                ? detail.missingItems.map(item => missingText(item.code, item.message)).join('；')
                : undefined}>
          {complete ? '已算全' : labelOf(RUN_STATUS_LABELS, current.status)}
        </span>
      </div>

      {/* 主位给「算到什么时候」：这是判断「账新不新」的唯一依据。批次号已在标签里。 */}
      <p className="en-summary-amount en-summary-date">
        {current.completedAt ? current.completedAt.replace('T', ' ').slice(0, 16) : '—'}
      </p>

      {/* 只留两个数。完整性交给右上徽标——它是唯一说「这两个数可不可信」的地方，
          不再单占一格。 */}
      <dl className="en-run-outcome">
        <div>
          {/* 「期末库存价值」这个名字像在考人：它是 SUM(入库 − 领用)，是账面成本余额，
              不是数量 × 单价估出来的价值。库存价值页那两列才叫估值，两者可能不同。 */}
          <dt title="这次核算写入的库存成本流水合计（入库记正、领用记负）。不是按单价估的价值">库存成本余额</dt>
          <dd className="en-mono">{money(result?.costDeltaYuan ?? null)}</dd>
        </div>
        <div>
          <dt title="这次核算写入订单的成本金额合计">订单成本合计</dt>
          <dd className="en-mono">{money(result?.orderAmountYuan ?? null)}</dd>
        </div>
      </dl>

      <p className="en-summary-line">
        {complete
          ? ''
          : '存在缺失项，金额仅含已归集部分。'}
      </p>

      {detail && detail.missingItems.length > 0 && <GapList items={detail.missingItems} />}

      <p className="en-summary-byline"
         title={[detail?.operatorName, detail?.reason].filter(Boolean).join(' · ') || undefined}>
        {current.completedAt ? `完成于 ${when(current.completedAt)}` : ''}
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

    // 页面只开放时间范围；物料与订单级的收窄留给接口（排查用），不在这里露出内部编号。
    const scope = {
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
        <h3>重算</h3>
        <p>按当前数据重算成本并生成新的核算记录，日期留空即全量重算。</p>
      </header>

      <div className="en-run-fields">
        <label className="en-field">
          <span>开始日期</span>
          <input type="date" value={from} onChange={event => { setFrom(event.target.value); touch(); }} />
        </label>
        <label className="en-field">
          <span>结束日期</span>
          <input type="date" value={to} onChange={event => { setTo(event.target.value); touch(); }} />
        </label>
        <label className="en-field en-field-wide">
          <span>重算原因<span className="en-req">*</span></span>
          <input value={reason} placeholder="例如：补录 11-18 铜板投料金额"
                 onChange={event => { setReason(event.target.value); touch(); }} />
        </label>
        <label className="en-field">
          <span>经办人<span className="en-req">*</span></span>
          <input value={operator} placeholder="姓名或工号"
                 onChange={event => { setOperator(event.target.value); touch(); }} />
        </label>
      </div>

      {/* 「只重算部分物料或订单」已删（2026-12-03）：它要填 1,2 / 9303 这种内部编号，
          业务员不知道 9002 是铜丝，和整页的语言体系也不一致（别处都是中文名与下拉）。
          排查个别物料仍可调接口（requestedScope），页面不开口子。 */}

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
                重算成本
              </button>
              <span className="en-hint">
                不会改动原始记录。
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

function RunLookup({current, currentReady, onChanged, showCurrent}: {
  current: CostRunSummary | null; currentReady: boolean; onChanged: () => void;
  /** 关掉时只给历次列表：外层折叠标题已承担标题作用，编号输入框也没什么要查的。 */
  showCurrent: boolean;
}) {
  const [runIdInput, setRunIdInput] = useState('');
  // 历次列表（S2-K10）：不需要先知道编号才能看。原先这一块只给一个编号输入框，
  // 等于要求用户先记住「第 31 次」这种内部序号，等于没有入口。
  const [runs, setRuns] = useState<CostRunListItem[] | null>(null);
  const [inUseRunId, setInUseRunId] = useState<string | null>(null);
  const [runsError, setRunsError] = useState('');

  const loadRuns = useCallback(() => {
    api.costingRuns(20)
      .then(result => {
        setRuns(result.data.items);
        setInUseRunId(result.data.inUseRunId ?? null);
        setRunsError('');
      })
      .catch(cause => setRunsError(cause instanceof Error ? cause.message : '读取核算记录失败。'));
  }, []);

  useEffect(() => { loadRuns(); }, [loadRuns, current?.costRunId, onChanged]);
  const [detail, setDetail] = useState<CostRunDetail | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const open = useCallback(async (rawId: string) => {
    const target = rawId.trim();
    if (!target) { setError('请输入核算编号。'); return; }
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
        <p>每次重算生成一条记录，按编号可查任一次的结果。</p>
      </header>

      {showCurrent && (
      <div className="en-toolbar">
        <label className="en-field">
          <span>核算编号</span>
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
            查看第 {current.costRunId} 次
          </button>
        )}
        {currentReady && !current?.costRunId && (
          <span className="en-hint">还没有核算记录。完成一次重算后即可查询。</span>
        )}
      </div>
      )}

      {error && <p className="en-error" role="alert">{error}</p>}

      {runsError && <p className="en-error" role="alert">{runsError}</p>}
      {runs && runs.length > 0 && runs[0]?.emptyRun && inUseRunId != null && (
        <p className="en-hint">
          最近一次重算（#{runs[0].costRunId}）的范围里没有成本，未产出结果；
          当前账仍用 #{inUseRunId}。
        </p>
      )}
      {runs && runs.length > 0 && (
        <div className="en-table-wrap">
          <table className="en-table en-table-compact">
            <thead>
              <tr>
                <th>版本</th>
                <th>发起时间</th>
                <th>状态</th>
                <th>重算原因</th>
                <th>经办人</th>
                <th className="en-col-money">成本合计</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {runs.map(run => (
                <tr key={run.costRunId} className={run.status === 'FAILED' ? 'en-row-gap' : undefined}>
                  <td className="en-mono">
                    #{run.costRunId}
                    {/* 「当前」只标当前账实际用的那一版；空跑（一行没写）不可能是它。 */}
                    {run.costRunId === inUseRunId && <span className="en-scope-detail">当前</span>}
                    {run.emptyRun && <span className="en-scope-detail">空运行</span>}
                  </td>
                  <td className="en-mono">{run.requestedAt.slice(5, 16).replace('T', ' ')}</td>
                  <td><span className={`en-badge ${statusBadge(run.status)}`}>
                    {labelOf(RUN_STATUS_LABELS, run.status)}</span></td>
                  <td className="en-run-reason" title={run.reason ?? ''}>{run.reason || '—'}</td>
                  <td>{run.operatorName}</td>
                  <td className="en-mono en-col-money">
                    {run.emptyRun
                      ? <span className="en-muted" title="这次重算的范围里没有任何成本，一行台账都没写">未算出成本</span>
                      : run.costDeltaYuan != null ? money(run.costDeltaYuan) : <span className="en-muted">—</span>}
                  </td>
                  <td>
                    <button type="button" className="en-link"
                            onClick={() => void open(String(run.costRunId))}>明细</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {runs && runs.length === 0 && (
        <p className="en-hint">还没有核算记录。完成一次重算后，这里会按时间倒序显示历次结果。</p>
      )}

      {detail && <RunDetailCard run={detail} onOpen={id => void open(id)} />}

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
function RunDetailCard({run, onOpen}: {
  run: CostRunDetail; onOpen: (id: string) => void;
}) {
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
          <dt title="这次核算写入的库存成本流水合计（入库记正、领用记负）">库存成本余额</dt>
          <dd className="en-mono">{money(run.result.costDeltaYuan)}</dd>
        </div>
        <div>
          <dt title="这次核算写入订单的成本金额合计">订单成本合计</dt>
          <dd className="en-mono">{money(run.result.orderAmountYuan)}</dd>
        </div>
      </dl>

      {run.missingItems.length > 0 && <GapList items={run.missingItems} />}
      {/* 「技术细节（数据来源与逐物料结果）」已删（2026-12-03）：源数据计数与规则版本是
          接口层的事，逐物料期末结果与库存价值页重复。真要追，接口与那边都查得到。 */}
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
function statusBadge(status: string): string {
  if (status === 'COMPLETED') return 'en-badge-complete';
  if (status === 'INCOMPLETE') return 'en-badge-partial';
  if (status === 'FAILED') return 'en-badge-missing';
  return '';
}

function when(value: string | null): string {
  if (!value) return '—';
  return value.replace('T', ' ').slice(0, 19);
}
