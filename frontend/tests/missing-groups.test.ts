import assert from 'node:assert/strict';
import test from 'node:test';
import { dateRangeText, groupMissingItems, pendingRecordDate, recordsTargetOf } from '../src/features/energy/missingGroups.ts';

const item = (actualDate: string | null, message = '该日未登记产量', code = 'DAY_RECORDS_UNCONFIRMED') =>
  ({code, message, actualDate});

test('连续同文案的缺项合并成一段，日期只留首尾', () => {
  const groups = groupMissingItems([
    item('2026-11-12'), item('2026-11-13'), item('2026-11-14'),
  ]);
  assert.equal(groups.length, 1);
  assert.deepEqual(groups[0].dates, ['2026-11-12', '2026-11-13', '2026-11-14']);
  assert.equal(dateRangeText(groups[0].dates), '2026-11-12 ～ 11-14');
});

test('文案或代码不同就不合并，哪怕日期连续', () => {
  const groups = groupMissingItems([
    item('2026-11-12', '该日未登记产量'),
    item('2026-11-13', '该日没有生效单价', 'PRICE_MISSING'),
  ]);
  assert.equal(groups.length, 2);
});

test('中间断天不合并，避免把两段事实说成一段', () => {
  const groups = groupMissingItems([
    item('2026-11-12'), item('2026-11-13'), item('2026-11-15'),
  ]);
  assert.equal(groups.length, 2);
  assert.deepEqual(groups[0].dates, ['2026-11-12', '2026-11-13']);
  assert.deepEqual(groups[1].dates, ['2026-11-15']);
});

test('跨月仍按天递进合并，跨年时日期两端都写全年份', () => {
  const crossMonth = groupMissingItems([item('2026-11-30'), item('2026-12-01')]);
  assert.equal(crossMonth.length, 1);
  assert.equal(dateRangeText(crossMonth[0].dates), '2026-11-30 ～ 12-01');

  const crossYear = groupMissingItems([item('2026-12-31'), item('2027-01-01')]);
  assert.equal(dateRangeText(crossYear[0].dates), '2026-12-31 ～ 2027-01-01');
});

test('无日期条目单独成条，完全重复的无日期条目只留一条', () => {
  const groups = groupMissingItems([
    {code: 'MISSING_ITEMS_TRUNCATED', message: '另有 3 项未逐条列出', actualDate: null},
    {code: 'MISSING_ITEMS_TRUNCATED', message: '另有 3 项未逐条列出', actualDate: null},
    item('2026-11-12'),
  ]);
  assert.equal(groups.length, 2);
  assert.deepEqual(groups[0].dates, []);
  assert.equal(dateRangeText(groups[0].dates), '');
});

test('空列表与非法日期不抛异常', () => {
  assert.deepEqual(groupMissingItems([]), []);
  const groups = groupMissingItems([item('2026/11/12'), item('2026/11/13')]);
  assert.equal(groups.length, 2);
});

test('只有产量类缺项去生产记录补，能源读数缺项不跳', () => {
  assert.equal(recordsTargetOf({code: 'DAY_RECORDS_UNCONFIRMED'}), true);
  assert.equal(recordsTargetOf({code: 'READING_MISSING'}), false);
  assert.equal(recordsTargetOf({code: 'PRICE_MISSING'}), false);
});

test('跳转日期取组里第一个还没过去的待补日', () => {
  // 12-15 是数据的今天，还没过完，不该让人去生产记录确认它
  assert.equal(pendingRecordDate(['2026-12-04', '2026-12-05', '2026-12-15'], '2026-12-15'), '2026-12-04');
});

test('整组都是今天就给今天，没有日期不给', () => {
  assert.equal(pendingRecordDate(['2026-12-15'], '2026-12-15'), '2026-12-15');
  assert.equal(pendingRecordDate([], '2026-12-15'), null);
  assert.equal(pendingRecordDate(['2026-12-16'], '2026-12-15'), null);
});
