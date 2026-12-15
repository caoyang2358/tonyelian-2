import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, ENERGY_TYPES, api } from '../../lib/api';
import type {
  EnergyDailyConsumption, EnergyDailyConsumptionPage,
  EnergyQuantity, EnergyTotalsResult, WorkshopOption,
} from '../../lib/api';
import { today as clockToday } from '../../lib/dataClock';
import { COMPLETENESS_LABELS, emptyHint, isExcludedOnly } from './completeness';
import { methodHint, quantityText } from './dayDetailText';
import { money } from './costingFormat';
import { EnergyDayDetail } from './EnergyDayDetail';
import { dateRangeText, groupMissingItems, pendingRecordDate, recordsTargetOf } from './missingGroups';
import type { EnergyPriceTarget } from './EnergyStatisticsPage';
import './energy.css';

/**
 * 「总量统计」视图：S2-E01 四项总量 + S2-E02 日来源明细。
 *
 * <p>统计范围精确到整点，起止各由「日期 + 整点小时」两个控件组成
 * （{@code 11-01 00:00} 至 {@code 11-21 00:00}）。同一份采集换个粒度看不该变成另一个页签——
 * 并排放两个视图，最容易被当成两笔用量去相加。</p>
 *
 * <p>区间<b>右开</b>：结束时刻不计入。1 号 0 点到 2 号 0 点正好是一整天 24 小时，
 * 20 天就是 480 小时。这与明细行「08:00–18:00 = 10 小时」的写法一致；同一个数
 * 一处含尾、一处不含尾，看的人迟早要问「到底算没算」。页面上始终写出「共 N 小时」，
 * 并注明结束时刻不含，用户不必自己数。</p>
 *
 * <p>界面只有一条硬规则：不完整就说不完整。PARTIAL 显示「已知 ×× 数据未齐」，
 * 完整值留空；MISSING 显示「暂无有效计量」，绝不用 0 占位——把缺测显示成零，
 * 后面算出来的能耗成本和实际能差一个数量级。</p>
 */

/**
 * 质量码是接口枚举，原值固定为 `GOOD/PARTIAL/BAD/NO_DATA`，筛选时按原值传参。
 * 界面按中文展示，与同屏的完整性、能源种类保持一致；遇到未登记的新值原样回退，不吞掉信息。
 *
 * 正常/异常两个词前面加「数据」，是因为同一行左边就有「数据完整性」：
 * 单写「正常」，容易被读成「完整性正常」，而它说的是读数本身可不可信。
 */
const QUALITY_LABELS: Record<string, string> = {
  GOOD: '数据正常',
  PARTIAL: '部分有效',
  BAD: '数据异常',
  NO_DATA: '暂无数据',
};

const QUALITY_OPTIONS: {code: string; label: string}[] =
  Object.entries(QUALITY_LABELS).map(([code, label]) => ({code, label}));

// 用量只占一列。完整时这一格就是用量；只采到一部分时给不出完整值，
// 就在同一格里用一行小字标出「已确认到多少」——不另开一列摆一个常年重复的数字。
// 「缺失项」列已删：完整行全是「—」，缺什么点日期进当日结算单看（那里有去向入口）。
const DAILY_COLUMN_COUNT = 9;

const PAGE_SIZE = 20;

/**
 * 整点小时选项，00:00–23:00。
 *
 * <p>不用 {@code datetime-local}：那个控件的日历弹层选完日期后不会自己收起，
 * 还得点别处才消失，而且允许敲出 08:30 这种值，到后端被拒。精度只到整点，
 * 就把它拆成「日期 + 整点」两个控件，选完即生效、即收起，非法值根本产生不了。</p>
 */
const HOUR_OPTIONS = Array.from({length: 24}, (_, index) => `${`${index}`.padStart(2, '0')}:00`);

/** 车间一的产出是铜杆、车间二是铜丝，规格要求分别标明，不能笼统叫「合格产量」。 */
function outputLabel(workshopName: string | null): string {
  if (!workshopName) return '合格产量';
  if (workshopName.includes('杆')) return '合格铜杆';
  if (workshopName.includes('丝')) return '合格铜丝';
  return '合格产量';
}

/** `2026-11-20T23:00` → `2026-11-20 23:00`，与输入框的写法保持一致。 */
function momentText(value: string | null | undefined): string {
  if (!value) return '—';
  return value.slice(0, 16).replace('T', ' ');
}

/** 某一天实际统计的时段：整天写「全天」，否则写 `08:00–18:00`（右开，到点即止）。 */
function windowText(item: EnergyDailyConsumption): string {
  const start = item.windowStart ? item.windowStart.slice(11, 16) : '';
  const endRaw = item.windowEnd ? item.windowEnd.slice(11, 16) : '';
  if (!start || !endRaw) return '—';
  if (start === '00:00' && endRaw === '00:00') return '全天';
  return `${start}–${endRaw === '00:00' ? '24:00' : endRaw}`;
}

function shiftDays(date: string, days: number): string {
  const base = new Date(`${date}T00:00:00`);
  base.setDate(base.getDate() + days);
  const month = `${base.getMonth() + 1}`.padStart(2, '0');
  const day = `${base.getDate()}`.padStart(2, '0');
  return `${base.getFullYear()}-${month}-${day}`;
}

/** 把服务端给的「数据当前时刻」拆成日期与整点。截到整点：抄表与统计都以整点为刻度。 */
function momentOf(iso: string): { day: string; hour: string } {
  return { day: iso.slice(0, 10), hour: `${iso.slice(11, 13)}:00` };
}

export function EnergyTotalsPanel({onOpenRecords, initialDetail, onConsumeInitialDetail, onOpenOrder, onOpenPrice}: {
  /** 抽屉里「查看/确认当日记录」的落地动作，由页面层接到「生产记录」。 */
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
  /** 从订单盈亏的「能源分摊」跳过来时要直接打开的车间与日期。 */
  initialDetail?: {workshopId: string; actualDate: string} | null;
  onConsumeInitialDetail?: () => void;
  /** 抽屉里点订单号时跳到订单盈亏并打开那一单。 */
  onOpenOrder?: (orderId: string) => void;
  /** 缺单价的卡片上点「去能源价格补单价」时，带着能源、车间与日期跳到价格页。 */
  onOpenPrice?: (target: EnergyPriceTarget) => void;
} = {}) {
  // 首屏还不知道数据的「现在」是哪天，先按浏览器时钟摆一个初值，拿到总量后立刻校正。
  const today = clockToday();
  // 规格要求默认当天；区间由用户自己放宽，时间精确到整点。
  // 日期与整点分开存，是为了让「选完就生效」这件事发生在两个原生控件各自关闭之后，
  // 不必等一个 datetime-local 弹层被点走。
  // 区间右开：今天一整天 = 今天 00:00 → 明天 00:00，结束时刻本身不计入。
  const [fromDate, setFromDate] = useState(today);
  const [fromHour, setFromHour] = useState('00:00');
  const [toDate, setToDate] = useState(shiftDays(today, 1));
  const [toHour, setToHour] = useState('00:00');
  const [workshopId, setWorkshopId] = useState('');
  const [energyType, setEnergyType] = useState('');
  const [completeness, setCompleteness] = useState('');
  const [qualityStatus, setQualityStatus] = useState('');
  const [page, setPage] = useState(1);

  const [totals, setTotals] = useState<EnergyTotalsResult | null>(null);
  const [daily, setDaily] = useState<EnergyDailyConsumptionPage | null>(null);
  const [loadingTotals, setLoadingTotals] = useState(true);
  const [loadingDaily, setLoadingDaily] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [workshops, setWorkshops] = useState<WorkshopOption[]>([]);
  // 点某一天进详情：分摊天然是「一个车间的一天」，所以只存这一对。
  const [detail, setDetail] = useState<{workshopId: string; actualDate: string} | null>(
    initialDetail ?? null);

  const totalsController = useRef<AbortController | null>(null);
  const dailyController = useRef<AbortController | null>(null);

  /**
   * 「今天」以服务端的数据当前时刻为准，不读浏览器时钟。
   *
   * <p>演示环境把数据的现在放在会议那天，浏览器时钟可能还停在几天前。若按浏览器时钟算「今日」，
   * 等于拿一个数据里早已成为历史的日期去问，得到「今天整天已完成」——用户一看就知道是假的。</p>
   */
  const dataMoment = totals ? momentOf(totals.dataNow) : null;
  const dataToday = dataMoment?.day ?? today;
  const dataHour = dataMoment?.hour ?? '00:00';

  // 拿到数据的当前时刻后，把默认区间从「浏览器的今天」挪到「数据的今天」，只挪一次：
  // 用户动过区间就绝不再改，否则手选的范围会被悄悄换掉。
  const rangeTouched = useRef(false);
  const anchoredOn = useRef('');
  useEffect(() => {
    if (!dataMoment || rangeTouched.current) return;
    if (anchoredOn.current === dataMoment.day) return;
    anchoredOn.current = dataMoment.day;
    const endDay = dataMoment.hour === '00:00' ? shiftDays(dataMoment.day, 1) : dataMoment.day;
    setFromDate(dataMoment.day);
    setFromHour('00:00');
    setToDate(endDay);
    setToHour(dataMoment.hour);
  }, [dataMoment?.day, dataMoment?.hour]);

  // 初始目标只消费一次：关闭抽屉后父层状态已清空，重算导致重挂载时不会再自动弹出来。
  useEffect(() => {
    if (initialDetail) onConsumeInitialDetail?.();
  }, []);

  useEffect(() => {
    api.referenceData()
      .then(result => setWorkshops(result.data.workshops.filter(item => item.enabled)))
      .catch(() => setWorkshops([]));
  }, []);

  // 日期与整点都选齐才算一个完整时刻；缺一个就不发请求，不拿半截值去查。
  const from = fromDate && fromHour ? `${fromDate}T${fromHour}` : '';
  const to = toDate && toHour ? `${toDate}T${toHour}` : '';

  // 区间右开：起点与终点相同时是零小时，没有可用读数，直接判为无效输入。
  const rangeInvalid = !from || !to || from >= to;

  const loadTotals = useCallback(() => {
    if (rangeInvalid) return;
    totalsController.current?.abort();
    const current = new AbortController();
    totalsController.current = current;
    setLoadingTotals(true);
    api.energyTotals({from, to, workshopId: workshopId || undefined}, current.signal)
      .then(result => { if (!current.signal.aborted) { setTotals(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取能源总量失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoadingTotals(false); });
  }, [from, to, workshopId, rangeInvalid]);

  const loadDaily = useCallback(() => {
    if (rangeInvalid) return;
    dailyController.current?.abort();
    const current = new AbortController();
    dailyController.current = current;
    setLoadingDaily(true);
    api.energyDailyConsumptions({
      from, to,
      workshopId: workshopId || undefined,
      energyType: energyType || undefined,
      completeness: completeness || undefined,
      qualityStatus: qualityStatus || undefined,
      page,
      pageSize: PAGE_SIZE,
    }, current.signal)
      .then(result => { if (!current.signal.aborted) { setDaily(result.data); setError(null); } })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === 'AbortError') return;
        setError(cause instanceof ApiError ? cause.message : '读取每日用量明细失败，请稍后重试。');
      })
      .finally(() => { if (!current.signal.aborted) setLoadingDaily(false); });
  }, [from, to, workshopId, energyType, completeness, qualityStatus, page, rangeInvalid]);

  useEffect(() => { loadTotals(); }, [loadTotals]);
  useEffect(() => { loadDaily(); }, [loadDaily]);
  useEffect(() => () => { totalsController.current?.abort(); dailyController.current?.abort(); }, []);

  const totalPages = daily ? Math.max(1, Math.ceil(Number(daily.total ?? 0) / PAGE_SIZE)) : 1;
  const summary = daily?.summary;

  /**
   * 快捷区间：起点 00:00、终点是「区间的右端点」。
   *
   * <p>右开区间下，「今日」的终点是明天 0 点而不是今天 23 点——写成 23 点会漏掉 23—24 时。
   * 但今天还没过完时，终点只能是当前整点：抄表没走到的地方就是没有读数，
   * 硬写到明天 0 点会得到一个端点缺失的区间，显示成「暂无数据」。</p>
   */
  const applyRange = (startDay: string, endDayExclusive: string, endHour = '00:00') => {
    rangeTouched.current = true;
    setFromDate(startDay);
    setFromHour('00:00');
    setToDate(endDayExclusive);
    setToHour(endHour);
    setPage(1);
  };

  /** 「截至现在」的区间右端点：数据的现在还没到 24:00 时就用当前整点。 */
  const nowEnd: [string, string] = dataHour === '00:00'
    ? [shiftDays(dataToday, 1), '00:00']
    : [dataToday, dataHour];

  return (
    <div className="en-totals">
      <div className="en-toolbar">
        <div className="en-field en-field-moment">
          <span>开始时间</span>
          <div className="en-moment">
            <input type="date" value={fromDate} max={toDate || undefined} aria-label="开始日期"
                   onChange={event => { rangeTouched.current = true; setFromDate(event.target.value); setPage(1); }} />
            <HourPicker value={fromHour} label="开始小时"
                        onChange={hour => { rangeTouched.current = true; setFromHour(hour); setPage(1); }} />
          </div>
        </div>
        <div className="en-field en-field-moment">
          <span>结束时间</span>
          <div className="en-moment">
            <input type="date" value={toDate} min={fromDate || undefined} aria-label="结束日期"
                   onChange={event => { rangeTouched.current = true; setToDate(event.target.value); setPage(1); }} />
            <HourPicker value={toHour} label="结束小时"
                        onChange={hour => { rangeTouched.current = true; setToHour(hour); setPage(1); }} />
          </div>
        </div>
        <label className="en-field">
          <span>车间</span>
          <select value={workshopId} onChange={event => { setWorkshopId(event.target.value); setPage(1); }}>
            <option value="">全部车间</option>
            {workshops.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
          </select>
        </label>
        <label className="en-field">
          <span>能源类型</span>
          <select value={energyType} onChange={event => { setEnergyType(event.target.value); setPage(1); }}>
            <option value="">全部能源</option>
            {ENERGY_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <label className="en-field">
          <span>读数质量</span>
          <select value={qualityStatus} onChange={event => { setQualityStatus(event.target.value); setPage(1); }}>
            <option value="">全部</option>
            {QUALITY_OPTIONS.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
          </select>
        </label>
        <label className="en-field">
          <span>数据完整性</span>
          <select value={completeness} onChange={event => { setCompleteness(event.target.value); setPage(1); }}>
            <option value="">全部</option>
            <option value="COMPLETE">完整</option>
            <option value="PARTIAL">部分缺失</option>
            <option value="MISSING">{COMPLETENESS_LABELS.MISSING}</option>
          </select>
        </label>
        <button type="button" className="button button-small en-add"
                onClick={() => { loadTotals(); loadDaily(); }}>
          刷新
        </button>
      </div>

      <div className="en-quick-range" role="group" aria-label="快捷时间范围">
        <button type="button" className="button button-small"
                onClick={() => applyRange(dataToday, nowEnd[0], nowEnd[1])}>
          今日
        </button>
        <button type="button" className="button button-small"
                onClick={() => applyRange(shiftDays(dataToday, -6), nowEnd[0], nowEnd[1])}>
          近 7 天
        </button>
        <button type="button" className="button button-small"
                onClick={() => applyRange(`${dataToday.slice(0, 8)}01`, nowEnd[0], nowEnd[1])}>
          本月至今
        </button>
      </div>

      {rangeInvalid && <p className="en-error">结束时间必须晚于开始时间；结束时刻不计入统计。</p>}
      {error && <p className="en-error">{error}</p>}

      <section className="en-total-section">
        <h3 className="en-section-title">
          区间总量
          {totals && (
            <span className="en-section-note">
              {momentText(totals.from)} 至 {momentText(totals.to)}（不含结束时刻，共 {totals.hours} 小时）
            </span>
          )}
        </h3>
        {loadingTotals && !totals && <p className="en-hint">读取中…</p>}
        {totals && totals.workshops.length === 0 && (
          <p className="en-empty">暂无可统计的生产车间。</p>
        )}
        {/* 统计区间里「还没登记产量」的日子：把每条说的第一次日期列出来，点一下直接去那一天。 */}
        {(() => {
          const dates: string[] = [];
          let workshopId = '';
          for (const workshop of totals?.workshops ?? []) {
            for (const item of workshop.qualifiedOutput.missingItems) {
              if (item.code !== 'DAY_RECORDS_UNCONFIRMED' || !item.actualDate) continue;
              if (!dates.includes(item.actualDate)) dates.push(item.actualDate);
              if (!workshopId) workshopId = workshop.workshopId;
            }
          }
          if (dates.length === 0) return null;
          const first = [...dates].sort()[0];
          return (
            <p className="en-hint en-total-hint">
              {dates.length === 1
                ? `${first} 尚未登记产量，暂不计入区间合计；能源用量按已抄到的读数照常计入。`
                : `${dates.length} 天尚未登记产量（${first} 起），暂不计入区间合计；能源用量按已抄到的读数照常计入。`}
              {onOpenRecords && (
                <button type="button" className="en-link"
                        onClick={() => onOpenRecords({workshopId, actualDate: first})}>
                  去生产记录补登
                </button>
              )}
            </p>
          );
        })()}
        {totals?.workshops.map(workshop => (
          <article className="en-total-card" key={workshop.workshopId}>
            <header className="en-total-head">
              <h4>{workshop.workshopName ?? `车间 ${workshop.workshopId}`}</h4>
            </header>
            <div className="en-total-grid">
              <QuantityCard label="用电" energyType="ELECTRICITY" quantity={workshop.electricity}
                            workshopId={workshop.workshopId} today={dataToday}
                            onOpenRecords={onOpenRecords} onOpenPrice={onOpenPrice} />
              <QuantityCard label="用水" energyType="WATER" quantity={workshop.water}
                            workshopId={workshop.workshopId} today={dataToday}
                            onOpenRecords={onOpenRecords} onOpenPrice={onOpenPrice} />
              <QuantityCard label="煤气" energyType="GAS" quantity={workshop.gas}
                            workshopId={workshop.workshopId} today={dataToday}
                            onOpenRecords={onOpenRecords} onOpenPrice={onOpenPrice} />
              <QuantityCard label={outputLabel(workshop.workshopName)} quantity={workshop.qualifiedOutput}
                            showAmount={false} workshopId={workshop.workshopId}
                            today={dataToday} onOpenRecords={onOpenRecords} onOpenPrice={onOpenPrice} />
            </div>
          </article>
        ))}
      </section>

      <section className="en-total-section">
        <h3 className="en-section-title">
          每日用量明细
          {summary && (
            <span className="en-section-note">
              共 {summary.slotTotal} 条：完整 {summary.completeCount}、
              部分缺失 {summary.partialCount}、数据未齐 {summary.missingCount}
            </span>
          )}
        </h3>

        {summary && summary.slotTotal > 0 && <div className="energy-coverage" aria-label="日来源完整性分布">
          {([{name: '完整', count: summary.completeCount, kind: 'complete'},
            {name: '部分已知', count: summary.partialCount, kind: 'partial'},
            {name: '缺测', count: summary.missingCount, kind: 'missing'}]).map(part =>
              part.count > 0 && <span key={part.kind} data-kind={part.kind}
                style={{flexGrow: part.count}} title={part.name + ' ' + part.count + ' 项'}/>)}
        </div>}
        <div className="en-table-wrap">
          <table className="en-table">
            <thead>
              <tr>
                <th>日期</th>
                <th title="该行实际统计的时段；区间首尾不足整天时，这一行的数只覆盖这个时段">统计时段</th>
                <th>车间</th>
                <th>能源</th>
                <th>表计</th>
                <th title="该时段完整的用量。只采到一部分时，这里给不出完整值，下方小字标出已确认到的部分">用量</th>
                <th>数据完整性</th>
                <th title="已采集到的这条读数本身是否可信，来自一期采集的质量码">读数质量</th>
                <th>数据更新时间</th>
              </tr>
            </thead>
            <tbody>
              {loadingDaily && !daily && (
                <tr><td className="en-empty" colSpan={DAILY_COLUMN_COUNT}>读取中…</td></tr>
              )}
              {daily && daily.items.length === 0 && (
                <tr>
                  <td className="en-empty" colSpan={DAILY_COLUMN_COUNT}>
                    {/* 空表最常见的原因不是「真没用量」，而是默认区间落在没有数据的日子上。
                        只说「无记录」，用户不知道是没采、没产，还是查错了日期。 */}
                    该时段无用量记录。若这里本该有用量，请检查上方的起止时间；
                    最近一次有数据的日期可在「生产记录」页查看。
                  </td>
                </tr>
              )}
              {daily?.items.map(item => {
                const key = `${item.actualDate}-${item.workshopId}-${item.energyType}`;
                return (
                  <DailyRow key={key} item={item}
                            onOpen={() => setDetail({workshopId: item.workshopId, actualDate: item.actualDate})} />
                );
              })}
            </tbody>
          </table>
        </div>

        {daily && (
          <div className="en-pager">
            <div>
              <button type="button" className="button button-small" disabled={page <= 1}
                      onClick={() => setPage(value => Math.max(1, value - 1))}>上一页</button>
              <span className="en-pager-index">第 {page} / {totalPages} 页</span>
              <button type="button" className="button button-small" disabled={page >= totalPages}
                      onClick={() => setPage(value => Math.min(totalPages, value + 1))}>下一页</button>
            </div>
            <span className="en-hint">共 {daily.total ?? 0} 条</span>
          </div>
        )}
      </section>

      {detail && (
        <EnergyDayDetail workshopId={detail.workshopId} actualDate={detail.actualDate}
                         onOpenRecords={onOpenRecords}
                         onOpenOrder={onOpenOrder}
                         onClose={() => setDetail(null)} />
      )}
    </div>
  );
}

/**
 * 费用为什么给不出来。「缺单价」和「缺用量」是两种问题，补的地方不一样：
 * 前者去维护价格，后者去查表计，混成一句「无数据」就没人知道该找谁。
 */
function amountBlockReason(quantity: EnergyQuantity): string {
  if (quantity.missingItems.some(item => item.code === 'PRICE_MISSING')) return '费用 — 缺单价';
  if (!quantity.knownValue) return '费用 — 无用量';
  return '费用 — 用量不完整';
}

function QuantityCard({label, energyType, quantity, showAmount = true, workshopId, today, onOpenRecords, onOpenPrice}: {
  label: string;
  /** 缺单价时带去「能源价格」的能源类型；产量卡没有能源，不传。 */
  energyType?: string;
  /** 数据当前日（服务端时钟）；只用来区分「还没过完的今天」与真正待补的日期。 */
  today: string;
  quantity: EnergyQuantity;
  showAmount?: boolean;
  /** 车间 id；产量缺「未登记」时要带着它和日期跳去生产记录。 */
  workshopId: string;
  onOpenRecords?: (target: {workshopId: string; actualDate: string}) => void;
  onOpenPrice?: (target: EnergyPriceTarget) => void;
}) {
  const missing = quantity.missingItems;
  const groups = groupMissingItems(missing);
  const excluded = isExcludedOnly(quantity);
  // 有已知部分就写「已确认多少」，否则才写为什么是空的；两者都没有就不占这一行。
  const hint = quantity.knownValue ? null : emptyHint(quantity);
  // 产量缺的是「生产记录没登记」——这不是系统采不到，是某个车间某天还没录，
  // 所以卡面直接给一个能落到那一天生产记录的入口，而不是让人自己翻页面找。
  const pendingDates = missing
    .filter(recordsTargetOf)
    .map(item => item.actualDate)
    .filter((date): date is string => typeof date === 'string');
  const recordTarget = onOpenRecords ? pendingRecordDate([...new Set(pendingDates)], today) : null;
  // 缺单价的能源：同样给个能落地的入口，带着能源、车间和最早缺价那天去「能源价格」登记。
  // 日期不写在文案里（后端文案只说「该日」），由按钮带上，用户不必自己回去翻是哪一天。
  const priceTarget = !energyType
    ? null
    : missing.find(item => item.code === 'PRICE_MISSING' && typeof item.actualDate === 'string')?.actualDate ?? null;
  return (
    <div className={`en-quantity en-quantity-${quantity.completeness.toLowerCase()}`}>
      <div className="en-quantity-head">
        <span className="en-quantity-label">{label}</span>
        <span className={`en-badge en-badge-${quantity.completeness.toLowerCase()}`}
              title={excluded ? '产量按日核算，所选区间不足一整天，因此不折算' : undefined}>
          {/* 「未计入」三个字单看像出错。产量被排除是按日核算的口径所致，
              直接把原因写在徽标上，与用量卡的「完整」并列时不再像故障。 */}
          {excluded ? '按日核算' : COMPLETENESS_LABELS[quantity.completeness]}
        </span>
      </div>
      <p className="en-quantity-value">
        {/* 接口给的是 6 位小数（表码相减的原始精度），直接印出来一屏全是数字。
            统一截到两位——看的是「用了多少」，不是小数点后第六位。 */}
        {quantityText(quantity.value) ?? '—'}
        <span className="en-unit">{quantity.unit}</span>
      </p>
      {/* 口径不计入就在卡面写完：产量只有日粒度，区间不满一天无法折算，不是缺测。
          原先这里挂一个「为什么没有数」要点开才看到一句原因，问句还像在质问系统；
          原因本来就一句话，摊在卡上比藏在折叠里省一次点击。 */}
      {excluded && (
        <p className="en-quantity-note">区间不足一整天，暂不合计</p>
      )}
      {showAmount && (
        <p className="en-quantity-amount">
          {quantity.amountYuan
            ? money(quantity.amountYuan)
            : quantity.knownAmountYuan
              ? <>{money(quantity.knownAmountYuan)}<span className="en-scope-detail">已知部分</span></>
              : <span className="en-muted">{amountBlockReason(quantity)}</span>}
        </p>
      )}
      {quantity.completeness !== 'COMPLETE' && (quantity.knownValue || hint) && (
        <p className="en-quantity-known">
          {quantity.knownValue
            ? <>已确认 {quantityText(quantity.knownValue)}<span className="en-unit">{quantity.unit}</span>，其余部分未采集到</>
            : hint}
        </p>
      )}
      {recordTarget && (
        <p className="en-quantity-jump">
          <button type="button" className="en-link"
                  onClick={() => onOpenRecords?.({workshopId, actualDate: recordTarget})}>
            {`去生产记录补登（${recordTarget}）`}
          </button>
        </p>
      )}
      {priceTarget && onOpenPrice && (
        <p className="en-quantity-jump">
          <button type="button" className="en-link"
                  onClick={() => onOpenPrice({energyType: energyType!, workshopId, actualDate: priceTarget})}>
            {`去能源价格补单价（${priceTarget}）`}
          </button>
        </p>
      )}
      {/* 口径排除时卡面已经写完原因，且那一格只有这一条缺项，不必再放一个折叠重复一遍。 */}
      {missing.length > 0 && !excluded && (
        <details className="en-gap">
          <summary>{`${missing.length} 项缺失`}</summary>
          <ul className="en-gap-list">
            {groups.slice(0, 8).map((group, index) => {
              const groupTarget = onOpenRecords && recordsTargetOf(group)
                ? pendingRecordDate(group.dates, today) : null;
              return (
                <li key={`${group.code}-${group.dates[0] ?? ''}-${index}`}>
                  <div className="en-gap-head">
                    {group.dates.length > 0 && (
                      <span className="en-gap-date">{dateRangeText(group.dates)}</span>
                    )}
                    {groupTarget && (
                      <button type="button" className="en-link"
                              onClick={() => onOpenRecords?.({workshopId, actualDate: groupTarget})}>
                        {`去补 ${groupTarget}`}
                      </button>
                    )}
                  </div>
                  <span className="en-gap-msg" title={group.code}>{group.message}</span>
                </li>
              );
            })}
          </ul>
          {groups.length > 8 && (
            <p className="en-hint">另有 {groups.length - 8} 类未展开（共 {missing.length} 项）。</p>
          )}
        </details>
      )}
    </div>
  );
}

function DailyRow({item, onOpen}: {
  item: EnergyDailyConsumption;
  onOpen: () => void;
}) {
  const window = windowText(item);
  return (
    <tr>
      <td className="en-mono">
        <button type="button" className="en-link" onClick={onOpen}
                title="查看当天的用量与分摊">
          {item.actualDate}
        </button>
      </td>
      <td className="en-mono">
        {window === '全天'
          ? <span className="en-muted">全天</span>
          : <span title="该行只统计这个时段内的小时用量">{window}</span>}
      </td>
      <td>{item.workshopName ?? `车间 ${item.workshopId}`}</td>
      <td>{item.energyTypeName ?? item.energyType}</td>
      <td>
        {item.meter
          ? <><code>{item.meter.sensorCode}</code><span className="en-scope-detail">{item.meter.sensorName}</span></>
          : <span className="en-missing">未配置表计</span>}
      </td>
      <td className="en-mono" title={methodHint(item.calculationMethod)}>
        {/* 与上方总量卡同一精度：接口给 6 位小数，这里截两位，两处读数才对得上。 */}
        {item.value
          ? <>{quantityText(item.value)}<span className="en-unit">{item.unit}</span></>
          : <>
              <span className="en-muted">—</span>
              {item.knownValue && (
                <span className="en-scope-detail">
                  已确认 {quantityText(item.knownValue)}<span className="en-unit">{item.unit}</span>
                </span>
              )}
            </>}
      </td>
      <td>
        <span className={`en-badge en-badge-${item.completeness.toLowerCase()}`}>
          {COMPLETENESS_LABELS[item.completeness]}
        </span>
      </td>
      <td>{item.qualityStatus
        ? (QUALITY_LABELS[item.qualityStatus] ?? item.qualityStatus)
        : <span className="en-muted">—</span>}</td>
      <td className="en-mono">{item.refreshTime ? item.refreshTime.slice(0, 19).replace('T', ' ') : <span className="en-muted">—</span>}</td>
    </tr>
  );
}

/**
 * 整点选择器。
 *
 * <p>为什么不用原生 {@code <select>}：24 个选项的弹层由系统绘制，位置不归页面管。
 * 筛选栏离页头近时它会向上弹，一路盖住标题与筛选栏本身（2026-12-08 实拍）；
 * 而「整点」这种 4 列 6 行就排完的内容，本来也不该占那么高。</p>
 *
 * <p>这里改成自己绘制的面板：固定 4 列、宽 216px，贴着按钮下沿展开；
 * 下方空间不够时向上翻，始终贴着触发它的那个字段，不遮页头。</p>
 *
 * <p>键盘：Enter 或空格打开，Esc 关闭并把焦点还给按钮，Tab 逐个走过各整点。</p>
 */
function HourPicker({value, onChange, label}: {
  value: string; onChange: (hour: string) => void; label: string;
}) {
  const [open, setOpen] = useState(false);
  const [dropUp, setDropUp] = useState(false);
  const rootRef = useRef<HTMLSpanElement>(null);
  const buttonRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!open) return;
    const closeOnOutside = (event: MouseEvent) => {
      if (!rootRef.current?.contains(event.target as Node)) setOpen(false);
    };
    const closeOnEscape = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      setOpen(false);
      buttonRef.current?.focus();
    };
    document.addEventListener('mousedown', closeOnOutside);
    document.addEventListener('keydown', closeOnEscape);
    return () => {
      document.removeEventListener('mousedown', closeOnOutside);
      document.removeEventListener('keydown', closeOnEscape);
    };
  }, [open]);

  const toggle = () => {
    if (!open) {
      // 面板 6 行 + 内边距约 220px：下方放不下就往上翻，别被视口底边截掉。
      const rect = buttonRef.current?.getBoundingClientRect();
      if (rect) setDropUp(window.innerHeight - rect.bottom < 220 && rect.top > 220);
    }
    setOpen(previous => !previous);
  };

  return (
    <span className="en-hour" ref={rootRef}>
      <button type="button" ref={buttonRef} className="en-hour-button"
              aria-label={label} aria-haspopup="listbox" aria-expanded={open}
              onClick={toggle}>
        {value}
      </button>
      {open && (
        <div className={dropUp ? 'en-hour-pop en-hour-pop-up' : 'en-hour-pop'}
             role="listbox" aria-label={label}>
          {HOUR_OPTIONS.map(hour => (
            <button key={hour} type="button" role="option" aria-selected={hour === value}
                    className={hour === value ? 'en-hour-option en-hour-option-current' : 'en-hour-option'}
                    onClick={() => {
                      onChange(hour);
                      setOpen(false);
                      buttonRef.current?.focus();
                    }}>
              {hour}
            </button>
          ))}
        </div>
      )}
    </span>
  );
}
