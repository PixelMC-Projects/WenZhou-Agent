import test from 'node:test';
import assert from 'node:assert/strict';
import {summarizeUsage, usageDisplay} from '../src/wenzhou/usage.js';

function receipt(billing, id = billing) {
  return {id, billing, hit:40, miss:60, output:20, reasoning:10, nanoYuan:12000000,
    nanoUsd:billing === 'gemini_api' ? 320000000 : 150000000};
}

test('four providers stay distinct and repeated receipt IDs are counted once', () => {
  const receipts = ['deepseek','chatgpt_plan','openai_api','gemini_api'].map(source=>receipt(source));
  const turns = [{usageReceipts:receipts}, {usageReceipts:[...receipts]}];
  const sum = summarizeUsage(turns);
  assert.deepEqual([sum.deepSeekReports,sum.planReports,sum.openAiReports,sum.geminiReports],[1,1,1,1]);
  assert.deepEqual([sum.nanoYuan,sum.nanoUsd,sum.geminiNanoUsd],[12000000,150000000,320000000]);
  const metrics = Object.fromEntries(usageDisplay(turns).metrics);
  assert.equal(metrics['Terra 累计费用'],'$0.150');
  assert.equal(metrics['Gemini 累计费用'],'$0.320');
  assert.equal(metrics['DeepSeek 累计费用'],'¥0.012');
  assert.equal(metrics['ChatGPT 套餐请求'],'1');
});

test('unrecognized and missing billing are never priced in CNY', () => {
  const turns = [{usageReceipts:[receipt('future'),receipt(undefined,'legacy')]}];
  const sum = summarizeUsage(turns);
  assert.equal(sum.unknownReports,2);
  assert.equal(sum.missing,true);
  assert.equal(sum.deepSeekReports,0);
  assert.equal(sum.nanoYuan,0);
  const result = usageDisplay(turns);
  assert.equal(result.cost,'—');
  assert.equal(Object.fromEntries(result.metrics)['未识别计费来源'],'2 次');
});

test('Gemini-only histories have no Terra or DeepSeek charges and report missing prices', () => {
  const row = receipt('gemini_api');
  const turns = [{usageReceipts:[row]}];
  assert.equal(usageDisplay(turns).cost,'$0.320');
  assert.doesNotMatch(JSON.stringify(usageDisplay(turns)),/Terra|DeepSeek|¥/);
  delete row.nanoUsd;
  assert.equal(usageDisplay(turns).cost,'—');
  assert.equal(summarizeUsage(turns).missing,true);
});
