let kind='';
const T=s=>window.cwT?cwT(s):s;
document.querySelectorAll('[data-kind]').forEach(b=>b.onclick=()=>{kind=b.dataset.kind;document.querySelectorAll('[data-kind]').forEach(x=>{x.classList.toggle('on',x===b);x.setAttribute('aria-pressed',x===b);});answered();});
document.getElementById('area').onchange=answered;
// asks for what is missing right above it: at the bottom of the page nobody would see it
function ask(el,text){answered();const p=document.createElement('p');p.id='ask';p.setAttribute('role','alert');p.textContent=T(text);
 el.parentNode.insertBefore(p,el);p.scrollIntoView({block:'center'});if(el.id)el.focus({preventScroll:true});}
function answered(){const p=document.getElementById('ask');if(p)p.remove();}
const send=document.getElementById('send');
let last='',once=''; // the same report tapped again after a lost answer is the same report
send.onclick=async()=>{
 const o=document.getElementById('out'),area=document.getElementById('area');
 // nothing is filled in by itself: help would go to the wrong place, or the wrong people would come
 if(!kind){ask(document.querySelector('.kinds'),'Tap what you need first.');return;}
 if(!area.value){ask(area,'Choose where you are.');return;}
 // one report for one tap, however often it is tapped, and an answer also if the network stalls
 send.disabled=true;
 const body=new URLSearchParams({kind,area:area.value,details:document.getElementById('details').value,
  contact:document.getElementById('contact').value,language:document.documentElement.lang==='ar'?'Arabic':'English'});
 if(body.toString()!==last){last=body.toString();once=cwOnce();}body.set('once',once);
 try{const r=await cwFetch('/api/public/report',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body},15);
  const j=await r.json();last='';o.className=j.ok?'ok':'bad';o.textContent=window.cwT?cwT(j.message,true):j.message;if(j.ok)document.getElementById('details').value='';}
 catch(e){o.className='bad';o.textContent=T('No connection: please ask a member of staff.');}
 o.scrollIntoView({block:'nearest'}); // or it stands below the edge of a phone's screen, and nobody knows whether help is coming
 send.disabled=false;
};
