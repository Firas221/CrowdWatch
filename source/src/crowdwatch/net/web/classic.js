const say=(text,ok)=>cwSay(document.getElementById('msg'),text,ok);
const msg=new URLSearchParams(location.search).get('msg');if(msg)say(msg);
const e=s=>String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const v=id=>document.getElementById(id).value;let autoOn=true;
const off=document.getElementById('officer');off.value=localStorage.getItem('cwOfficer')||'';off.onchange=()=>localStorage.setItem('cwOfficer',off.value);
const ck=document.getElementById('ckey');if(ck){ck.value=localStorage.getItem('cwKey')||'';ck.onchange=()=>{localStorage.setItem('cwKey',ck.value);load();};}
const K=()=>ck?ck.value:'';
let touched=true;['pointerdown','keydown','wheel','touchstart'].forEach(t=>document.addEventListener(t,()=>touched=true,{capture:true,passive:true}));
function H(){const h={'X-Api-Key':K()};if(!touched)h['X-Background']='1';touched=false;return {headers:h};}
async function get(p){const r=await cwFetch(p,H(),8);
 if(r.status==401){if(!ck)location.href='/classic?msg='+encodeURIComponent('Your session has ended (it ends after a while without activity). Please sign in again.');throw 'key';}
 return r;}
function ctl(path,data){data.officer=off.value;return cwSingle(path+JSON.stringify(data),()=>send(path,data));}
async function send(path,data){data.once=cwOnce();if(ck)data.key=K();
 // sent up to three times: with the same number the server does it once, also if only its answer was lost
 for(let n=1;;n++)try{
  const r=await cwFetch(path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams(data)},12);
  let j;try{j=await r.json();}catch(x){j={message:'HTTP '+r.status};}say(j.message,j.ok);break;
 }catch(lost){if(n==3){say('NOT CONFIRMED: the server does not answer. Look whether it was done before you repeat it.',false);break;}say('No answer yet: trying again...',null);}
 load();}
function review(id,ok){ctl('/api/review',{id:id,decision:ok?'confirm':'false'});}
document.addEventListener('click',ev=>{const b=ev.target.closest('[data-act]');if(!b)return;
 switch(b.dataset.act){
  case 'checkin':ctl('/api/checkin',{});break;
  case 'automation':ctl('/api/automation',{on:autoOn?0:1});break;
  case 'sos':ctl('/api/sos',{area:v('sosArea'),text:v('sosText')});break;
  case 'evacuate':if(cwSure(b,'Press again: evacuate '+v('zone')))ctl('/api/evacuate',{zone:v('zone')});break;
  case 'evacuate-end':ctl('/api/evacuate/end',{});break;
  case 'propose-start':ctl('/api/proposal',{decision:'start',zone:b.dataset.zone});break;
  case 'propose-dismiss':ctl('/api/proposal',{decision:'dismiss',zone:b.dataset.zone});break;
  case 'broadcast':ctl('/api/broadcast',{text:v('bc')});break;
  case 'confirm':review(b.dataset.id,true);break;
  case 'false':review(b.dataset.id,false);break;
 }});
let loading=false,seen='',got;
async function load(){if(loading)return;loading=true;try{
const json=async p=>(await get(p)).json();
got={summary:await (await get('/api/summary')).text(),a:await json('/api/areas'),i:await json('/api/incidents'),s:await json('/api/status'),l:await json('/api/alerts')};
seen=new Date().toTimeString().substring(0,5);cwDraw(draw);
}catch(err){if(err==='key')say('Enter the API key in the Control room section to see the data.');else cwDraw(lost);}
finally{loading=false;}}
function lost(){document.getElementById('banner').innerHTML=`<div class='b-evac'>THE SERVER IS NOT ANSWERING${seen?'. The figures below are from '+seen:''}. Trying again.</div>`;}
function draw(){const {summary,a,i,s,l}=got;
document.getElementById('summary').textContent=summary;
document.getElementById('areas').innerHTML=a.map(x=>`<tr class='${e(x.level)}'><td>${e(x.id)}</td><td>${e(x.name)}</td><td>${x.occupancy}/${x.capacity}</td><td>${x.percent}</td><td>${e(x.level)}</td><td>${x.ratePerMinute>0?'+':''}${x.ratePerMinute}</td><td>${x.minutesToCritical>0?x.minutesToCritical+' min':(x.minutesToCritical==0?'now':'-')}</td></tr>`).join('');
document.getElementById('incidents').innerHTML=i.map(x=>`<tr><td>I${x.id}</td><td>${e(x.priority)}</td><td>${e(x.category)}</td><td>${e(x.area)}</td><td>${e(x.status)}</td><td>${e(x.unit||'-')}</td><td>${x.minutesOpen}</td></tr>`).join('');
autoOn=s.automation;
document.getElementById('auto').textContent='Automation: '+(s.automation?'ON (switch off)':'OFF (switch on)');
let b='';if(s.notSaved)b+=`<div class='b-sup'>NOT SAVED: ${e(s.notSaved)}</div>`;
b+=s.proposals.map(p=>`<div class='b-sup'>EVACUATION PROPOSED for ${e(p.zone)}: ${e(p.reason)} <button data-act='propose-start' data-zone='${e(p.zone)}'>${s.evacuation?'Extend the evacuation':'Start evacuation'}</button> <button data-act='propose-dismiss' data-zone='${e(p.zone)}'>Dismiss</button></div>`).join('');
if(s.evacuation)b+=`<div class='b-evac'>EVACUATION IN PROGRESS: ${e(s.evacuation)}</div>`;
if(s.overdue)b+=`<div class='b-sup'>SECURITY OFFICER CHECK-IN NEEDED (${e(s.officer)})</div>`;
if(s.review.length)b+=`<div class='b-rev'>${s.review.length} automatic dispatch(es) waiting for officer review</div>`;
cwPut(document.getElementById('banner'),b);
cwPut(document.getElementById('review'),s.review.map(x=>`<div>I${x.id} at ${e(x.area)} -> ${e(x.unit||'queued')}<br><small>${e(x.details)}</small><div class='row'><button data-act='confirm' data-id='${x.id}'>Confirm</button><button data-act='false' data-id='${x.id}'>False alarm</button></div></div>`).join(''));
document.getElementById('plan').textContent=s.plan.length?'Evacuation plan:\n'+s.plan.join('\n'):'';
document.getElementById('alerts').textContent=l.map(x=>x.time.substring(11,16)+'  '+x.kind+'  '+x.text).join('\n');
}
load();setInterval(load,3000);
