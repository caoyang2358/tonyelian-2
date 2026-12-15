/**
 * 把「一天一条」的缺项合并成「一段一条」。
 *
 * <p>区间统计里同一个原因会连着报很多天：11-12 到 11-20 每天都是一句
 * 「该日未登记产量」。原样铺开就是二十几行只差日期的同文，日期还看不出跟哪行配对。
 * 这里只合并<b>文案相同且日期连续</b>的相邻项——文案不同或中间断天绝不合并，
 * 否则会把两件不同的事说成一件。</p>
 *
 * <p>刻意不依赖 React 与 api 模块：纯函数，能用 node --test 直接跑。</p>
 */

/** 结构化最小入参，避免本模块引入 lib/api 的运行时依赖。 */
export interface MissingLike {
  code: string;
  message: string;
  actualDate?: string | null;
}

export interface MissingGroup {
  /** 合并后仍保留 code，便于悬浮显示原文枚举。 */
  code: string;
  message: string;
  /** 该组覆盖的日期，按出现顺序；无日期的条目为空数组。 */
  dates: string[];
}

const DAY = 24 * 60 * 60 * 1000;

function parseDay(text: string): number | null {
  // 只认 yyyy-mm-dd（接口的 actualDate 就是这个形状），其它形状不参与"连续"判断。
  if (!/^\d{4}-\d{2}-\d{2}$/.test(text)) return null;
  const value = Date.parse(`${text}T00:00:00Z`);
  return Number.isNaN(value) ? null : value;
}

function isNextDay(previous: string, current: string): boolean {
  const a = parseDay(previous);
  const b = parseDay(current);
  return a !== null && b !== null && b - a === DAY;
}

export function groupMissingItems(items: MissingLike[]): MissingGroup[] {
  const groups: MissingGroup[] = [];
  for (const item of items) {
    const date = item.actualDate ?? null;
    const last = groups[groups.length - 1];
    const sameCause = last !== undefined && last.code === item.code && last.message === item.message;
    const continues = sameCause && date !== null && last.dates.length > 0
      && isNextDay(last.dates[last.dates.length - 1], date);
    if (sameCause && continues) {
      last.dates.push(date as string);
      continue;
    }
    if (sameCause && date === null && last.dates.length === 0) continue; // 完全重复的无日期条目
    groups.push({code: item.code, message: item.message, dates: date === null ? [] : [date]});
  }
  return groups;
}

/**
 * 缺项要不要去「生产记录」补：只有产量类缺项才指向生产记录页，能源用量缺的是表计读数，
 * 跳过去也对不上号，不给按钮免得点了没地方补。
 *
 * <p>只用 code 判断，不靠文案关键词——文案会改，code 是接口契约。</p>
 */
export function recordsTargetOf(missing: {code: string}): boolean {
  return missing.code === 'DAY_RECORDS_UNCONFIRMED';
}

/**
 * 一组缺项覆盖的日期里，把「还没过去的日子」挑出来当跳转目标：今天还没结束的产量本来就
 * 不计入区间统计，生产记录页也确认不了；未登记的日子才是要人去补的那几个。
 *
 * <p>没有日期时返回 null（这一组没有可落地的某一天）。</p>
 */
export function pendingRecordDate(dates: string[], today: string): string | null {
  if (dates.length === 0) return null;
  // 今天还没过完：当天产量本就不计入区间统计，生产记录页也确认不了，不给跳转。
  // 但如果整组都是今天，仍然给出今天——至少让人能去看当天记录。
  const pending = dates.filter(date => date < today);
  return pending[0] ?? (dates.includes(today) ? today : null);
}

/**
 * 日期组的显示文本：单日给完整日期；多日给「2026-11-12 ～ 11-20」，
 * 同年时右端省略年份，省下的横向空间留给文案。
 */
export function dateRangeText(dates: string[]): string {
  if (dates.length === 0) return '';
  if (dates.length === 1) return dates[0];
  const first = dates[0];
  const last = dates[dates.length - 1];
  const sameYear = first.slice(0, 4) === last.slice(0, 4);
  return `${first} ～ ${sameYear ? last.slice(5) : last}`;
}
