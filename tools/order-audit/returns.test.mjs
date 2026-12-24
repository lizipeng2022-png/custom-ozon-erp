import test from 'node:test';
import assert from 'node:assert/strict';
import {audit,report} from './audit.mjs';
import {pages,reconcile,shortlist} from './returns.mjs';
import {table} from './publish.mjs';

const offer='X-N1234-blue-140';
function fixture(status='delivered'){
  return new Map([['parcel',{ts:1,order:'test',status,items:[[offer,2],[offer,1]],skus:{123:offer}}]]);
}
function calc(status,returns=[],applications=[]){
  const p=fixture(status);
  const diagnostics=reconcile(p,returns,applications);
  const {rows}=report(p,[['season',0,2]],['N1234']);
  assert.ok(rows.every(r=>r.kept===rows[0].kept));
  return {...rows[0],diagnostics};
}
const reverse=(type,qty=1)=>({posting:'parcel',offer,type,qty});
test('rejection is not a second loss on an already cancelled parcel',()=>{
  const r=calc('cancelled',[reverse('FullReturn',3)]);
  assert.deepEqual([r.cancelled,r.full,r.kept],[3,3,0]);
  assert.equal(calc('cancelled').full,0);
  assert.equal(calc('cancelled',[reverse('Cancellation',3)]).before,3);
});
test('partial refusal and post-delivery return match by line; application does not double count',()=>{
  const r=calc('delivered',[reverse('PartialReturn'),{...reverse('ClientReturn'),offer:'old',sku:'123'}],
    [reverse('request')]);
  assert.deepEqual([r.units,r.partial,r.client,r.applications,r.kept],[3,1,1,1,1]);
});
test('pending, unknown, orphan, inconsistent and excessive returns are flagged',()=>{
  assert.equal(calc('delivered',[],[reverse('request')]).review,3);
  assert.equal(calc('delivered',[reverse('Unknown')]).kept,0);
  assert.equal(calc('delivered',[{...reverse('ClientReturn'),offer:'wrong'}]).diagnostics.orphan,1);
  assert.equal(calc('delivered',[reverse('FullReturn',4)]).diagnostics.conflicts,1);
  assert.equal(calc('delivered',[reverse('ClientReturn',0)]).diagnostics.invalid,1);
  assert.equal(calc('delivering').kept,0);
});
test('deduplicate return IDs, page by last ID and reject loops',async()=>{
  const r={id:1,posting_number:'parcel',product:{offer_id:offer,quantity:1}};
  const data=await pages(async q=>q.last_id===0?{returns:[r],has_next:true}:
    {returns:[r,{...r,id:2}],has_next:false});
  assert.equal(data.length,2);
  await assert.rejects(pages(async()=>({returns:[r],has_next:true})));
  assert.equal((await pages(async q=>({returns:q.last_id?[]:[{...r,return_id:3}]}),true)).length,1);
});
test('shortlist excludes small and uncertain samples',()=>{
  const a={period:'test',level:'model',model:'A',kept:32,units:40,other:0,review:0};
  const rows=[a,{...a,model:'B',kept:30},{...a,units:10,kept:10},{...a,review:1}];
  assert.deepEqual(shortlist(rows,{}).map(x=>x.model),['A','B']);
  assert.deepEqual(shortlist(rows,{conflicts:1}),[]);
});
test('synthetic store through all three endpoints to safe sheet rows',async t=>{
  const env={OZON_STORES_JSON:JSON.stringify([{name:'Demo',clientId:'10',apiKey:'test'}]),
    OZON_AUDIT_PROFILE_JSON:JSON.stringify({store:'Demo',prefixes:{X:'age1'}})};
  for(const [k,v] of Object.entries(env)){
    const old=process.env[k];process.env[k]=v;
    t.after(()=>{if(old===undefined)delete process.env[k];else process.env[k]=old;});
  }
  const posting={posting_number:'private-number',order_number:'private-order',status:'delivered',
    products:[{offer_id:offer,quantity:25,sku:123}],in_process_at:'2024-03-03T10:00:00Z'};
  const r={id:55,type:'ClientReturn',posting_number:posting.posting_number,
    product:{offer_id:offer,sku:123,quantity:2},client_name:'not-for-export'};
  t.mock.method(globalThis,'fetch',async(url,init)=>{
    assert.equal(init.headers['Client-Id'],'10');
    if(url.endsWith('/fbs/list'))return Response.json({postings:[posting],has_next:false});
    if(url.endsWith('/v1/returns/list'))return Response.json({returns:[r],has_next:false});
    assert.ok(url.endsWith('/v2/returns/rfbs/list'));
    return Response.json({returns:[]});
  });
  const result=await audit('Demo','2024-03-20','N1234');
  assert.equal(result.ranking.length,3);
  assert.ok(result.ranking.every(r=>r.kept===23));
  const cells=JSON.stringify(table(result));
  assert.ok(!/private-number|private-order|not-for-export|formulaValue/.test(cells));
});

test('scenario contribution uses net retained receipts and failed unit costs, no imputation',()=>{
  const a={period:'season',level:'model',model:'A',kept:30,units:40,other:0,review:0};
  const result=shortlist([a,{...a,model:'B',kept:31},{...a,model:'C'}],{},
    {A:{net:80,cost:40,loss:8},B:{net:60,cost:50,loss:20}});
  assert.deepEqual(result.map(r=>r.contribution),[1120,130,undefined]);
});
