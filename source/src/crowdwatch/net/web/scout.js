let unit=localStorage.getItem('cwUnit'),key=localStorage.getItem('cwKey')||'',task=null,seen=localStorage.getItem('cwSeen')||'';
const $=id=>document.getElementById(id);
const T=s=>window.cwT?cwT(s):s;
const say=(text,ok,about)=>cwSay($('out'),text,ok,about);
function start(){unit=$('uid').value.trim().toUpperCase();if(!unit)return;localStorage.setItem('cwUnit',unit);
 if($('key')){key=$('key').value;localStorage.setItem('cwKey',key);}show();}
function show(){$('setup').style.display='none';$('main').style.display='block';$('who').textContent='Unit '+unit;loadMap().then(poll);setInterval(poll,3000);setInterval(connection,2000);send();awake();}
// a phone that sleeps hears no order: the screen stays on, where the browser allows it (over HTTPS)
function awake(){try{navigator.wakeLock&&navigator.wakeLock.request('screen').catch(()=>{});}catch(e){}}
document.addEventListener('visibilitychange',()=>{if(!document.hidden&&$('main').style.display==='block'){awake();poll();}});
function alarm(){try{navigator.vibrate&&navigator.vibrate([400,150,400,150,400]);const c=new AudioContext(),o=c.createOscillator();o.frequency.value=880;o.connect(c.destination);o.start();setTimeout(()=>{o.stop();c.close()},700);}catch(e){}}
let polling=false,lastOk=Date.now(),okAt=performance.now(),warned=false,standby='';
async function poll(){if(polling)return;polling=true;try{
 const r=await cwFetch('/api/unit?id='+encodeURIComponent(unit)+(battery>=0?'&battery='+battery:''),{headers:{'X-Api-Key':key}},8);
 lastOk=Date.now();okAt=performance.now();warned=false;if(waiting.length)send();
 if(r.status==401||r.status==403){say(T('Key not accepted: tap Change unit and enter the scout key.'));return;}
 const u=await r.json();standby=u.standby||standby;
 if(!u.ok){say(u.message);return;}
 now=u;cwDraw(draw);
}catch(e){if(!e.lost)say(e.message);}finally{polling=false;connection();}}
// what the server said last, on the page; also the task the buttons are about is the one that is shown
let now;
function draw(){const u=now;
 $('who').textContent=u.id+' - '+u.name;$('state').textContent=T(u.status)+' @ '+u.area;
 task=u.task;const t=$('task');
 if(task){t.className=task.priority;t.innerHTML='<b>'+(task.category=='SOS'?T('SOS')+' ':'')+'I'+task.id+' '+T(task.priority)+'</b><br>'+esc(task.label)+'<br>'+T('Where')+': <b>'+esc(task.area)+'</b> '+esc(task.areaName)
  +'<br>'+T('Route:')+' '+esc(T(task.route))+'<br>'+(task.details?T('Details:')+' <span class="'+(/^Automatic: /.test(task.details)?'srv':'no-i18n')+'" dir="auto">'+esc(task.details)+'</span><br>':'')+T('Status:')+' '+T(task.status)+(task.acknowledged?' '+T('(acknowledged)'):' - <b>'+T('PLEASE ACKNOWLEDGE')+'</b>');}
 else{t.className='none';t.textContent='No task. Stand by.';}
 $('foundTask').style.display=u.lostTask?'block':'none';
 drawMap(u);
 cwPut($('look'),(u.lookouts||[]).filter(l=>!task||l.id!=task.id).map(l=>'<div><b>LOOKOUT I'+l.id+'</b> (missing '+l.minutes+' min, last seen '+esc(l.area)+')<br><span class="no-i18n" dir="auto">'+esc(l.details)+'</span>'
  +'<button class="found" data-act="found" data-id="'+l.id+'">Found - I am with them</button></div>').join(''));
 const ev=$('evac');if(u.evacuation){ev.style.display='block';ev.textContent='EVACUATION IN PROGRESS: '+u.evacuation;}else ev.style.display='none';
 $('msgs').innerHTML=u.messages.map(m=>'<div><b>'+m.time.substring(11,16)+' '+T(m.kind)+'</b> <span class="srv" dir="auto">'+esc(m.text)+'</span></div>').join('');
 // newest first: every message since the last look counts, so a task is heard also when a note came right after it
 const mark=m=>m.time+m.kind+m.text,old=u.messages.findIndex(m=>mark(m)===seen),fresh=old<0?u.messages:u.messages.slice(0,old);
 if(fresh.length){seen=mark(fresh[0]);localStorage.setItem('cwSeen',seen);if(fresh.some(m=>/TASK|SOS|EVACUATE|REMINDER|LOOKOUT|BACKUP|MOVE|HOLD|CHECK/.test(m.kind)))alarm();}
}
const clock=t=>new Date(t).toTimeString().substring(0,5);
// said clearly, and heard: without a connection no order reaches this phone. By two clocks: one can be set back, the other
// stops while the phone sleeps
function connection(){const s=Math.max(Date.now()-lastOk,performance.now()-okAt)/1000,n=$('net');n.style.display=s>10?'block':'none';
 if(s>10)n.textContent='NO CONNECTION since '+clock(lastOk)+'. New orders do not reach this phone: listen to the radio.';
 const go=$('other');go.style.display=s>20&&/^https?:\/\//.test(standby)?'block':'none';
 if(s>20&&!warned){warned=true;alarm();}}
// the server may be gone and the standby in charge: goes on there as the same unit, with what is not sent yet. The part of an
// address after # stays in the browser, no server sees it
function other(){waiting.forEach(o=>o.handed=Date.now());keep();location.href=standby+'/scout#'+encodeURIComponent(JSON.stringify({unit,key,waiting:waiting.map(o=>({...o,handed:undefined,data:{...o.data,photo:undefined}}))}));}
// Anybody can write such a link. So only what a scout can press is taken from it, and where no key proves that it comes from
// this phone, the person is asked first.
const PRESSED=['/api/sos','/api/ack','/api/onscene','/api/resolve','/api/message','/api/position','/api/duty','/api/found','/api/foundperson'];
function arrive(){if(location.hash.length<2)return;try{const a=JSON.parse(decodeURIComponent(location.hash.substring(1)));
 history.replaceState(null,'','/scout');
 const more=(a.waiting||[]).filter(o=>PRESSED.includes(o.path)&&!waiting.some(x=>x.once===o.once)).map(o=>({once:String(o.once),path:o.path,data:{...o.data},what:String(o.what),at:Number(o.at)}));
 unit=String(a.unit);key=String(a.key||'');localStorage.setItem('cwUnit',unit);localStorage.setItem('cwKey',key);
 if(more.length&&(key||confirm(T('Not sent yet. Send it now?')+' '+more.map(o=>T(o.what)+' '+clock(o.at)).join(', '))))waiting.push(...more);keep();}catch(e){}}
const esc=s=>String(s??'').replace(/[&<>]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;'}[c]));
// What is sent from here waits in this list until the server has answered it: an SOS pressed without a connection must not
// be lost. The list is kept in the browser, so it survives a reload, and every entry has a number, so that the server does
// it once although it may arrive twice.
let waiting=[];try{waiting=JSON.parse(localStorage.getItem('cwWaiting')||'[]');}catch(e){}
function keep(){try{localStorage.setItem('cwWaiting',JSON.stringify(waiting));}catch(e){} // too large with a photo: then only while the page is open
 const late=waiting.filter(o=>o.tried);$('wait').style.display=late.length?'block':'none';
 $('waitText').textContent=late.length?'NOT SENT YET: '+late.map(o=>T(o.what)+' '+clock(o.at)).join(', ')+'. It is sent as soon as there is a connection. IF IT IS URGENT USE THE RADIO.':'';}
function post(path,data,what){
 if(path==='/api/position'||path==='/api/duty')waiting=waiting.filter(o=>o.path!==path||!o.tried); // the newest one counts
 if(waiting.some(o=>o.path===path&&JSON.stringify(o.data)===JSON.stringify(data)))return send(); // pressed again while it waits: it is one wish
 const o={once:cwOnce(),path,data,what,at:Date.now()};
 o.tried=waiting.some(x=>x.tried&&lane(x)===lane(o)); // behind one that cannot be sent: neither is this one, and the page says so
 waiting.push(o);keep();return send();}
// three lanes, so that an SOS never waits behind a photo that a bad connection holds up; each in the order it was pressed
const lane=o=>o.path==='/api/sos'?0:o.data.photo?2:1,busy=[false,false,false];
function send(){return Promise.all([0,1,2].map(sendLane)).then(()=>{if(!waiting.length)poll();});}
async function sendLane(n){if(busy[n])return;busy[n]=true;try{for(let o;(o=waiting.find(x=>lane(x)===n));){
 const age=Date.now()-o.at,b=new URLSearchParams(o.data);
 // the unit may be elsewhere by now; or the other server has this one since long
 if(o.path==='/api/position'&&age>600000||o.handed&&Date.now()-o.handed>300000){waiting=waiting.filter(x=>x!==o);keep();continue;}
 if(age>60000&&b.has('text'))b.set('text',(b.get('text').substring(0,280)+' ('+clock(o.at)+')').trim()); // when it was written
 b.set('once',o.once);if(key)b.set('key',key);
 let j;try{const r=await cwFetch(o.path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b},o.data.photo?40:10);
  if(r.status>=500||r.status===429)throw new Error('HTTP '+r.status);
  try{j=await r.json();}catch(e){j={message:'HTTP '+r.status};}}
 catch(e){waiting.forEach(x=>{if(lane(x)===n)x.tried=true;});keep();break;}
 waiting=waiting.filter(x=>x!==o);keep();say(j.message,j.ok,o.tried?T(o.what)+' '+clock(o.at):'');}}finally{busy[n]=false;}}
function act(path,what){if(path=='/api/ack')return post(path,{unit},what);if(!task){say('No task.');return;}post(path,{id:task.id},what);}
function resolve(){if(!task){say('No task.');return;}const n=prompt(T('Closing note (optional)'))??'';post('/api/resolve',{id:task.id,note:n},'Resolved');}
let layout=null,mapUrl=null;
let battery=-1;
try{navigator.getBattery&&navigator.getBattery().then(b=>{const f=()=>battery=Math.round(b.level*100);f();b.addEventListener('levelchange',f);});}catch(e){}
function fillHere(){const s=$('here');if(!layout||!layout.areas||s.options.length)return;
 layout.areas.filter(a=>!a.restricted).forEach(a=>{const o=document.createElement('option');o.value=a.id;o.textContent=a.id;s.appendChild(o);});}
function imHere(){post('/api/position',{unit,area:$('here').value},'I am here');}
function duty(on){if(!on&&!confirm(T('End your duty now?')))return;post('/api/duty',{unit,on},on?'Start duty':'End duty');}
function shrink(file){return new Promise((ok,bad)=>{const img=new Image();img.onload=()=>{const k=Math.min(1,1600/Math.max(img.width,img.height));
 const c=document.createElement('canvas');c.width=Math.round(img.width*k);c.height=Math.round(img.height*k);c.getContext('2d').drawImage(img,0,0,c.width,c.height);
 ok(c.toDataURL('image/jpeg',0.8));};img.onerror=bad;img.src=URL.createObjectURL(file);});}
async function sendMsg(){const t=$('mtext').value.trim(),f=$('mphoto').files[0];if(!t&&!f){say(T('Write a message or add a photo.'));return;}
 const data={unit,text:t};if(task)data.incident=task.id;
 try{if(f)data.photo=await shrink(f);}catch(e){say(T('The photo could not be read.'));return;}
 $('mtext').value='';$('mphoto').value='';await post('/api/message',data,'Message');}
async function loadMap(){try{const r=await cwFetch('/api/layout',{headers:{'X-Api-Key':key}},8);layout=await r.json();
 fillHere();if(layout.map&&layout.image){const b=await cwFetch('/api/map',{headers:{'X-Api-Key':key}},20);if(b.ok)mapUrl=URL.createObjectURL(await b.blob());}}catch(e){layout=null;}}
function drawMap(u){const el=$('map');if(!layout||!layout.map||!u.task){el.style.display='none';return;}
 const c={};layout.areas.forEach(p=>c[p.id]=[p.x+p.w/2,p.y+p.h/2]);
 const m=/^\[(.*)\]/.exec(u.task.route||'');const ids=m?m[1].split(' -> '):[u.area,u.task.area];
 const pts=ids.map(i=>c[i]).filter(Boolean);
 // zoom to the unit, its task and the route between them
 const keep=new Set(ids.concat([u.area,u.task.area]));let x0=1e9,y0=1e9,x1=-1e9,y1=-1e9;
 layout.areas.forEach(p=>{if(keep.has(p.id)){x0=Math.min(x0,p.x);y0=Math.min(y0,p.y);x1=Math.max(x1,p.x+p.w);y1=Math.max(y1,p.y+p.h);}});
 if(x0>x1){x0=0;y0=0;x1=layout.w;y1=layout.h;}
 const pad=Math.max(120,(x1-x0)*0.25);x0=Math.max(0,x0-pad);y0=Math.max(0,y0-pad);x1=Math.min(layout.w,x1+pad);y1=Math.min(layout.h,y1+pad);
 let s='<svg viewBox="'+x0+' '+y0+' '+(x1-x0)+' '+(y1-y0)+'">'+(mapUrl?'<image href="'+mapUrl+'" width="'+layout.w+'" height="'+layout.h+'"/>':'');
 layout.areas.forEach(p=>{const t=p.id===u.task.area,me=p.id===u.area;
  s+=(p.shape?'<polygon points="'+p.shape.join(' ')+'"':'<rect x="'+p.x+'" y="'+p.y+'" width="'+p.w+'" height="'+p.h+'" rx="8"')+' fill="'+(t?'#ff4d5e':me?'#2f7cf6':'#ffffff')+'" fill-opacity="'+(t||me?0.45:0.06)+'" stroke="'+(t?'#ff4d5e':me?'#4c9bff':'#3a4a66')+'" stroke-width="'+(t||me?5:1)+'"/>';
  if(t||me)s+='<text x="'+(p.x+8)+'" y="'+(p.y+28)+'" font-size="26" font-weight="700" fill="#fff">'+(t?'TASK ':'YOU ')+p.id+'</text>';});
 if(pts.length>1)s+='<polyline points="'+pts.map(q=>q[0]+','+q[1]).join(' ')+'" fill="none" stroke="#ffd166" stroke-width="10" stroke-linecap="round" stroke-linejoin="round" stroke-dasharray="22 14"/>';
 el.innerHTML=s+'</svg>';el.style.display='block';}
function found(id){if(!confirm('I'+id+' - '+T('Person FOUND (I am with them)')+'? '+T('Stay with the person.')))return;post('/api/found',{id,unit},'Person found');}
function foundPerson(){const d=prompt(T('Describe the person you found (age, clothes, language)'));if(!d)return;const c=prompt(T('Their contact or companion (optional)'))??'';post('/api/foundperson',{unit,area:'',details:d,contact:c},'Person found');}
function sos(){if(!confirm(T('Send SOS from your position?')))return;const t=prompt(T('What is happening? (optional)'))??'';post('/api/sos',{unit,text:t},'SOS');}
document.addEventListener('click',ev=>{const b=ev.target.closest('[data-act]');if(!b)return;
 switch(b.dataset.act){
  case 'start':start();break;
  case 'found-task':if(task)found(task.id);break;
  case 'found':found(Number(b.dataset.id));break;
  case 'ack':act('/api/ack','Acknowledge');break;
  case 'onscene':act('/api/onscene','On scene');break;
  case 'other':other();break;
  case 'drop':waiting=waiting.filter(o=>!o.tried);keep();break;
  case 'resolve':resolve();break;
  case 'sos':sos();break;
  case 'found-person':foundPerson();break;
  case 'send':sendMsg();break;
  case 'here':imHere();break;
  case 'duty-on':duty(1);break;
  case 'duty-off':duty(0);break;
  case 'change-unit':localStorage.removeItem('cwUnit');location.reload();break;
 }});
arrive();if(unit)show();
