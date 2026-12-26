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
 if(r.status==401){if(!ck)signedOut();throw 'key';}
 return r;}
// a list that nobody has chosen from says so: the first place in it would get help that is needed elsewhere
function chosen(id,text){if(v(id))return true;say(text,false);document.getElementById(id).focus();return false;}
function empty(...ids){ids.forEach(id=>{const x=document.getElementById(id);if(x.type==='checkbox')x.checked=false;else x.value='';});}
// Nobody has used this page for a while. It opens nothing any more, but it still says that there is an SOS, and where.
let out=false;
function signedOut(){if(out)return;out=true;document.querySelector('main').style.display='none';watch();setInterval(watch,3000);}
async function watch(){const box=document.getElementById('banner');try{
 const r=await cwFetch('/api/watch',{headers:{'X-Background':'1'}},8);
 if(r.status==401){location.href='/classic?msg='+encodeURIComponent('Your session has ended. Please sign in again.');return;}
 const w=await r.json(),words={SOS:'SOS',PROPOSAL:'EVACUATION PROPOSED',EVACUATION:'EVACUATION'};
 cwPut(box,w.open.map(o=>`<div class='b-sup'>${words[o.kind]}: ${e(o.where)} (since ${e(o.since)})</div>`).join('')
  +"<div class='b-rev'>Nobody has used this page for a while. <a href='/classic'>Sign in again</a> to go on. An SOS is still shown here.</div>");
}catch(x){box.innerHTML="<div class='b-evac'>THE SERVER IS NOT ANSWERING. An SOS would not be shown here.</div>";}}
function ctl(path,data,after){data.officer=off.value;return cwSingle(path+JSON.stringify(data),()=>send(path,data,after));}
async function send(path,data,after){data.once=cwOnce();if(ck)data.key=K();
 // sent up to three times: with the same number the server does it once, also if only its answer was lost
 for(let n=1;;n++)try{
  const r=await cwFetch(path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams(data)},12);
  let j;try{j=await r.json();}catch(x){j={message:'HTTP '+r.status};}say(j.message,j.ok);if(j.ok&&after)after();break;
 }catch(lost){if(n==3){say('NOT CONFIRMED: the server does not answer. Look whether it was done before you repeat it.',false);break;}say('No answer yet: trying again...',null);}
 load();}
// that a danger is over counts only for what was on the page at the first press: a second fire may be reported meanwhile
function sure(b,question,follows,path,data,after){const r=cwSure(b,question,got&&got.s.dangerState);
 if(r){data.seen=r.seen;ctl(path,data,after);}else if(follows)say(follows,null);}
function review(id,ok){ctl('/api/review',{id:id,decision:ok?'confirm':'false'});}
document.addEventListener('click',ev=>{const b=ev.target.closest('[data-act]');if(!b)return;
 switch(b.dataset.act){
  case 'checkin':ctl('/api/checkin',{});break;
  case 'automation':ctl('/api/automation',{on:autoOn?0:1});break;
  case 'sos':if(chosen('sosArea','Choose where help is needed.'))ctl('/api/sos',{area:v('sosArea'),text:v('sosText')},()=>empty('sosArea','sosText'));break;
  case 'evacuate':if(chosen('zone','Choose what is to be evacuated.')&&cwSure(b,'Press again: evacuate '+v('zone')))ctl('/api/evacuate',{zone:v('zone'),danger:v('evDanger')},()=>empty('evDanger'));break;
  case 'block':if(chosen('blArea','Choose the place that is blocked.'))ctl('/api/blocked',{area:v('blArea'),to:v('blTo'),why:v('blWhy'),danger:document.getElementById('blDanger').checked?1:0},()=>empty('blArea','blTo','blWhy','blDanger'));break;
  // the first press says what follows
  case 'unblock':if(chosen('blArea','Choose the place to open again.')){
   const d=got&&got.s.dangers.find(d=>d.area===v('blArea')&&d.to===v('blTo'));
   sure(b,'Press again: lead people through '+v('blArea')+(v('blTo')?' - '+v('blTo'):''),d&&d.ifOpened,'/api/blocked/end',{area:v('blArea'),to:v('blTo')},()=>empty('blArea','blTo'));}break;
  case 'evacuate-end':sure(b,'Press again if the danger is over',got&&got.s.ifEnded,'/api/evacuate/end',{});break;
  case 'propose-start':ctl('/api/proposal',{decision:'start',zone:b.dataset.zone});break;
  case 'propose-dismiss':{const p=got.s.proposals.find(p=>p.zone===b.dataset.zone);
   sure(b,'Press again if there is no danger',p&&p.ifDismissed,'/api/proposal',{decision:'dismiss',zone:b.dataset.zone});}break;
  case 'broadcast':ctl('/api/broadcast',{text:v('bc')});break;
  case 'confirm':review(b.dataset.id,true);break;
  case 'false':review(b.dataset.id,false);break;
  case 'go-in':{const i=got.i.find(i=>i.id==b.dataset.id),r=cwSure(b,'Press again: send in',i&&i.stopped);
   if(r)ctl('/api/stopped',{id:b.dataset.id,decision:'go',seen:r.seen});}break;
  case 'call-back':ctl('/api/stopped',{id:b.dataset.id,decision:'back'});break;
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
if(s.dangers.length)b+=`<div class='b-sup'>Nobody is led through: ${s.dangers.map(d=>e(d.area+(d.to?' - '+d.to:'')+' ('+d.why+')')).join(', ')}</div>`;
if(s.overdue)b+=`<div class='b-sup'>SECURITY OFFICER CHECK-IN NEEDED (${e(s.officer)})</div>`;
if(s.review.length)b+=`<div class='b-rev'>${s.review.length} automatic dispatch(es) waiting for officer review</div>`;
cwPut(document.getElementById('banner'),b);
cwPut(document.getElementById('review'),i.filter(x=>x.stopped).map(x=>`<div><b>${e(x.unit)} waits before ${e(x.area)}</b> (I${x.id})<br><span class='srv'>${e(x.stopped)}</span><div class='row'><button class='sos' data-act='go-in' data-id='${x.id}'>Send it in</button><button data-act='call-back' data-id='${x.id}'>Call it back</button></div></div>`).join('')
+i.filter(x=>x.nobody).map(x=>`<div><b>I${x.id} ${e(x.label)} at ${e(x.area)}: NOBODY IS SENT</b><br><span class='srv'>${e(x.nobody)}</span></div>`).join('')
+s.review.map(x=>`<div>I${x.id} at ${e(x.area)} -> ${e(x.unit||'queued')}<br><small>${e(x.details)}</small><div class='row'><button data-act='confirm' data-id='${x.id}'>Confirm</button><button data-act='false' data-id='${x.id}'>False alarm</button></div></div>`).join(''));
document.getElementById('plan').textContent=s.plan.length?'Evacuation plan:\n'+s.plan.join('\n'):'';
document.getElementById('alerts').textContent=l.map(x=>x.time.substring(11,16)+'  '+x.kind+'  '+x.text).join('\n');
}
load();setInterval(()=>{if(!out)load();},3000);
