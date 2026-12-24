let kind='lost';
const T=s=>window.cwT?cwT(s):s;
document.querySelectorAll('[data-kind]').forEach(b=>b.onclick=()=>{kind=b.dataset.kind;document.querySelectorAll('[data-kind]').forEach(x=>x.classList.toggle('on',x===b));});
const send=document.getElementById('send');
send.onclick=async()=>{
 const o=document.getElementById('out');
 // one report for one tap, however often it is tapped, and an answer also if the network stalls
 send.disabled=true;const stop=new AbortController(),timer=setTimeout(()=>stop.abort(),15000);
 const body=new URLSearchParams({kind,area:document.getElementById('area').value,details:document.getElementById('details').value,
  contact:document.getElementById('contact').value,language:document.documentElement.lang==='ar'?'Arabic':'English'});
 try{const r=await fetch('/api/public/report',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body,signal:stop.signal});
  const j=await r.json();o.className=j.ok?'ok':'bad';o.textContent=window.cwT?cwT(j.message,true):j.message;if(j.ok)document.getElementById('details').value='';}
 catch(e){o.className='bad';o.textContent=T('No connection: please ask a member of staff.');}
 clearTimeout(timer);send.disabled=false;
};
