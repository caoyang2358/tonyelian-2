import {test} from 'node:test';
import assert from 'node:assert/strict';
import {businessDate} from '../src/lib/businessDate.ts';

test('production and planning dates roll over at midnight in Shanghai', () => {
  assert.equal(businessDate(0, new Date('2026-12-31T15:59:59Z')), '2026-12-31');
  const midnight = new Date('2026-12-31T16:00:00Z');
  assert.equal(businessDate(0, midnight), '2027-01-01');
  assert.equal(businessDate(1, midnight), '2027-01-02');
  assert.equal(businessDate(-1, midnight), '2026-12-31');
});
