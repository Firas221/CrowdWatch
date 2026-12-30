let kind='';
const T=s=>window.cwT?cwT(s):s;
document.querySelectorAll('[data-kind]').forEach(b=>b.onclick=()=>{kind=b.dataset.kind;document.querySelectorAll('[data-kind]').forEach(x=>{x.classList.toggle('on',x===b);x.setAttribute('aria-pressed',x===b);});answered();});
document.getElementById('area').onchange=answered;
// asks for what is missing right above it: at the bottom of the page nobody would see it
function ask(el,text){answered();const p=document.createElement('p');p.id='ask';p.setAttribute('role','alert');p.textContent=T(text);
 el.parentNode.insertBefore(p,el);p.scrollIntoView({block:'center'});if(el.id)el.focus({preventScroll:true});}
function answered(){const p=document.getElementById('ask');if(p)p.remove();}
const send=document.getElementById('send'),out=document.getElementById('out');
// scrolled to, or it stands below the edge of a phone's screen, and nobody knows whether help is coming
function say(look,text){out.className=look;out.textContent=text;out.scrollIntoView({block:'nearest'});}
let last='',once=''; // the same report tapped again after a lost answer is the same report
send.onclick=async()=>{
 const area=document.getElementById('area');
 // nothing is filled in by itself: help would go to the wrong place, or the wrong people would come
 if(!kind){ask(document.querySelector('.kinds'),'Tap what you need first.');return;}
 if(!area.value){ask(area,'Choose where you are.');return;}
 // one report for one tap, however often it is tapped
 send.disabled=true;say('wait',T('Sending...'));
 const body=new URLSearchParams({kind,area:area.value,details:document.getElementById('details').value,
  contact:document.getElementById('contact').value,language:document.documentElement.lang==='ar'?'Arabic':'English'});
 if(body.toString()!==last){last=body.toString();once=cwOnce();}body.set('once',once);
 // three times if there is no answer, or one that is none: with the same number the server counts it once
 for(let n=1;;n++)try{
  const r=await cwFetch('/api/public/report',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body},8);
  if(r.status>=500)throw new Error('HTTP '+r.status);
  const j=await r.json();last='';say(j.ok?'ok':'bad',window.cwT?cwT(j.message,true):j.message);if(j.ok)document.getElementById('details').value='';break;
 }catch(e){
  if(n===3){say('bad',T('NOT SENT: please ask a member of staff.'));break;}
  say('wait',T('No answer yet: trying again. If it is urgent, ask a member of staff.'));await new Promise(on=>setTimeout(on,1000));
 }
 send.disabled=false;
};
window.cwReady=!!(window.cwFetch&&window.cwT&&window.cwServer);
