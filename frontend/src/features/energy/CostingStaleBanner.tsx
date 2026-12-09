import { useCallback, useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError, api } from '../../lib/api';
import type { CostStaleness, CostStalenessChange } from '../../lib/api';
import './energy.css';

/**
 * 账龄提示条（S2-K09）：只在账真的旧了的时候出现，出现即要求重算。
 *
 * <p><b>为什么账新时整条不渲染</b>：会议第 3 条的调整要求是「当出现需要重算的操作时，进行重算」。
 * 账是新的，就说明没有人做过会改变成本的操作，此时在页首摆一个「重新核算」只会让人以为
 * 随时都该点一下。真需要重算的几种操作——改能源价、录产出、交付、调价、订单归属——都被这条
 * 条子接住，而且只在这一处出现，不需要人去别的模块找入口。</p>
 *
 * <p><b>为什么放在页面级而不是某一次保存的弹窗里</b>：让人知道「账旧了」的时机不是「改的那一刻」，
 * 而是「任何时候回头看账」。保存时弹窗依赖当时有人盯着屏幕，用户点掉、刷新、换个人登录，
 * 这件事就消失了。这里改成每次打开页面问一次后端，判据（录入时刻 vs 核算完成时刻）在库里，
 * 谁来看都一样——「改完价忘了更新成本」正是被这一点挡住的。</p>
 *
 * <p>为什么材料价单独讲：它长得最像「改价该重算」，实际改了账一分不动（材料价不进成本流水，
 * 只乘库存价值页的估值列）。若不区分，重算完提示仍在，会被当成「重算没生效」。
 * 所以这里明确说一句「不影响已核算的成本」，把这个问题当场答掉。</p>
 */

/** 不同类事实的计数单位：流水按条、调价按次。 */
const UNIT: Record<string, string> = {
  STOCK_MOVEMENT: '条',
  METER_READING: '条',
  ENERGY_PRICE: '次',
  FINISHED_ALLOCATION: '条',
  MATERIAL_PRICE: '条',
};

/** `2026-12-08T16:47:41.256+08:00` → `12-08 16:47`；只到分钟，秒对判断账龄没有意义。 */
function momentOf(value: string | null): string {
  if (!value) return '';
  return value.slice(5, 16).replace('T', ' ');
}

function describe(change: CostStalenessChange): string {
  const unit = UNIT[change.kind] ?? '条';
  const tail = change.latestAt ? `，最晚 ${momentOf(change.latestAt)}` : '';
  return `${change.label} ${change.count} ${unit}${tail}`;
}

/**
 * 把接口报错翻成「缺了什么」。
 *
 * <p>后端校验失败只给一句「请求参数校验未通过」，字段明细在 `data.fields` 里；
 * 原样抛出来用户只能干瞪眼——这次就是 requestId 没传，界面上却像是经办人填错了。</p>
 */
function explain(cause: unknown): string {
  if (cause instanceof ApiError) {
    const fields = cause.fields ?? {};
    const detail = Object.entries(fields)
      .map(([key, value]) => `${FIELD_LABELS[key] ?? key}${value ? `：${value}` : ''}`)
      .join('；');
    return detail || cause.message;
  }
  return cause instanceof Error ? cause.message : '重算未完成，请稍后重试。';
}

/** 后端字段名 → 界面叫法；只列这个表单会碰到的。 */
const FIELD_LABELS: Record<string, string> = {
  requestId: '请求编号',
  operatorName: '经办人',
  reason: '重算原因',
  requestedScope: '重算范围',
};

export function CostingStaleBanner({reload}: {reload?: () => void} = {}) {
  const [data, setData] = useState<CostStaleness | null>(null);
  const [ready, setReady] = useState(false);
  const [open, setOpen] = useState(false);
  const [operator, setOperator] = useState('');
  const [why, setWhy] = useState('');
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [done, setDone] = useState<string | null>(null);

  const load = useCallback((signal?: AbortSignal) => {
    api.costingStaleness(signal)
      .then(result => setData(result.data))
      // 读不到账龄不该挡住整页：库存、订单、价目本身都还能看。
      .catch(() => { if (!signal?.aborted) setData(null); })
      .finally(() => { if (!signal?.aborted) setReady(true); });
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal);
    return () => controller.abort();
  }, [load]);

  /** 提示起来之后的原因已经写清楚，重算表单只让人补「经办人」和「为什么现在算」。 */
  const suggestedReason = data?.changes.length
    ? `账龄提示：${data.changes.map(describe).join('、')}，计入最新一次核算`
    : '';

  /** 本次重算的请求编号：点开表单时生成一次，重试沿用，避免同一动作被算两遍。 */
  const [requestId, setRequestId] = useState('');

  const openForm = () => {
    setOpen(true);
    setWhy(suggestedReason);
    setError('');
    setDone(null);
    setRequestId(crypto.randomUUID());
  };

  const recalc = async (event: FormEvent) => {
    event.preventDefault();
    if (!operator.trim()) { setError('请填写经办人，重算须可追溯至操作人。'); return; }
    if (!why.trim()) { setError('请填写重算原因，以便事后追溯。'); return; }
    setSubmitting(true);
    setError('');
    try {
      // requestId 必填：后端用它做幂等。缺了会被判「请求参数校验未通过」，
      // 而提示只显示这条笼统的话，看不出缺的是哪一项——所以在这里生成，
      // 且一次点击只生成一个，重试时沿用同一个，避免连点算出两批账。
      const result = await api.costingRecalculate({
        requestId,
        operatorName: operator.trim(),
        reason: why.trim(),
      });
      const receipt = result.data;
      setDone(receipt.status === 'COMPLETED'
        ? `已重算，核算运行 #${receipt.costRunId} 已是最新。`
        : `核算运行 #${receipt.costRunId} 已登记，仍有成本依据待补齐。`);
      setOpen(false);
      setWhy('');
      load();
      // 重算改了成本台账、分摊与订单计费项：读它们的页签必须重新取数，
      // 否则页首说「已是最新」、下面的表还是旧金额。
      reload?.();
    } catch (cause) {
      setError(explain(cause));
    } finally {
      setSubmitting(false);
    }
  };

  if (!ready) return null;
  if (!data) return null;

  if (done) {
    return (
      <div className="en-notice en-stale-done" role="status">
        <span>{done}</span>
        <button type="button" className="en-link" onClick={() => setDone(null)}>知道了</button>
      </div>
    );
  }

  // 账是新的，但确实改过材料价：这不是「待办」，而是一次澄清，说明为什么不用重算。
  if (!data.stale) {
    if (data.ignored.length === 0) return null;
    // 主语已经是「材料单价」，逐项只报条数和时刻，不再重复一遍物料名。
    const changed = data.ignored.map(change => {
      const unit = UNIT[change.kind] ?? '条';
      const tail = change.latestAt ? `（最晚 ${momentOf(change.latestAt)}）` : '';
      return `${change.count} ${unit}${tail}`;
    }).join('、');
    return (
      <div className="en-notice en-stale-ignored" role="status">
        <span>
          材料单价改过 {changed}，不影响已核算的成本——材料价不参与核算，
          库存价值页的估值列已按新价重算。
        </span>
      </div>
    );
  }

  return (
    <section className="en-notice en-stale" role="status">
      <div className="en-stale-head">
        <strong>账已过期</strong>
        <span className="en-stale-lede">
          {data.costRunId
            ? `第 ${data.costRunId} 次核算完成于 ${momentOf(data.costRunCompletedAt)}`
            : '还没有完成过核算'}
          {data.changes.length > 0 ? '，之后新录入的事实还没计入：' : '，需要先算一次。'}
        </span>
        {!open && (
          <button type="button" className="button button-small" onClick={openForm}>重新核算</button>
        )}
      </div>

      {data.changes.length > 0 && (
        <ul className="en-stale-list">
          {data.changes.map(change => (
            <li key={change.kind}>{describe(change)}</li>
          ))}
        </ul>
      )}

      {open && (
        <form className="en-stale-form" onSubmit={recalc}>
          <label>
            <span>经办人<span className="en-req">*</span></span>
            <input value={operator} onChange={event => setOperator(event.target.value)}
                   maxLength={100} placeholder="重算须可追溯至操作人" />
          </label>
          <label>
            <span>重算原因<span className="en-req">*</span></span>
            <input value={why} onChange={event => setWhy(event.target.value)}
                   placeholder="为什么现在重算" />
          </label>
          {error && <p className="en-stale-error" role="alert">{error}</p>}
          <div className="en-stale-actions">
            <button type="submit" className="button button-small" disabled={submitting}>
              {submitting ? '重算中…' : '确认重算'}
            </button>
            <button type="button" className="button button-small"
                    disabled={submitting} onClick={() => { setOpen(false); setError(''); }}>
              取消
            </button>
          </div>
        </form>
      )}
    </section>
  );
}
