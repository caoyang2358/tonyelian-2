import assert from 'node:assert/strict';
import test from 'node:test';
import {
  cardTone, clampDateRange, datesBetween, dayCount, normalizeRange, pageIndexOfDate, paginateRange, shiftDate, weekdayLabel,
} from '../src/features/production/calendarUtils.ts';

const task = (over: Record<string, unknown> = {}) => ({
  taskId: '1', workshopId: '1', materialId: '2', plannedDate: '2026-12-08', sequenceNo: 1,
  orderIds: [], version: 1, plannedQualifiedTon: '6.000', actualQualifiedTon: null,
  varianceTon: null, completedPercent: null, hasPendingReview: false,
  executionState: 'NOT_STARTED', weighingState: 'PENDING', ...over,
});

test('日期递增跨月跨年按自然日推进，不受时区影响', () => {
  assert.equal(shiftDate('2026-12-31', 1), '2027-01-01');
  assert.equal(shiftDate('2026-12-08', 6), '2026-12-14');
  assert.equal(shiftDate('2026-12-01', -1), '2026-11-30');
  assert.equal(shiftDate('2028-02-28', 1), '2028-02-29');
});

test('默认未来 7 天正好是含今天在内的 7 个日期', () => {
  const dates = datesBetween('2026-12-08', shiftDate('2026-12-08', 6));
  assert.equal(dates.length, 7);
  assert.equal(dates[0], '2026-12-08');
  assert.equal(dates[6], '2026-12-14');
});

test('起止填反时自动对调，空日期返回空数组', () => {
  assert.deepEqual(datesBetween('2026-12-10', '2026-12-08'), ['2026-12-08', '2026-12-09', '2026-12-10']);
  assert.deepEqual(datesBetween('', '2026-12-08'), []);
});

test('长区间不再静默截断：整年 365 天全部返回', () => {
  const dates = datesBetween('2026-01-01', '2026-12-31');
  assert.equal(dates.length, 365);
  assert.equal(dates[0], '2026-01-01');
  assert.equal(dates.at(-1), '2026-12-31');
});

test('区间天数含首尾', () => {
  assert.equal(dayCount('2026-11-01', '2026-11-30'), 30);
  assert.equal(dayCount('2026-12-08', '2026-12-08'), 1);
  assert.equal(dayCount('2026-12-08', '2026-12-14'), 7);
  assert.equal(dayCount('2026-01-01', '2026-12-31'), 365);
  assert.equal(dayCount('', '2026-12-08'), 0);
});

test('不足一周的区间只有一页，超过一周按周切分且不丢日期', () => {
  assert.deepEqual(paginateRange('2026-12-08', '2026-12-14'), [datesBetween('2026-12-08', '2026-12-14')]);
  assert.deepEqual(paginateRange('2026-12-08', '2026-12-08').length, 1);
  assert.deepEqual(paginateRange('', ''), []);

  // 30 天 → 5 页：前 4 页各 7 天，最后 1 页 2 天
  const pages = paginateRange('2026-11-01', '2026-11-30');
  assert.equal(pages.length, 5);
  assert.deepEqual(pages.map(page => page.length), [7, 7, 7, 7, 2]);
  // 拼回去必须与完整区间完全一致，不能漏一天
  assert.deepEqual(pages.flat(), datesBetween('2026-11-01', '2026-11-30'));
});

test('按日期定位所在页，找不到时回第 1 页', () => {
  const pages = paginateRange('2026-11-01', '2026-11-30');
  assert.equal(pageIndexOfDate(pages, '2026-11-01'), 0);
  assert.equal(pageIndexOfDate(pages, '2026-11-08'), 1);
  assert.equal(pageIndexOfDate(pages, '2026-11-30'), 4);
  assert.equal(pageIndexOfDate(pages, '2027-01-01'), 0);
});

test('星期用 UTC 计算，与浏览器时区无关', () => {
  assert.equal(weekdayLabel('2026-12-08'), '周二');
  assert.equal(weekdayLabel('2026-12-13'), '周日');
});

test('有待核对产量时优先显示待核对，不显示达成', () => {
  assert.equal(cardTone(task({hasPendingReview: true, completedPercent: '120'})).tone, 'review');
});

test('已结束且达到计划为已达成，未达计划为欠产', () => {
  assert.equal(cardTone(task({executionState: 'COMPLETED', completedPercent: '100'})).tone, 'done');
  assert.equal(cardTone(task({executionState: 'COMPLETED', completedPercent: '98.3'})).tone, 'short');
});

test('未结束但已超过计划也显示已达成，符合产量可超计划的口径', () => {
  assert.equal(cardTone(task({executionState: 'IN_PROGRESS', completedPercent: '102.5'})).tone, 'done');
});

test('已停止（有已核对产出但没点结束）不再判进行中，显示已停止', () => {
  const stopped = cardTone(task({executionState: 'STOPPED', weighingState: 'RECORDED',
    completedPercent: '98.3'}));
  assert.equal(stopped.label, '已停止');
  assert.notEqual(stopped.tone, 'running');
});

test('已有称重未结束显示进行中，未开始未称重显示待统计', () => {
  assert.equal(cardTone(task({weighingState: 'RECORDED'})).tone, 'running');
  assert.equal(cardTone(task({executionState: 'IN_PROGRESS'})).tone, 'running');
  assert.equal(cardTone(task()).tone, 'pending');
});

test('明确零产出不会被误判为已达成（完成率 100% 也不覆盖）', () => {
  // 零产出任务的完成率常被判为 100%，必须先判零产出，否则会显示「已达成」。
  const zero = cardTone(task({weighingState: 'CONFIRMED_ZERO', completedPercent: '100',
    executionState: 'COMPLETED'}));
  assert.equal(zero.tone, 'zero');
  assert.equal(zero.label, '明确零产出');
  // 零产出且未结束（仍在进行中的零产出确认）同样成立
  assert.equal(cardTone(task({weighingState: 'CONFIRMED_ZERO', executionState: 'IN_PROGRESS'})).tone, 'zero');
});

test('待核对优先于零产出判定', () => {
  assert.equal(cardTone(task({weighingState: 'CONFIRMED_ZERO', hasPendingReview: true})).tone, 'review');
});

test('已结束但未达计划判为欠产，已结束且达标判为已达成', () => {
  assert.equal(cardTone(task({executionState: 'COMPLETED', completedPercent: '98.3'})).tone, 'short');
  assert.equal(cardTone(task({executionState: 'COMPLETED', completedPercent: '100'})).tone, 'done');
  assert.equal(cardTone(task({executionState: 'COMPLETED', completedPercent: null})).tone, 'short');
});

test('日期区间钳制：改起始日晚于截止日时，截止日自动跟到同一天', () => {
  assert.deepEqual(clampDateRange('from', '2026-12-20', '2026-12-14'), {from: '2026-12-20', to: '2026-12-20'});
  assert.deepEqual(clampDateRange('from', '2026-12-10', '2026-12-14'), {from: '2026-12-10', to: '2026-12-14'});
  // 改截止日早于起始日时，起始日跟到同一天
  assert.deepEqual(clampDateRange('to', '2026-12-01', '2026-12-14'), {from: '2026-12-01', to: '2026-12-01'});
  assert.deepEqual(clampDateRange('to', '2026-12-16', '2026-12-14'), {from: '2026-12-14', to: '2026-12-16'});
  // 另一端为空时两边对齐
  assert.deepEqual(clampDateRange('from', '2026-12-05', ''), {from: '2026-12-05', to: '2026-12-05'});
  assert.deepEqual(clampDateRange('to', '', '2026-12-05'), {from: '2026-12-05', to: '2026-12-05'});
});

test('日期区间规范化：起止倒置自动对调，不使用倒置区间查空', () => {
  assert.deepEqual(normalizeRange('2026-12-14', '2026-12-01'), {from: '2026-12-01', to: '2026-12-14', swapped: true});
  assert.deepEqual(normalizeRange('2026-12-01', '2026-12-14'), {from: '2026-12-01', to: '2026-12-14', swapped: false});
  assert.deepEqual(normalizeRange('', '2026-12-14'), {from: '2026-12-14', to: '2026-12-14', swapped: false});
  assert.deepEqual(normalizeRange('', ''), {from: '', to: '', swapped: false});
  assert.deepEqual(normalizeRange('', '', '2026-12-14'), {from: '2026-12-14', to: '2026-12-14', swapped: false});
});
