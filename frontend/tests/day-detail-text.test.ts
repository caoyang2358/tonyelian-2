import assert from 'node:assert/strict';
import test from 'node:test';
import {
  methodLabel, moneyText, pendingTodo, priceSnapshotText, qualityLabel,
  quantityText, reconciliationGap, refreshText, ruleNote, scopeLabel, settlementHeadline,
  settlementState, sourceTraceText, stampText,
} from '../src/features/energy/dayDetailText.ts';

test('核对表只在真有差额时出现：全部分完不占屏，差一点也要报', () => {
  const balanced = [
    {difference: '0.000000', amountDifferenceYuan: '0.00'},
    {difference: '0.000000', amountDifferenceYuan: '0.00'},
  ];
  assert.equal(reconciliationGap(balanced), false);
  assert.equal(reconciliationGap([]), false);

  // 差 0.02 度电也是差：这张表存在的唯一理由就是把这 0.02 找出来。
  assert.equal(reconciliationGap([{difference: '0.020000', amountDifferenceYuan: '0.00'}]), true);
  // 用量平、金额不平同样要报——进成本台账的是金额。
  assert.equal(reconciliationGap([{difference: '0.000000', amountDifferenceYuan: '0.01'}]), true);
  // null 是「算不出来」（缺产量/缺单价），结论句与待办已交代，不靠这张表喊。
  assert.equal(reconciliationGap([{difference: null, amountDifferenceYuan: null}]), false);
});

test('质量码翻成业务话，不把 GOOD/PARTIAL 露给业务员', () => {
  assert.equal(qualityLabel('GOOD'), '数据正常');
  assert.equal(qualityLabel('PARTIAL'), '部分有效');
  assert.equal(qualityLabel('BAD'), '数据异常');
  assert.equal(qualityLabel('NO_DATA'), '暂无数据');
  // 没见过的码不给空，也不原样回显，写「质量未知」让人去查。
  assert.equal(qualityLabel('WHATEVER'), '质量未知');
  assert.equal(qualityLabel(null), null);
});

test('算法名只在库里认得的那三种里翻译，未知返回 null（格子留空）', () => {
  assert.equal(methodLabel('READING_DIFF'), '表码相减');
  assert.equal(methodLabel('HOUR_ROLLUP'), '小时合计');
  assert.equal(methodLabel('MIXED'), '多种来源');
  assert.equal(methodLabel('SOMETHING_NEW'), null);
  assert.equal(methodLabel(null), null);
});

test('来源小字把质量与算法拼成一行，两段都缺就不显示', () => {
  assert.equal(sourceTraceText('GOOD', 'READING_DIFF'), '数据正常 · 表码相减');
  // 算法未知时只留质量，不拼出「数据正常 · null」。
  assert.equal(sourceTraceText('GOOD', null), '数据正常');
  assert.equal(sourceTraceText(null, null), null);
});

test('价格范围只有本车间价与通用价两种说法', () => {
  assert.equal(scopeLabel('WORKSHOP'), '本车间价');
  assert.equal(scopeLabel('GENERAL'), '通用价');
  assert.equal(scopeLabel('OTHER'), null);
});

test('机器时间直取字面量，不换算时区，避免跨零点看成前一天', () => {
  assert.equal(stampText('2026-11-19T20:49:07.188+08:00'), '11-19 20:49');
  assert.equal(stampText('2026-12-06T00:00:00'), '12-06 00:00');
  assert.equal(stampText(null), null);
  assert.equal(stampText('不是时间'), null);
});

test('刷新时间带「更新」，只有日期时就写日期', () => {
  assert.equal(refreshText('2026-11-20T00:00:00+08:00'), '更新 11-20 00:00');
  assert.equal(refreshText('2026-11-20'), '更新 11-20');
  assert.equal(refreshText(null), null);
});

test('价格快照要能拿着回价格页对上同一条记录：生效日、编号、版本都写出来', () => {
  assert.equal(
    priceSnapshotText({priceId: '16', scope: 'WORKSHOP', effectiveDate: '2026-11-15', unitCode: 'kWh', version: 0}),
    '2026-11-15 起 · 价 #16 · v0',
  );
  // 版本号缺失时整段省略，不写 vnull。
  assert.equal(
    priceSnapshotText({priceId: '16', scope: 'GENERAL', effectiveDate: '2026-11-15', unitCode: 'kWh', version: null}),
    '2026-11-15 起 · 价 #16',
  );
  assert.equal(priceSnapshotText(null), null);
});

test('金额带币种符号与千分位，缺值返回 null 而不是 ¥0.00', () => {
  assert.equal(moneyText('743.71'), '¥743.71');
  assert.equal(moneyText('1234.5'), '¥1,234.50');
  assert.equal(moneyText('0'), '¥0.00');
  // 算不出来和「花了 0 元」是两件事，这一格绝不能兜底成 0。
  assert.equal(moneyText(null), null);
  assert.equal(moneyText(''), null);
  assert.equal(moneyText('abc'), null);
});

test('用量保留两位并加千分位，六位小数的表码差值不该原样铺在表里', () => {
  assert.equal(quantityText('584.506446'), '584.51');
  // 一律两位：同一列里「1,000」和「584.51」混排会让小数点对不齐。
  assert.equal(quantityText('1000'), '1,000.00');
  assert.equal(quantityText('0.000000'), '0.00');
  assert.equal(quantityText(null), null);
});

test('结算状态说结果不说过程码', () => {
  assert.deepEqual(settlementState('PENDING_INPUT', 'STOCK_COST'), {label: '暂缓分摊', tone: 'warn'});
  assert.deepEqual(settlementState('PENDING_COSTING', 'OUTPUT_WEIGHT'), {label: '待计入成本', tone: 'warn'});
  // 确认没生产是口径上不计入，不是出了问题，不能染成警示色。
  assert.deepEqual(settlementState('NO_OUTPUT_CONFIRMED', 'OUTPUT_WEIGHT'), {label: '不计入分摊', tone: 'muted'});
  assert.deepEqual(settlementState('ALLOCATED', 'STOCK_COST'), {label: '已计入库存成本', tone: 'ok'});
  assert.deepEqual(settlementState('ALLOCATED', 'OUTPUT_WEIGHT'), {label: '已分摊到订单', tone: 'ok'});
});

test('结论句按分摊口径分岔：只有走库存成本的口径才说记进公共成本', () => {
  // 金额还没算出来（hasAmount=false）时不许说「计入」：那时页面大标题是「暂不可用」，
  // 说「暂计入某处」等于宣布一分钱都还没落的账已经进了池子。
  const noAmount = settlementHeadline('PENDING_INPUT', 'STOCK_COST', false);
  assert.match(noAmount, /暂未计入任何成本/);
  assert.doesNotMatch(noAmount, /库存公共成本/);
  // 顺带指出去哪补：光说卡住不说怎么办，业务员只能猜。
  assert.match(noAmount, /生产记录/);

  // 按产量分摊的车间，卡在产量登记，不能说成记进库存成本（那是错账）。
  const byWeight = settlementHeadline('PENDING_INPUT', 'OUTPUT_WEIGHT', false);
  assert.match(byWeight, /产量/);
  assert.doesNotMatch(byWeight, /铜杆入库成本/);

  assert.match(settlementHeadline('NO_OUTPUT_CONFIRMED', 'OUTPUT_WEIGHT', false), /不产生订单份额/);
  assert.match(settlementHeadline('ALLOCATED', 'OUTPUT_WEIGHT', true), /分摊/);
  // 车间一：能源确实随铜杆进了订单，只是没有一笔按比例分摊的记录。
  // 写成「未向订单分摊」会和订单详情里「其中：车间一能源」那一行直接打架。
  const toStock = settlementHeadline('ALLOCATED', 'STOCK_COST', true);
  assert.match(toStock, /不单独向订单分摊/);
  // 落点必须是真入库对象：在库铜杆是半成品，写成「库存成品」会被读成成品库。
  assert.match(toStock, /铜杆入库成本/);
  assert.doesNotMatch(toStock, /库存成品/);
  // 钱最终到订单的路径要写出来，否则「不计订单成本」读起来像这笔钱丢了。
  assert.match(toStock, /领用或交付时，费用随成本转入订单/);

  // 金额算出来了但状态仍未完成：这时可以说「暂计入」，但要落在真实存在的对象上
  // ——库里只有 ROD_STOCK，没有叫「库存公共成本」的台账。
  const hasAmount = settlementHeadline('PENDING_INPUT', 'STOCK_COST', true);
  assert.match(hasAmount, /铜杆入库成本/);
  assert.doesNotMatch(hasAmount, /库存公共成本/);
});

test('待办按卡住结算的程度取一件，认不出的码不硬编', () => {
  // 产量没确认比单价更靠前：没产量连分母都没有。
  assert.equal(pendingTodo(['PRICE_MISSING', 'DAY_RECORDS_UNCONFIRMED'])?.title, '缺失当日产量登记');
  assert.equal(pendingTodo(['DAY_RECORDS_UNCONFIRMED'])?.target, 'RECORDS');
  // 缺单价要去「能源价格」，这里不给「前往生产记录」按钮。
  assert.equal(pendingTodo(['ENERGY_PRICE_MISSING'])?.target, null);
  assert.equal(pendingTodo([]), null);
  assert.equal(pendingTodo(['SOMETHING_NEW']), null);
});

test('分摊规则说明带上代号与版本，参数逐条列出，回答「这个比例怎么来的」', () => {
  assert.equal(
    ruleNote({code: 'ORDER_ATTRIBUTED_WEIGHT', version: 1, params: {分母: '当日全部合格量', 余额: '计入公共份额'}}),
    '规则 ORDER_ATTRIBUTED_WEIGHT · v1；分母：当日全部合格量；余额：计入公共份额',
  );
  assert.equal(ruleNote(null), null);
  assert.equal(ruleNote({code: 'NO_OUTPUT_DAY_COST', version: 1, params: {}}), '规则 NO_OUTPUT_DAY_COST · v1');
});
