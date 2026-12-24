import {sign,randomInt} from 'node:crypto';
import {pathToFileURL} from 'node:url';
import {resolve} from 'node:path';
import {audit} from './audit.mjs';

async function post(url,options) {
  const r=await fetch(url,{...options,method:'POST',redirect:'error',signal:AbortSignal.timeout(60000)});
  if(!r.ok) throw new Error('Google HTTP '+r.status);
  return r.json();
}

async function token(credentials) {
  const enc=x=>Buffer.from(JSON.stringify(x)).toString('base64url');
  const iat=Math.floor(Date.now()/1000);
  const aud='https://oauth2.googleapis.com/token';
  const head=enc({alg:'RS256',typ:'JWT'});
  const body=enc({iss:credentials.client_email,scope:'https://www.googleapis.com/auth/spreadsheets',
    aud,iat,exp:iat+1800});
  const text=head+'.'+body;
  const assertion=text+'.'+sign('RSA-SHA256',Buffer.from(text),credentials.private_key).toString('base64url');
  const result=await post(aud,{body:new URLSearchParams({
    grant_type:'urn:ietf:params:oauth:grant-type:jwt-bearer',assertion})});
  if(!result.access_token) throw new Error('Missing token');
  return result.access_token;
}

export function table(data) {
  const rows=[
    ['单店货件统计',data.store,'提取时间 UTC',data.extractedAt,'按处理日归组，莫斯科时间'],
    ['数据检查',data.returnSourceEmpty?'退货源为空，暂停排名':'退货源非空，需核实覆盖范围',
      '未匹配货号',data.unmatched.length,'无法匹配售后',data.diagnostics.orphan,
      '父件售后',data.diagnostics.split,'异常数量',data.diagnostics.invalid,
      '冲突行',data.diagnostics.conflicts,'未匹配本期货件的售后记录',data.diagnostics.outside],
    ...data.periods.map(p=>[p.period,p.from,p.through]),
    ['选品初筛','款号','暂留件数','下单件数','暂留占比%','暂留件数 × 暂留占比','模拟贡献（元）','每下单件（元）'],
    ...data.ranking.map(r=>[r.period,r.model,r.kept,r.units,Math.round(r.yield*10000)/100,Math.round(r.score*100)/100,r.contribution,r.perOrdered]),
    ['各层级不可相加','拒收等明细与货件状态可能重叠','申请按单计，未重复扣减','待核行不计入暂留'],
    ['期间','层级','年龄段','款号','颜色','尺码','货号','订单','货件','下单件数','送达状态','取消状态',
     '其他状态','整单拒收件','部分拒收件','签收后退货件','交付前取消记录件','未知逆向件','rFBS申请单','待核件','暂留件','备注'],
    ...data.rows.map(r=>[r.period,r.level,r.age,r.model,r.color,r.size,r.offer,r.orders,r.parcels,
      r.units,r.delivered,r.cancelled,r.other,r.full,r.partial,r.client,r.before,r.unknown,r.applications,
      r.review,r.kept,r.note]),
    ...data.unmatched.map(id=>['待核货号',id])
  ];
  return rows.map(row=>({values:row.map(value=>({userEnteredValue:typeof value==='number'?
    {numberValue:value}:{stringValue:String(value??'')}}))}));
}

async function main(){
  const profile=JSON.parse(process.env.OZON_AUDIT_PROFILE_JSON);
  const {sheetId,store,models}=profile;
  if(!/^[A-Za-z0-9_-]{20,}$/.test(sheetId??'') || !Array.isArray(models)||!models.length)
    throw new Error('Missing profile fields');
  const last=process.env.THROUGH||new Date(Date.now()-21*3600000).toISOString().slice(0,10);
  const data=await audit(store,last,models.join(','));
  const rows=table(data);
  const id=randomInt(1,2147483647);
  const title='GRS_'+last+'_'+id;
  const requests=[{addSheet:{properties:{sheetId:id,title,gridProperties:{
    rowCount:Math.max(rows.length,100),columnCount:22,frozenRowCount:2}}}},
    {updateCells:{start:{sheetId:id,rowIndex:0,columnIndex:0},rows,fields:'userEnteredValue'}}];
  const bearer=await token(JSON.parse(process.env.GOOGLE_CREDENTIALS_JSON));
  await post('https://sheets.googleapis.com/v4/spreadsheets/'+sheetId+':batchUpdate',{
    headers:{Authorization:'Bearer '+bearer,'Content-Type':'application/json'},body:JSON.stringify({requests})});
  console.log('Private audit sheet created.');
}
if(process.argv[1] && import.meta.url===pathToFileURL(resolve(process.argv[1])).href)
  main().catch(e=>{
    const safe=/^(Google HTTP |Seller API HTTP )\d+$/.test(e.message)?e.message:
      'Check audit profile, API permissions, pagination, data consistency and sheet access.';
    console.error('Audit failed. '+safe);
    process.exitCode=1;
  });
