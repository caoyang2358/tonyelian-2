import assert from 'node:assert/strict';
import test from 'node:test';
import { ApiError, mapEnergyDailyConsumptionPage, mapEnergyTotals } from '../src/lib/api.ts';

/**
 * 总量统计的时间精度。
 *
 * 这两组断言守的是「界面拿到的时段和用户选的是同一段」：总量带回整点起止与小时数，
 * 日明细每行带回自己实际覆盖的时段——首尾不足整天时，这一行的数不是整天值。
 */

const quantity = (value: string | null) => ({
  unit: 'kWh',
  value,
  knownValue: value,
  completeness: 'COMPLETE',
  missingItems: [],
});

const totalsPayload = (overrides: Record<string, unknown> = {}) => ({
  from: '2026-11-01T00:00:00+08:00',
  to: '2026-11-20T23:00:00+08:00',
  hours: 480,
  dataNow: '2026-12-06T18:00:00+08:00',
  workshops: [{
    workshopId: 1,
    workshopName: '车间1 · 铜杆生产',
    electricity: quantity('600.000000'),
    water: quantity('20.000000'),
    gas: quantity('50.000000'),
    qualifiedOutput: quantity('12.000'),
  }],
  ...overrides,
});

test('总量带回整点起止与统计小时数', () => {
  const result = mapEnergyTotals(totalsPayload());
  assert.equal(result.from, '2026-11-01T00:00:00+08:00');
  assert.equal(result.to, '2026-11-20T23:00:00+08:00');
  assert.equal(result.hours, 480, '20 天 = 480 小时，界面直接用它说明统计了多久');
});

test('缺少统计小时数时报协议错误，不默认成零', () => {
  assert.throws(() => mapEnergyTotals(totalsPayload({hours: undefined})), ApiError);
});

test('数据当前时刻随响应带回，页面据此判断「今天」是哪天', () => {
  assert.equal(mapEnergyTotals(totalsPayload()).dataNow, '2026-12-06T18:00:00+08:00');
  assert.throws(() => mapEnergyTotals(totalsPayload({dataNow: undefined})), ApiError,
    '缺当前时刻就不知道「今日」指哪天，不能退回浏览器时钟蒙一个');
});

const dailyPayload = (overrides: Record<string, unknown> = {}) => ({
  items: [{
    actualDate: '2026-11-01',
    windowStart: '2026-11-01T08:00:00+08:00',
    windowEnd: '2026-11-02T00:00:00+08:00',
    workshopId: 1,
    workshopName: '车间1 · 铜杆生产',
    energyType: 'ELECTRICITY',
    energyTypeName: '电',
    unit: 'kWh',
    meter: {sensorId: 8801, sensorCode: 'EN-WS1-ELEC', sensorName: '车间1 电总表'},
    value: null,
    knownValue: '128.500000',
    completeness: 'PARTIAL',
    qualityStatus: 'PARTIAL',
    calculationMethod: 'HOUR_ROLLUP',
    refreshTime: '2026-11-02T00:05:00+08:00',
    missingItems: [],
    ...overrides,
  }],
  page: 1,
  pageSize: 20,
  total: 1,
  summary: {slotTotal: 1, completeCount: 0, partialCount: 1, missingCount: 0},
});

test('日明细带回该行实际统计的时段', () => {
  const result = mapEnergyDailyConsumptionPage(dailyPayload());
  const item = result.items[0];
  assert.equal(item.windowStart, '2026-11-01T08:00:00+08:00');
  assert.equal(item.windowEnd, '2026-11-02T00:00:00+08:00');
  assert.equal(item.knownValue, '128.500000');
});

test('段内部分已知时完整值仍为空，不拿已知部分顶替', () => {
  const item = mapEnergyDailyConsumptionPage(dailyPayload()).items[0];
  assert.equal(item.value, null);
  assert.equal(item.completeness, 'PARTIAL');
});
