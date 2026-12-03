import assert from 'node:assert/strict';
import test from 'node:test';
import { COMPLETENESS_LABELS, emptyHint, isExcludedOnly } from '../src/features/energy/completeness.ts';

const quantity = (completeness: string, codes: string[]) => ({
  completeness: completeness as never,
  missingItems: codes.map(code => ({code})),
});

test('只有「产量按日粒度不计入」时算口径不计入，不按缺测报警', () => {
  assert.equal(isExcludedOnly(quantity('MISSING', ['OUTPUT_DAY_GRANULARITY'])), true);
  // 多天时同样是同一个原因，仍然算「未计入」。
  assert.equal(
    isExcludedOnly(quantity('MISSING', ['OUTPUT_DAY_GRANULARITY', 'OUTPUT_DAY_GRANULARITY'])),
    true,
  );
});

test('混进任何一个真实缺测就不算「未计入」', () => {
  assert.equal(
    isExcludedOnly(quantity('MISSING', ['OUTPUT_DAY_GRANULARITY', 'PRICE_MISSING'])),
    false,
  );
  assert.equal(isExcludedOnly(quantity('MISSING', ['NO_READING'])), false);
});

test('没有缺失项、或完整度不是 MISSING，都不算「未计入」', () => {
  assert.equal(isExcludedOnly(quantity('MISSING', [])), false);
  assert.equal(isExcludedOnly(quantity('PARTIAL', ['OUTPUT_DAY_GRANULARITY'])), false);
  assert.equal(isExcludedOnly(quantity('COMPLETE', [])), false);
});

test('口径不计入的卡片不再显示那句「无法拆到小时」，避免和缺失明细打架', () => {
  assert.equal(emptyHint(quantity('MISSING', ['OUTPUT_DAY_GRANULARITY'])), null);
});

test('产量格即使混着「未登记产量」，也不写「读数没采到」这种指向表计的话', () => {
  assert.equal(
    emptyHint(quantity('MISSING', ['OUTPUT_DAY_GRANULARITY', 'DAY_RECORDS_UNCONFIRMED'])),
    null,
  );
  assert.equal(emptyHint(quantity('MISSING', ['DAY_RECORDS_UNCONFIRMED'])), null);
});

test('真正的缺测仍然说明「该时段无可用读数」', () => {
  assert.equal(emptyHint(quantity('MISSING', ['NO_READING'])), '该时段无可用读数');
  assert.equal(emptyHint(quantity('PARTIAL', ['NO_READING'])), '该时段无可用读数');
});

test('完整度文案不再出现「暂无数据」这种像报错的措辞', () => {
  assert.equal(COMPLETENESS_LABELS.MISSING, '数据未齐');
  assert.equal(COMPLETENESS_LABELS.COMPLETE, '完整');
  assert.equal(COMPLETENESS_LABELS.PARTIAL, '部分缺失');
});
