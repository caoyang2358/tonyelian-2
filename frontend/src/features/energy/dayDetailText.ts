/**
 * 当日分摊抽屉里的说明文字。
 *
 * <p>这些函数只做「码 → 业务话」的翻译，不碰数据也不引 React，所以能被 node --test 直接加载。
 * 抽屉里每格的小字都从这里出，避免同一个质量码在抽屉和明细表两处各说一套。</p>
 *
 * <p>一条原则：接口给的是枚举和机器时间，页面给的是人能核对的词。质量码不能原样露出
 * `GOOD / PARTIAL`，时间也不能带 `+08:00` 这种业务员不会读的后缀。</p>
 */

/** 读数质量。与后端 `qualityText` 用同一套说法，同一行两处不能各写各的。 */
const QUALITY_LABELS: Record<string, string> = {
  GOOD: '数据正常',
  PARTIAL: '部分有效',
  BAD: '数据异常',
  // 「暂无数据」是读数质量这一维度的固定说法（见《界面用词对照》第三节）；
  // 完整性那一维已经改成「数据未齐」，两处不再撞词。
  NO_DATA: '暂无数据',
};

/**
 * 用量是怎么算出来的。全站只此一份，别的页面从这里取，不再各自立一套说法。
 *
 * <p>`READING_DIFF` 是表计本来的工作方式（两端累计表码相减），其余几种都是替代路径。
 * 之所以要显示，是因为「漏抄一小时」在两种算法下的后果不一样：减法不受影响，加法会少一格。</p>
 *
 * <p>`CUMULATIVE_DIFF` 是一期采集侧沿用的同义码，含义与 `READING_DIFF` 相同，两码都认；
 * `INSTANT_INTEGRAL` 与 `NO_DATA` 来自同样的一期采集，一并在这里给出中文，避免页面上漏出英文码。</p>
 */
const METHOD_LABELS: Record<string, string> = {
  READING_DIFF: '表码相减',
  CUMULATIVE_DIFF: '表码相减',
  HOUR_ROLLUP: '小时合计',
  MIXED: '多种来源',
  INSTANT_INTEGRAL: '按瞬时流量积分',
  NO_DATA: '无数据',
};

const SCOPE_LABELS: Record<string, string> = {
  WORKSHOP: '本车间价',
  GENERAL: '通用价',
};

export function qualityLabel(quality: string | null | undefined): string | null {
  if (!quality) return null;
  return QUALITY_LABELS[quality] ?? '质量未知';
}

export function methodLabel(method: string | null | undefined): string | null {
  if (!method) return null;
  return METHOD_LABELS[method] ?? null;
}

/**
 * 用量这一格为什么是这个数，做成悬停说明。
 *
 * <p>不印在格子里：逐日明细里六行都是同一个算法，露出来只是重复占位。
 * 但算法本身不能丢——漏抄一小时在两种算法下后果不同，需要有人能查到。</p>
 */
export function methodHint(method: string | null | undefined): string | undefined {
  const label = methodLabel(method);
  if (!label) return undefined;
  if (label === '表码相减') return '用量算法：表码相减（区间两端累计读数之差，中间漏抄不影响总量）';
  return `用量算法：${label}`;
}

export function scopeLabel(scope: string | null | undefined): string | null {
  if (!scope) return null;
  return SCOPE_LABELS[scope] ?? null;
}

/** 来源小字：`数据正常 · 表码相减`。两段都没有时返回 null，格子留空而不是写「—」。 */
export function sourceTraceText(
  quality: string | null | undefined,
  method: string | null | undefined,
): string | null {
  const parts = [qualityLabel(quality), methodLabel(method)].filter(Boolean);
  return parts.length === 0 ? null : parts.join(' · ');
}

/**
 * 分摊规则的悬停说明：`规则 ORDER_ATTRIBUTED_WEIGHT · v1；分母：当日全部合格量；…`。
 *
 * <p>版面上只写「规则 v1」。规则代号与参数是给对账的人看的，摆在正文里会挤占
 * 业务员读单据的注意力，但完全不给又没法回答「这个比例怎么来的」。</p>
 */
export function ruleNote(
  rule: {code: string; version: number; params: Record<string, string>} | null | undefined,
): string | null {
  if (!rule) return null;
  const params = Object.entries(rule.params ?? {}).map(([key, value]) => `${key}：${value}`);
  return [`规则 ${rule.code} · v${rule.version}`, ...params].join('；');
}

/**
 * 机器时间转成业务员读得懂的一行。
 *
 * <p>不交给 `Date` 解析：字符串里的 `+08:00` 一旦被转成本地时区，展示时可能跨零点，
 * 而「11-19 20:49 确认的」这种话差一天就没有追溯意义了。所以直接取字面量。</p>
 */
export function stampText(iso: string | null | undefined): string | null {
  if (!iso) return null;
  const hit = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/.exec(iso);
  if (!hit) return null;
  return `${hit[2]}-${hit[3]} ${hit[4]}:${hit[5]}`;
}

/** 刷新时间：`更新 11-20 00:00`；只有日期时退成日期。 */
export function refreshText(iso: string | null | undefined): string | null {
  const stamp = stampText(iso);
  if (stamp) return `更新 ${stamp}`;
  if (!iso) return null;
  const day = /^(\d{4})-(\d{2})-(\d{2})/.exec(iso);
  return day ? `更新 ${day[2]}-${day[3]}` : null;
}

export interface PriceLike {
  priceId: string;
  scope: string;
  effectiveDate: string;
  unitCode: string;
  version: number | null;
}

/**
 * 价格快照：`2026-11-15 起 · 价 #16 · v0`。
 *
 * <p>评审要能拿着这一行回到「能源价格」页对上同一条记录，所以编号和版本都要在，
 * 光有单价没法回答「这个价是哪天生效的、后来改过没有」。</p>
 */
export function priceSnapshotText(price: PriceLike | null | undefined): string | null {
  if (!price) return null;
  const parts: string[] = [];
  if (price.effectiveDate) parts.push(`${price.effectiveDate} 起`);
  if (price.priceId) parts.push(`价 #${price.priceId}`);
  if (price.version !== null && price.version !== undefined) parts.push(`v${price.version}`);
  return parts.length === 0 ? null : parts.join(' · ');
}

/* ------------------------------------------------------------ 结算单用语 */

/**
 * 金额：`¥743.71`。
 *
 * <p>给不出值就返回 null，调用方写「—」，不写 `¥0.00`——「这期花了 0 元」和「这期算不出来」
 * 是两件事，金额这一格混成前者会让人以为当天没耗能。</p>
 */
export function moneyText(amount: string | null | undefined): string | null {
  if (!amount) return null;
  const value = Number(amount);
  if (!Number.isFinite(value)) return null;
  const [whole, fraction] = value.toFixed(2).split('.');
  return `¥${groupDigits(whole)}.${fraction}`;
}

/** 用量保留两位，整数部分加千分位：`1,234.51`。表码相减出来是六位小数，原样铺出来没法读。 */
export function quantityText(raw: string | null | undefined, digits = 2): string | null {
  if (raw === null || raw === undefined || raw === '') return null;
  const value = Number(raw);
  if (!Number.isFinite(value)) return null;
  const [whole, fraction] = value.toFixed(digits).split('.');
  return fraction ? `${groupDigits(whole)}.${fraction}` : groupDigits(whole);
}

function groupDigits(whole: string): string {
  return whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
}

/** 结算状态的颜色档：正常、警示、中性（口径上不计入，不算坏事）。 */
export type StatementTone = 'ok' | 'warn' | 'muted';

export interface StatementState { label: string; tone: StatementTone }

/**
 * 结算状态。
 *
 * <p>业务员看这一格只想知道两件事：这笔钱分出去了没有，卡在哪一步。所以不照搬
 * `PENDING_INPUT / PENDING_COSTING` 这类过程码，直接说结果。</p>
 */
export function settlementState(status: string, basis: string): StatementState {
  if (status === 'ALLOCATED') {
    return basis === 'STOCK_COST'
      ? {label: '已计入库存成本', tone: 'ok'}
      : {label: '已分摊到订单', tone: 'ok'};
  }
  if (status === 'NO_OUTPUT_CONFIRMED') return {label: '不计入分摊', tone: 'muted'};
  if (status === 'PENDING_COSTING') return {label: '待计入成本', tone: 'warn'};
  return {label: '暂缓分摊', tone: 'warn'};
}

/**
 * 结论句：一句话说清「为什么卡住、钱现在在哪」。
 *
 * <p>两种还没算完的状态必须分开说：</p>
 * <ul>
 *   <li><b>金额已算出</b>（{@code totalAmount != null}）：钱确实记在某处，可以说「暂计入」；</li>
 *   <li><b>金额还没算出来</b>（为 null）：一分钱都还没落账，只能说「暂未计入任何成本」。</li>
 * </ul>
 *
 * <p>原先不分这两种，卡住时一律写「暂计入库存公共成本」。可那时页面大标题写着「暂不可用」，
 * 下面却说费用已经进了某个池子——自相矛盾。而且库里并没有一个叫「库存公共成本」的落点：
 * {@code target_type} 只有 ROD_STOCK / ORDER / PUBLIC_FINISHED 三种，没有它。
 * 那句话描述的是「将来会摊进铜杆成本」，却被写成了已经发生。</p>
 */
export function settlementHeadline(status: string, basis: string, hasAmount: boolean): string {
  if (status === 'NO_OUTPUT_CONFIRMED') {
    return '当日已确认未生产，能源费用计入车间费用，不产生订单份额。';
  }
  if (status === 'ALLOCATED') {
    return basis === 'STOCK_COST'
      // 「不单独分摊」而不是「未向订单分摊」：车间一能源确实随铜杆成本进了订单，
      // 只是没有一笔按比例分摊的记录。写成「未向订单分摊」会和订单里那一行对不上。
      ? '本期费用已随库存成品成本计入，不单独向订单分摊。'
      : '本期费用已按当日合格产量分摊至各订单，并计入成本台账。';
  }
  if (status === 'PENDING_COSTING') {
    return '用量与产量已齐备，本期费用尚未纳入成本核算。';
  }

  // 没算出来：不许说「计入」，只说「还没计入」并指明去哪儿补。
  if (!hasAmount) {
    return basis === 'STOCK_COST'
      ? '当日生产记录未确认，无法确定可分摊的合格产量，本期费用暂未计入任何成本。'
        + '请在生产记录中完成称重确认，并确认当天记录。'
      : '当日合格产量未登记，本期费用暂未分摊到任何订单。请在生产记录中登记当日产量。';
  }

  return basis === 'STOCK_COST'
    ? '因缺少当日的产成品称重记录，本期能源费用暂计入铜杆入库成本，暂缓向订单分摊。'
    : '因缺少当日的合格产量登记，本期能源费用暂无法按产量分摊到订单。';
}

/** 待办要跳去哪：生产记录能解决的才给「前往」按钮，别的只写清楚该补哪张单。 */
export type TodoTarget = 'RECORDS' | null;

export interface PendingTodo { code: string; title: string; detail: string; target: TodoTarget }

/**
 * 缺项码 → 待办。
 *
 * <p>一个缺项一句处置，不把几条揉成「数据不完整」——那等于没说。优先级按「卡住结算的程度」
 * 排：产量记录没确认最致命，其次是没单价算不出钱，最后是还没跑核算。</p>
 */
const TODO_BY_CODE: Record<string, PendingTodo> = {
  DAY_RECORDS_UNCONFIRMED: {
    code: 'DAY_RECORDS_UNCONFIRMED',
    title: '缺失当日产量登记',
    detail: '该日未登记称重，也未确认「当天未生产」，无法确定分摊依据。请到「生产记录」完成称重补登，并确认当天记录。',
    target: 'RECORDS',
  },
  ZERO_CONFIRMATION_MISSING: {
    code: 'ZERO_CONFIRMATION_MISSING',
    title: '未确认当日零产出',
    detail: '该日没有称重记录，需要确认当天确实没有产出。请到「生产记录」登记零产出并确认。',
    target: 'RECORDS',
  },
  PRICE_MISSING: {
    code: 'PRICE_MISSING',
    title: '缺失生效单价',
    detail: '该日没有生效单价，费用无法计算。请到「能源价格」补录。',
    target: null,
  },
  ENERGY_PRICE_MISSING: {
    code: 'ENERGY_PRICE_MISSING',
    title: '缺失生效单价',
    detail: '该日没有生效单价，费用无法计算。请到「能源价格」补录。',
    target: null,
  },
  COST_RUN_MISSING: {
    code: 'COST_RUN_MISSING',
    title: '尚未纳入成本核算',
    detail: '该日用量与产量已齐备，还未生成核算批次，费用暂未进入成本台账。',
    target: null,
  },
};

const TODO_PRIORITY = [
  'DAY_RECORDS_UNCONFIRMED', 'ZERO_CONFIRMATION_MISSING',
  'PRICE_MISSING', 'ENERGY_PRICE_MISSING', 'COST_RUN_MISSING',
];

/** 从缺项码里挑一件最该先处理的。认不出的码不硬编一句瞎话，退回 null 由调用方兜底。 */
export function pendingTodo(codes: string[]): PendingTodo | null {
  for (const code of TODO_PRIORITY) {
    if (codes.includes(code)) return TODO_BY_CODE[code];
  }
  return null;
}

export interface ConfirmationLike {
  confirmed: boolean;
  confirmedBy: string | null;
  confirmedAt: string | null;
  invalidated: boolean;
}

export type ConfirmationTone = 'ok' | 'pending' | 'invalid';

export interface ConfirmationText {
  text: string;
  tone: ConfirmationTone;
}

/**
 * 确认状态。
 *
 * <p>三态分开，因为处理方式不同：没确认要去确认；确认过了但被补录推翻，要重新核对
 * （旧确认不再是依据）；只写一句「未确认」会把后者也归到前者，让人以为从没确认过。</p>
 */
export function confirmationText(confirmation: ConfirmationLike): ConfirmationText {
  const who = confirmation.confirmedBy;
  const when = stampText(confirmation.confirmedAt);
  const mark = [who, when].filter(Boolean).join(' · ');
  if (confirmation.confirmed && confirmation.invalidated) {
    return {text: mark ? `曾确认（${mark}），其后有补录或更正，确认已失效` : '曾确认，其后有补录或更正，确认已失效', tone: 'invalid'};
  }
  if (confirmation.confirmed) {
    return {text: mark ? `已确认（${mark}）` : '已确认', tone: 'ok'};
  }
  return {text: '未确认', tone: 'pending'};
}
