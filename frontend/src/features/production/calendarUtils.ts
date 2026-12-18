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
  // 已停止（有已核对产出但没点结束任务，或作业片段已停）：不再判成进行中。
  if (task.executionState === 'STOPPED') return {tone: 'pending', label: '已停止'};
  if (task.weighingState === 'RECORDED' || task.executionState === 'IN_PROGRESS') {
    return {tone: 'running', label: '进行中'};
  }
  return {tone: 'pending', label: '待统计'};
}

/** 日期字符串（YYYY-MM-DD）按天递增，纯字符串运算，避开时区偏移把日期算错。 */
export function shiftDate(date: string, days: number): string {
  const [y, m, d] = date.split('-').map(Number);
  const base = new Date(Date.UTC(y, m - 1, d));
  base.setUTCDate(base.getUTCDate() + days);
  return base.toISOString().slice(0, 10);
}

/**
 * 起止日期兜底：任何一个为空、或起止填反时给出合法区间。
 * - 两个都空：返回 null（不限制日期）；
 * - 只填起始：截止 = max(起始, 原截止) 由调用方决定 —— 这里直接把截止对齐为不小于起始；
 * - 起始 > 截止：自动对调，而不是让用户看到一张空表。
 * 返回的 from 永远 ≤ to。
 */
export function normalizeRange(from: string, to: string, fallback?: string):
  {from: string; to: string; swapped: boolean} {
  let start = from || '';
  let end = to || '';
  if (!start && !end) return {from: fallback ?? '', to: fallback ?? '', swapped: false};
  if (!start) start = end;
  if (!end) end = start;
  const swapped = start > end;
  return swapped ? {from: end, to: start, swapped} : {from: start, to: end, swapped: false};
}

/**
 * 约束一个日期输入：给定另一端日期时，把"起始日"钳制到不晚于截止日、把"截止日"钳制到不早于起始日。
 * 用于「改起始日时若晚于截止日，就把截止日推到同一天」的合理默认行为，避免出现倒置区间。
 */
export function clampDateRange(
  changed: 'from' | 'to', value: string, other: string,
): {from: string; to: string} {
  if (!value) return {from: other || '', to: other || ''};
  if (!other) return {from: value, to: value};
  if (changed === 'from') {
    return value > other ? {from: value, to: value} : {from: value, to: other};
  }
  return value < other ? {from: value, to: value} : {from: other, to: value};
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
