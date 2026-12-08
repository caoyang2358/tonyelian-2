import type {TaskSummary} from '../../lib/productionApi';

/** 产量状态四档：与后端 taskState 筛选一一对应，互斥且合计等于任务总数。 */
export const TASK_STATE_OPTIONS = [
  {value: 'PENDING', label: '待核对'},
  {value: 'SHORTFALL', label: '欠产'},
  {value: 'DONE', label: '已达成'},
  {value: 'UNRECORDED', label: '未开工统计'},
] as const;

/** 卡片状态色：待统计（灰）、进行中（蓝）、待核对（橙）、已达成（绿）、欠产（红）、明确零产出（灰）。 */
export type CardTone = 'pending' | 'running' | 'review' | 'done' | 'short' | 'zero';

export interface CardToneInfo {
  tone: CardTone;
  label: string;
}

/**
 * 卡片状态判定顺序有讲究：
 * 有未核对产量 → 待核对（橙）；已明确零产出 → 明确零产出（灰）；
 * 已结束/已完成且达到计划 → 已达成（绿）；已达计划未结束 → 已达成（绿）；
 * 已结束但未达计划 → 欠产（红）；有称重或已开工 → 进行中（蓝）；否则待统计（灰）。
 */
export function cardTone(task: TaskSummary): CardToneInfo {
  if (task.hasPendingReview) return {tone: 'review', label: '待核对'};
  // 零产出必须先判：它的 completedPercent 常被判为 100%，不能落到「已达成」里。
  if (task.weighingState === 'CONFIRMED_ZERO') return {tone: 'zero', label: '明确零产出'};
  const percent = task.completedPercent == null ? null : Number(task.completedPercent);
  if (percent != null && percent >= 100) return {tone: 'done', label: '已达成'};
  if (task.executionState === 'COMPLETED') return {tone: 'short', label: '欠产'};
  if (task.weighingState === 'RECORDED' || task.executionState === 'IN_PROGRESS'
    || task.executionState === 'STOPPED') return {tone: 'running', label: '进行中'};
  return {tone: 'pending', label: '待统计'};
}

/** 日期字符串（YYYY-MM-DD）按天递增，纯字符串运算，避开时区偏移把日期算错。 */
export function shiftDate(date: string, days: number): string {
  const [y, m, d] = date.split('-').map(Number);
  const base = new Date(Date.UTC(y, m - 1, d));
  base.setUTCDate(base.getUTCDate() + days);
  return base.toISOString().slice(0, 10);
}

/** 两个日期之间的所有日期（含首尾）。区间由调用方保证已收敛到 ≤1 个月或按周分页。 */
export function datesBetween(from: string, to: string): string[] {
  if (!from || !to) return [];
  const start = from <= to ? from : to;
  const end = from <= to ? to : from;
  const out: string[] = [];
  let cursor = start;
  // 上限 400 天兜底：即使调用方传了异常区间也不会把浏览器渲染卡死。
  while (cursor <= end && out.length < 400) {
    out.push(cursor);
    cursor = shiftDate(cursor, 1);
  }
  return out;
}

/** 区间天数（含首尾）。 */
export function dayCount(from: string, to: string): number {
  if (!from || !to) return 0;
  const [y1, m1, d1] = from.split('-').map(Number);
  const [y2, m2, d2] = to.split('-').map(Number);
  const a = Date.UTC(y1, m1 - 1, d1);
  const b = Date.UTC(y2, m2 - 1, d2);
  return Math.round(Math.abs(b - a) / 86400000) + 1;
}

/** 区间超过这个天数时，日历按周分页，避免一次渲染上百个日期列。 */
export const CALENDAR_PAGE_DAYS = 7;

/**
 * 把任意区间切成若干「一页」。
 * 不足一页的区间只有一页；长区间按 CALENDAR_PAGE_DAYS 天分页，翻页时不会丢数据。
 */
export function paginateRange(from: string, to: string, pageDays = CALENDAR_PAGE_DAYS): string[][] {
  const dates = datesBetween(from, to);
  if (dates.length <= pageDays) return dates.length ? [dates] : [];
  const pages: string[][] = [];
  for (let index = 0; index < dates.length; index += pageDays) {
    pages.push(dates.slice(index, index + pageDays));
  }
  return pages;
}

/** 找出包含指定日期的页序号；找不到就返回 0。 */
export function pageIndexOfDate(pages: string[][], date: string): number {
  const index = pages.findIndex(page => page.includes(date));
  return index < 0 ? 0 : index;
}

/** 星期几（周一~周日），用 UTC 计算，不受浏览器时区影响。 */
const WEEKDAYS = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
export function weekdayLabel(date: string): string {
  const [y, m, d] = date.split('-').map(Number);
  return WEEKDAYS[new Date(Date.UTC(y, m - 1, d)).getUTCDay()];
}
