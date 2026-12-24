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
