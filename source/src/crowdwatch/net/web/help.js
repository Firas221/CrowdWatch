let kind='lost';
const T=s=>window.cwT?cwT(s):s;
document.querySelectorAll('[data-kind]').forEach(b=>b.onclick=()=>{kind=b.dataset.kind;document.querySelectorAll('[data-kind]').forEach(x=>x.classList.toggle('on',x===b));});
const send=document.getElementById('send');
let last='',once=''; // the same report tapped again after a lost answer is the same report
send.onclick=async()=>{
 const o=document.getElementById('out');
 // one report for one tap, however often it is tapped, and an answer also if the network stalls
 send.disabled=true;
 const body=new URLSearchParams({kind,area:document.getElementById('area').value,details:document.getElementById('details').value,
  contact:document.getElementById('contact').value,language:document.documentElement.lang==='ar'?'Arabic':'English'});
 if(body.toString()!==last){last=body.toString();once=cwOnce();}body.set('once',once);
 try{const r=await cwFetch('/api/public/report',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body},15);
  const j=await r.json();last='';o.className=j.ok?'ok':'bad';o.textContent=window.cwT?cwT(j.message,true):j.message;if(j.ok)document.getElementById('details').value='';}
 catch(e){o.className='bad';o.textContent=T('No connection: please ask a member of staff.');}
 o.scrollIntoView({block:'nearest'}); // or it stands below the edge of a phone's screen, and nobody knows whether help is coming
 send.disabled=false;
};
