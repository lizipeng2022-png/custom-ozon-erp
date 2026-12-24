// Reverse logistics and buyer applications are different ledgers.
function check(ok, msg) { if (!ok) throw new Error(msg); }
export async function pages(request, applications=false) {
  const records = new Map(), visited = new Set([0]);
  let last_id=0;
  for (;;) {
    const limit=100;
    const raw=await request({filter:{},limit,last_id});
    const page=raw?.result ?? raw;
    const list=page?.returns;
    const batch=Array.isArray(list) ? list :
      applications && list?.return_id ? [list] : null;
    check(batch && (applications || typeof page.has_next==='boolean'),'Invalid returns response');
    for (const r of batch) {
      const id=Number(applications?r.return_id:r.id);
      check(Number.isSafeInteger(id)&&id>0,'Invalid return ID');
      const item={posting:r.posting_number,offer:r.product?.offer_id?.trim(),
        sku:r.product?.sku==null?'':String(r.product.sku),
        qty:Number(r.product?.quantity),type:r.type,status:r.visual?.status?.sys_name,
        state:r.state?.state, money:r.state?.money_return_state_name};
      const old=records.get(id);
      check(!old || JSON.stringify(old)===JSON.stringify(item),'Conflicting return, retry');
      records.set(id,item);
    }
    if(page.has_next===false || (applications && !batch.length && !page.has_next)) break;
    check(batch.length,'Missing return page');
    const tail=batch.at(-1);
    last_id=Number(applications?tail.return_id:tail.id);
    check(!visited.has(last_id),'Repeated return page');
    visited.add(last_id);
  }
  return [...records.values()];
}

export const measures=['full','partial','client','before','unknown','applications','review','kept'];
const kinds={FullReturn:'full',PartialReturn:'partial',ClientReturn:'client',Cancellation:'before'};
export function reconcile(postings,returns,requests) {
  const parents=new Set([...postings.values()].map(p=>p.parent).filter(Boolean));
  const diagnostics={outside:0,orphan:0,split:0,invalid:0,conflicts:0};
  for(const p of postings.values()) {
    p.lines=new Map();
    for(const [offer,qty] of p.items) {
      if(!p.lines.has(offer)) p.lines.set(offer,{qty:0,...Object.fromEntries(measures.map(k=>[k,0]))});
      p.lines.get(offer).qty+=qty;
    }
    p.items=[...p.lines].map(([offer,line])=>[offer,line.qty]);
  }
  function match(r) {
    if(!r.posting) {diagnostics.orphan++;return;}
    const p=postings.get(r.posting);
    if(!p){diagnostics.outside++;return;}
    if(parents.has(r.posting)){diagnostics.split++;return;}
    const skuOffer=r.sku && p.skus?.[r.sku];
    const line=p.lines.get(skuOffer||r.offer);
    if(!line || (skuOffer && r.offer && skuOffer!==r.offer && p.lines.has(r.offer))) {
      diagnostics.orphan++;
      for(const l of p.lines.values()) l.flag=true;
      return;
    }
    return line;
  }
  for(const r of returns) {
    const line=match(r);
    if(!line) continue;
    if(!Number.isSafeInteger(r.qty)||r.qty<=0) {diagnostics.invalid++;line.flag=true;continue;}
    let kind=Object.hasOwn(kinds,r.type)?kinds[r.type]:'unknown';
    if(kind==='client' && /cancel|reject|dispute|clarification|partialcompensation/i.test(r.status||'')) kind='unknown';
    line[kind]+=r.qty;
  }
  // Application count is never added to physical return units.
  for(const r of requests) {
    const line=match(r);
    if(line) line.applications++;
  }
  for(const p of postings.values()) for(const l of p.lines.values()) {
    const loss=l.full+l.partial+l.client+l.before;
    if(loss+l.unknown>l.qty || (l.client && p.status==='cancelled')) {
      diagnostics.conflicts++;l.flag=true;
    }
    if(l.flag || l.unknown || l.applications>l.client) l.review=l.qty;
    if(p.status==='delivered' && !l.review) l.kept=l.qty-loss;
  }
  return diagnostics;
}

// Prefer high retained volume with strong conservative yield. Not accounting profit.
export function shortlist(rows,diagnostics,economics={}) {
  const result=[];
  if(diagnostics.orphan || diagnostics.split || diagnostics.invalid || diagnostics.conflicts) return result;
  for(const r of rows) {
    if(r.level!=='model'||!r.units||r.review||r.units<20||r.other/r.units>0.1||!r.kept) continue;
    const e=economics[r.model];
    let value={};
    if(e && [e.cost,e.net,e.loss].every(Number.isFinite) && e.cost>0 && e.loss>=0){
      // net excludes procurement, loss is total incremental failed-unit cost.
      const contribution=r.kept*(e.net-e.cost)-(r.units-r.kept)*e.loss;
      value={contribution:Math.round(contribution*100)/100,
        perOrdered:Math.round(contribution/r.units*100)/100};
    }
    result.push({period:r.period,model:r.model,kept:r.kept,units:r.units,...value,
      yield:r.kept/r.units,score:r.kept*r.kept/r.units});
  }
  return result.sort((a,b)=>a.period.localeCompare(b.period)||(a.contribution!=null && b.contribution!=null ? b.contribution-a.contribution :
      Number(b.contribution!=null)-Number(a.contribution!=null)) || b.score-a.score||a.model.localeCompare(b.model));
}
