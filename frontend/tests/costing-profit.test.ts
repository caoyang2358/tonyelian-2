import assert from 'node:assert/strict';
import test from 'node:test';
import { profitText, profitTone, sourceKeyText } from '../src/features/energy/costingFormat.ts';

// 颜色只在 profitTone 给出的方向上生效，这里的断言就是配色的口径来源：
// profit -> 红（结余），loss -> 绿（缺口），flat -> 中性。中国口径，与股市涨跌一致。
//
// 文案里刻意不用「盈利 / 亏损 / 利润」：本页只计入材料与能源，人工、折旧、租金都没进
// 成本，正数只是这两项之后的结余。措辞一旦写成利润，就会有人拿它当订单赚的钱。

test('结余给 profit 方向，文案带向上箭头与正号', () => {
  assert.equal(profitTone('226693.33'), 'profit');
  assert.equal(profitText('226693.33'), '↑ 结余 +¥226,693.33');
});

test('缺口给 loss 方向，文案带向下箭头与负号，金额取绝对值', () => {
  assert.equal(profitTone('-1234.5'), 'loss');
  assert.equal(profitText('-1234.5'), '↓ 缺口 -¥1,234.50');
});

test('持平不染红也不染绿，避免把零当成差额', () => {
  assert.equal(profitTone('0'), 'flat');
  assert.equal(profitTone('0.00'), 'flat');
  assert.equal(profitText('0'), '— 持平 ¥0.00');
});

test('缺值不推断方向', () => {
  assert.equal(profitTone(null), 'flat');
  assert.equal(profitText(null), '—');
});

test('非数字原样返回，不伪造金额', () => {
  assert.equal(profitTone('N/A'), 'flat');
  assert.equal(profitText('N/A'), 'N/A');
});

test('三个方向都不出现「利润」「盈利」「亏损」：本页成本不全，说不得这三个词', () => {
  for (const value of ['226693.33', '-1234.5', '0', '0.01', '-0.01']) {
    const text = profitText(value);
    assert.doesNotMatch(text, /利润|盈利|亏损|毛利/, `${value} -> ${text}`);
  }
});

test('能源来源只写车间与能源，不再重复左侧日期列', () => {
  assert.equal(sourceKeyText('ENERGY:2:2026-11-19:ELECTRICITY'), '车间二 · 电');
  assert.equal(sourceKeyText('ENERGY:1:2026-11-19:GAS'), '车间一 · 煤气');
});
