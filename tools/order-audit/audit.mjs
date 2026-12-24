import {pages,reconcile,measures,shortlist} from './returns.mjs';
// Node.js 22+. Single-store, read-only FBS/rFBS posting audit.
import { readFile, writeFile } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { homedir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { setTimeout as pause } from 'node:timers/promises';

const day = 86400000;
const msk = 3 * 3600000;
export function parseModels(raw) {
  const codes = (raw ?? '').toUpperCase().split(',').map(x=>x.trim());
  requireValid(codes.every(x=>/^[A-Z0-9]+(-[A-Z0-9]+)*$/.test(x)) &&
    new Set(codes).size===codes.length,'Specify unique comma-separated model codes');
  return codes.sort((a,b)=>b.length-a.length);
}
function requireValid(ok, message) {
  if (!ok) throw new Error(message);
}

export function selectStore(raw, name) {
  let stores;
  try { stores = JSON.parse(raw); } catch { throw new Error('Missing or invalid OZON_STORES_JSON'); }
  requireValid(Array.isArray(stores) && name?.trim(), 'Specify one store');
  const matches = stores.filter(s => s?.name?.trim() === name.trim());
  requireValid(matches.length === 1, 'Store missing or ambiguous');
  const s = matches[0];
  requireValid(String(s.clientId ?? '').trim() && s.apiKey?.trim(), 'Missing credentials');
  return s;
}

export function windows(last) {
  const midnight = d => Date.parse(d + 'T00:00:00+03:00');
  const end = midnight(last) + day;
  requireValid(/^\d{4}-\d{2}-\d{2}$/.test(last) && Number.isFinite(end) &&
    new Date(end-day+msk).toISOString().slice(0,10) === last && end <= Date.now(),
    'Use a completed Moscow date YYYY-MM-DD');
  const year = last.slice(0,4);
  const start = midnight(year + '-01-01');
  const spans = [['YTD',start,end], ['Mar-Jun',midnight(year+'-03-01'),
    Math.min(end,midnight(year+'-07-01'))], ['28d',end-28*day,end]];
  return spans.filter(([,a,b])=>a<b);
}

export function classify(offer, models) {
  // Prefer the complete model immediately after the first segment.
  // Also accept legacy unprefixed offers. Never search inside color/size.
  const key = offer.trim().toUpperCase();
  const pos = key.indexOf('-');
  if (pos <= 0) return null;
  const parts = [key.slice(pos+1), key];
  for (const part of parts) {
    const model = models.find(m=>part.startsWith(m+'-'));
    if (!model) continue;
    const match = /^(.+?)-(\d+(?:-\d+)?[MY]?)$/.exec(part.slice(model.length+1));
    if (match && !match[1].split('-').some(x=>!x.trim())) {
      return {model, color:match[1].trim(), size:match[2]};
    }
    return null;
  }
  return null;
}

export async function collect(spans, request) {
  const start = Math.min(...spans.map(s=>s[1]));
  const end = Math.max(...spans.map(s=>s[2]));
  const iso = t=>new Date(t).toISOString();
  const postings = new Map();
  // Overlap boundaries, then apply half-open dates locally.
  for (let from=start; from<end; from+=28*day) {
    let cursor = '';
    const seen = new Set();
    for (;;) {
      const response = await request({filter:{since:iso(from-1000),to:iso(Math.min(end,from+28*day))},
        sort_dir:'ASC',limit:100,cursor});
      const page = response?.result ?? response;
      requireValid(Array.isArray(page?.postings) && typeof page.has_next==='boolean','Invalid FBS page');
      for (const p of page.postings) {
        const ts = Date.parse(p.in_process_at);
        requireValid(Number.isFinite(ts) && p.posting_number && p.status && p.products?.length,
          'Incomplete posting. Audit stopped.');
        if(ts<start || ts>=end) continue;
        const items = p.products.map(item=>{
          const qty = Number(item.quantity);
          requireValid(item.offer_id?.trim() && Number.isSafeInteger(qty) && qty>0,'Invalid product line');
          return [item.offer_id.trim(),qty];
        }).sort();
        const skus=Object.fromEntries(p.products.filter(i=>i.sku).map(i=>[String(i.sku),i.offer_id.trim()]));
        const row = {ts, skus, status:p.status, order:p.order_number, parent:p.parent_posting_number, items};
        const old = postings.get(p.posting_number);
        requireValid(!old || JSON.stringify(old)===JSON.stringify(row),'Posting changed during scan. Retry.');
        postings.set(p.posting_number,row);
      }
      if(!page.has_next) break;
      requireValid(page.cursor && !seen.has(page.cursor) && page.postings.length,'Broken pagination');
      seen.add(page.cursor);
      cursor = page.cursor;
    }
  }
  return postings;
}

export function profileFor(raw, name) {
  if (!raw) return null;
  let config;
  try { config = JSON.parse(raw); } catch { throw new Error('Invalid audit profile JSON'); }
  requireValid(config && typeof config.store==='string' && config.store.trim() &&
    config.prefixes && typeof config.prefixes==='object' && !Array.isArray(config.prefixes),
    'Invalid audit profile');
  return name?.trim()===config.store.trim() ? config : null;
}

function ageFor(offer, model, profile) {
  const code=offer.trim().toUpperCase();
  const prefix=code.split('-')[0];
  if (!code.startsWith(prefix+'-'+model+'-')) return '未分类';
  const key=prefix+'-'+model;
  const overrides=profile.overrides ?? {};
  const label=Object.hasOwn(overrides,key) ? overrides[key] :
    Object.hasOwn(profile.prefixes,prefix) ? profile.prefixes[prefix] : null;
  return typeof label==='string' && label.trim() ? label.trim() : '未分类';
}

export function report(postings, spans, models, storeName, rawProfile) {
  const profile=profileFor(rawProfile,storeName);
  const levels=['model','color','size','sku'];
  if(profile) levels.push('age');
  const parents = new Set([...postings.values()].map(p=>p.parent).filter(Boolean));
  const unmatched = new Set();
  const rows=[];
  for(const [period,start,end] of spans) {
    const groups = new Map();
    for (const [id,p] of postings) {
      if (p.ts<start || p.ts>=end || parents.has(id)) continue;
      for (const [offer,qty] of p.items) {
        const variant=classify(offer, models);
        if(!variant) {
          if(models.some(m=>offer.toUpperCase().includes(m))) unmatched.add(offer);
          continue;
        }
        requireValid(p.order,'Order number missing');
        const age=profile ? ageFor(offer,variant.model,profile) : undefined;
        for (const level of levels) {
          const key=level==='age' ? JSON.stringify(['age',age]) : level==='model' ? variant.model :
            JSON.stringify([level,variant.model,level==='sku'?offer:variant[level]]);
          if(!groups.has(key)) groups.set(key,{period,level,
            ...(level==='age'?{age}:{model:variant.model}),
            ...(level==='sku' && profile ? {age}:{}),
            ...(level==='sku'?{offer,color:variant.color,size:variant.size}:{}),
            ...(level==='color'||level==='size'?{[level]:variant[level]}:{}),
            orders:new Set(), parcels:new Set(),units:0, delivered:0,cancelled:0,other:0});
          const g=groups.get(key);
          g.orders.add(p.order);
          g.parcels.add(id);
          g.units+=qty;
          const line=p.lines?.get(offer);
          if(line) for(const k of measures) g[k]=(g[k]??0)+line[k];
          g[p.status==='delivered'?'delivered':p.status==='cancelled'?'cancelled':'other']+=qty;
        }
      }
    }
    for(const g of groups.values()) rows.push({...g,orders:g.orders.size,parcels:g.parcels.size});
    for(const model of models) if(!groups.has(model)) rows.push({period,level:'model',model,note:'no matching rows'});
  }
  return {rows,unmatched:[...unmatched],excludedParents:[...parents].filter(id=>postings.has(id)).length};
}

export async function audit(name,last,list) {
  const models=parseModels(list);
  const spans=windows(last);
  const store=selectStore(process.env.OZON_STORES_JSON,name);
  let rawProfile=process.env.OZON_AUDIT_PROFILE_JSON;
  if(!rawProfile) {
    try { rawProfile=await readFile(new URL('./audit.private.json',import.meta.url),'utf8'); }
    catch(e) { if(e.code!=='ENOENT') throw e; }
  }
  const profile=profileFor(rawProfile,store.name);
  const request=path=>async payload=>{
    for(let attempt=0;attempt<5;attempt++) {
      await pause(250*2**attempt);
      const res=await fetch('https://api-seller.ozon.ru'+path,{
        method:'POST',redirect:'error',signal:AbortSignal.timeout(30000),
        headers:{'Client-Id':String(store.clientId).trim(),'Api-Key':store.apiKey.trim(),
          'Content-Type':'application/json'},body:JSON.stringify(payload)});
      if(res.ok) return res.json().catch(()=>{throw new Error('Invalid JSON response')});
      if(res.status!==429 && res.status<500) throw new Error('Seller API HTTP '+res.status);
    }
    throw new Error('API unavailable. No report written.');
  };
  const data=await collect(spans,request('/v4/posting/fbs/list'));
  const returns=await pages(request('/v1/returns/list'));
  const applications=await pages(request('/v2/returns/rfbs/list'),true);
  const diagnostics=reconcile(data,returns,applications);
  const output={diagnostics,store:name,extractedAt:new Date().toISOString(),dateBasis:'in_process_at Europe/Moscow',
    periods:spans.map(([period,a,b])=>({period,from:new Date(a+msk).toISOString().slice(0,10),
      through:new Date(b+msk-day).toISOString().slice(0,10)})),...(profile?{category:profile.category}:{}),...report(data,spans,models,store.name,rawProfile)};
  const covered=new Set(output.rows.filter(r=>r.level==='model' &&
    (r.full||r.partial||r.client||r.before)).map(r=>r.period));
  output.ranking=output.unmatched.length || !returns.length ? [] :
    shortlist(output.rows.filter(r=>covered.has(r.period)),diagnostics,profile?.economics);
  output.returnSourceEmpty=!returns.length;
  return output;
}

async function main() {
  const output=await audit(...process.argv.slice(2));
  const last=process.argv[3];
  const path=join(homedir(),'ozon-audit-'+last+'-'+Date.now()+'.json');
  await writeFile(path,JSON.stringify(output,null,2),{flag:'wx',mode:0o600});
  console.log('Report saved in home directory:',path);
}
if(process.argv[1] && import.meta.url===pathToFileURL(resolve(process.argv[1])).href)
  main().catch(e=>{ console.error(e.message); process.exitCode=1; });
