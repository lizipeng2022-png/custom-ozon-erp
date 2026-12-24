import test from 'node:test';
import assert from 'node:assert/strict';
import {selectStore, classify as parse, parseModels, collect, report, windows} from './audit.mjs';

const models=parseModels('XXP-0001,BT0001,BT000YZ,BX088,N1234');
const classify = offer=>parse(offer,models);
test('isolate a unique store',()=>{
  const s={name:'A',apiKey:'example',clientId:'1'};
  assert.equal(selectStore(JSON.stringify([s,{name:'B'}]),'A').name,'A');
  assert.throws(()=>selectStore(JSON.stringify([s,s]),'A'));
  assert.throws(()=>selectStore(JSON.stringify([s]),'B'));
});
test('model boundaries and infant size',()=>{
  assert.equal(classify('1D-XXP-0001-white-9Y').model,'XXP-0001');
  assert.equal(classify('1Z-BT0001-blue-9Y').model,'BT0001');
  assert.equal(classify('1X-BT000YZ-white-9-12M').size,'9-12M');
  assert.equal(classify('1-BX088-White-9Y').color,'WHITE');
  assert.equal(classify('1Z-BT00010-white-9Y'),null);
  assert.equal(classify('1Z-BB000-white-130'),null);
});
test('Moscow date and year boundaries',()=>{
  const spans=windows('2024-03-01');
  assert.equal(new Date(spans[1][1]).toISOString(),'2024-02-29T21:00:00.000Z');
  assert.equal(windows('2024-01-01').length,2);
  assert.throws(()=>windows('2024-02-30'));
});
const ts='2024-02-29T21:00:00Z';
const spans=[['day',Date.parse(ts),Date.parse(ts)+86400000]];
const p={posting_number:'a',order_number:'x',status:'delivered',in_process_at:ts,
  products:[{offer_id:'1Z-N1234-white-140',quantity:2}]};
test('overlap, split, multiple items, cancellation and cutoff',async()=>{
  const data=await collect(spans,async ({cursor})=>cursor?
    {postings:[p,{...p,posting_number:'b',status:'cancelled',parent_posting_number:'a'},
    {...p,posting_number:'c',parent_posting_number:'a'},
    {...p,posting_number:'d',in_process_at:'2024-03-01T21:00:00Z'}],has_next:false}:
    {result:{postings:[p],has_next:true,cursor:'next'}});
  const r=report(data,spans,models);
  assert.equal(r.excludedParents,1);
  const g=r.rows.find(x=>x.model==='N1234' && x.level==='model');
  assert.deepEqual([g.orders,g.parcels,g.units,g.delivered,g.cancelled],[1,2,4,2,2]);
  assert.ok(r.rows.find(x=>x.model==='BT0001').note);
});
test('reject partial responses and unstable scans',async()=>{
  await assert.rejects(collect(spans,async()=>({postings:[]})));
  await assert.rejects(collect(spans,async()=>({postings:[p],has_next:true,cursor:'x'})));
  await assert.rejects(collect(spans,async()=>({postings:[p,{...p,status:'cancelled'}],has_next:false})));
});

test('variable prefix, ranges, compound color, legacy and invalid codes',()=>{
  assert.deepEqual(classify('2Q-BT0001-light-blue-9-12M'),
    {model:'BT0001',color:'LIGHT-BLUE',size:'9-12M'});
  assert.equal(classify('XXP-0001-white-2-3Y').size,'2-3Y');
  assert.equal(classify('2-Q-N1234-black-130'),null);
  assert.equal(classify('2-N1234--130'),null);
  assert.equal(classify('2-N1234-red'),null);
});
test('count each order once per level, flag exceptions',()=>{
  const items=[['2Q-N1234-white-140',2],['1Z-N1234-White-130',1],
    ['1Z-N1234-red-130',1],['1Z-N1234-red',2]];
  const data=new Map([['a',{ts:Date.parse(ts),order:'x',status:'delivered',items}]]);
  const r=report(data,spans,models);
  const rows=r.rows.filter(x=>x.model==='N1234');
  assert.equal(rows.find(x=>x.level==='model').orders,1);
  assert.equal(rows.find(x=>x.level==='color'&&x.color==='WHITE').units,3);
  assert.equal(rows.find(x=>x.level==='size'&&x.size==='130').units,2);
  assert.equal(rows.filter(x=>x.level==='sku').length,3);
  assert.deepEqual(r.unmatched,['1Z-N1234-red']);
});

test('age is store scoped, legacy overrides are exact, orders deduplicate across models',()=>{
  const config=JSON.stringify({store:'A',prefixes:{Q:'young',R:'middle',S:'older'},
    overrides:{'1-BX088':'middle'}});
  const items=[['Q-N1234-white-9-12M',1],['R-N1234-red-140',2],
    ['1-BX088-white-7Y',4],['1-N1234-white-8Y',8],['S-XXP-0001-blue-10Y',3]];
  const data=new Map([['a',{ts:Date.parse(ts),order:'x',status:'delivered',items}]]);
  const rows=report(data,spans,models,'A',config).rows;
  const ages=rows.filter(r=>r.level==='age');
  assert.deepEqual(ages.map(r=>r.units),[1,6,8,3]);
  assert.equal(ages[1].orders,1);
  assert.equal(rows.find(r=>r.level==='sku'&&r.offer===items[3][0]).age,'未分类');
  for(const other of ['B','A2',undefined])
    assert.deepEqual(report(data,spans,models,other,config),report(data,spans,models));
});
