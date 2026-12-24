let unit=localStorage.getItem('cwUnit'),key=localStorage.getItem('cwKey')||'',task=null,seen=localStorage.getItem('cwSeen')||'';
const $=id=>document.getElementById(id);
const T=s=>window.cwT?cwT(s):s;
function start(){unit=$('uid').value.trim().toUpperCase();if(!unit)return;localStorage.setItem('cwUnit',unit);
 if($('key')){key=$('key').value;localStorage.setItem('cwKey',key);}show();}
function show(){$('setup').style.display='none';$('main').style.display='block';$('who').textContent='Unit '+unit;loadMap().then(poll);setInterval(poll,3000);}
function alarm(){try{navigator.vibrate&&navigator.vibrate([400,150,400,150,400]);const c=new AudioContext(),o=c.createOscillator();o.frequency.value=880;o.connect(c.destination);o.start();setTimeout(()=>{o.stop();c.close()},700);}catch(e){}}
async function poll(){try{
 const r=await fetch('/api/unit?id='+encodeURIComponent(unit)+(battery>=0?'&battery='+battery:''),{headers:{'X-Api-Key':key}});
 if(r.status==401||r.status==403){$('out').textContent=T('Key not accepted: tap Change unit and enter the scout key.');return;}
 const u=await r.json();
 if(!u.ok){$('out').textContent=u.message;return;}
 $('who').textContent=u.id+' - '+u.name;$('state').textContent=T(u.status)+' @ '+u.area;
 task=u.task;const t=$('task');
 if(task){t.className=task.priority;t.innerHTML='<b>'+(task.category=='SOS'?T('SOS')+' ':'')+'I'+task.id+' '+T(task.priority)+'</b><br>'+esc(task.label)+'<br>'+T('Where')+': <b>'+esc(task.area)+'</b> '+esc(task.areaName)
  +'<br>'+T('Route:')+' '+esc(T(task.route))+'<br>'+(task.details?T('Details:')+' <span class="'+(/^Automatic: /.test(task.details)?'srv':'no-i18n')+'" dir="auto">'+esc(task.details)+'</span><br>':'')+T('Status:')+' '+T(task.status)+(task.acknowledged?' '+T('(acknowledged)'):' - <b>'+T('PLEASE ACKNOWLEDGE')+'</b>');}
 else{t.className='none';t.textContent='No task. Stand by.';}
 $('foundTask').style.display=u.lostTask?'block':'none';
 drawMap(u);
 $('look').innerHTML=(u.lookouts||[]).filter(l=>!task||l.id!=task.id).map(l=>'<div><b>LOOKOUT I'+l.id+'</b> (missing '+l.minutes+' min, last seen '+esc(l.area)+')<br><span class="no-i18n" dir="auto">'+esc(l.details)+'</span>'
  +'<button class="found" data-act="found" data-id="'+l.id+'">Found - I am with them</button></div>').join('');
 const ev=$('evac');if(u.evacuation){ev.style.display='block';ev.textContent='EVACUATION IN PROGRESS: '+u.evacuation;}else ev.style.display='none';
 $('msgs').innerHTML=u.messages.map(m=>'<div><b>'+m.time.substring(11,16)+' '+T(m.kind)+'</b> <span class="srv" dir="auto">'+esc(m.text)+'</span></div>').join('');
 // newest first: every message since the last look counts, so a task is heard also when a note came right after it
 const mark=m=>m.time+m.kind+m.text,old=u.messages.findIndex(m=>mark(m)===seen),fresh=old<0?u.messages:u.messages.slice(0,old);
 if(fresh.length){seen=mark(fresh[0]);localStorage.setItem('cwSeen',seen);if(fresh.some(m=>/TASK|SOS|EVACUATE|REMINDER|LOOKOUT|BACKUP|MOVE|HOLD|CHECK/.test(m.kind)))alarm();}
}catch(e){$('out').textContent='No connection - retrying';}}
const esc=s=>String(s??'').replace(/[&<>]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;'}[c]));
async function post(path,data){const b=new URLSearchParams(data);if(key)b.set('key',key);
 const r=await fetch(path,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b});
 let j;try{j=await r.json();}catch(e){j={message:'HTTP '+r.status};}$('out').textContent=j.message;poll();}
function act(path){if(path=='/api/ack')return post(path,{unit});if(!task){$('out').textContent='No task.';return;}post(path,{id:task.id});}
function resolve(){if(!task){$('out').textContent='No task.';return;}const n=prompt(T('Closing note (optional)'))??'';post('/api/resolve',{id:task.id,note:n});}
let layout=null,mapUrl=null;
let battery=-1;
try{navigator.getBattery&&navigator.getBattery().then(b=>{const f=()=>battery=Math.round(b.level*100);f();b.addEventListener('levelchange',f);});}catch(e){}
function fillHere(){const s=$('here');if(!layout||!layout.areas||s.options.length)return;
 layout.areas.filter(a=>!a.restricted).forEach(a=>{const o=document.createElement('option');o.value=a.id;o.textContent=a.id;s.appendChild(o);});}
function imHere(){post('/api/position',{unit,area:$('here').value});}
function duty(on){if(!on&&!confirm(T('End your duty now?')))return;post('/api/duty',{unit,on});}
function shrink(file){return new Promise((ok,bad)=>{const img=new Image();img.onload=()=>{const k=Math.min(1,1600/Math.max(img.width,img.height));
 const c=document.createElement('canvas');c.width=Math.round(img.width*k);c.height=Math.round(img.height*k);c.getContext('2d').drawImage(img,0,0,c.width,c.height);
 ok(c.toDataURL('image/jpeg',0.8));};img.onerror=bad;img.src=URL.createObjectURL(file);});}
async function sendMsg(){const t=$('mtext').value.trim(),f=$('mphoto').files[0];if(!t&&!f){$('out').textContent=T('Write a message or add a photo.');return;}
 const data={unit,text:t};if(task)data.incident=task.id;
 try{if(f)data.photo=await shrink(f);}catch(e){$('out').textContent=T('The photo could not be read.');return;}
 await post('/api/message',data);$('mtext').value='';$('mphoto').value='';}
async function loadMap(){try{const r=await fetch('/api/layout',{headers:{'X-Api-Key':key}});layout=await r.json();
 fillHere();if(layout.map&&layout.image){const b=await fetch('/api/map',{headers:{'X-Api-Key':key}});if(b.ok)mapUrl=URL.createObjectURL(await b.blob());}}catch(e){layout=null;}}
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
function found(id){if(!confirm('I'+id+' - '+T('Person FOUND (I am with them)')+'? '+T('Stay with the person.')))return;post('/api/found',{id,unit});}
function foundPerson(){const d=prompt(T('Describe the person you found (age, clothes, language)'));if(!d)return;const c=prompt(T('Their contact or companion (optional)'))??'';post('/api/foundperson',{unit,area:'',details:d,contact:c});}
function sos(){if(!confirm(T('Send SOS from your position?')))return;const t=prompt(T('What is happening? (optional)'))??'';post('/api/sos',{unit,text:t});}
document.addEventListener('click',ev=>{const b=ev.target.closest('[data-act]');if(!b)return;
 switch(b.dataset.act){
  case 'start':start();break;
  case 'found-task':if(task)found(task.id);break;
  case 'found':found(Number(b.dataset.id));break;
  case 'ack':act('/api/ack');break;
  case 'onscene':act('/api/onscene');break;
  case 'resolve':resolve();break;
  case 'sos':sos();break;
  case 'found-person':foundPerson();break;
  case 'send':sendMsg();break;
  case 'here':imHere();break;
  case 'duty-on':duty(1);break;
  case 'duty-off':duty(0);break;
  case 'change-unit':localStorage.removeItem('cwUnit');location.reload();break;
 }});
if(unit)show();
