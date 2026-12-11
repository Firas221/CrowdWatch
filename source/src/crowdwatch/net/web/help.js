let kind='lost';
const T=s=>window.cwT?cwT(s):s;
document.querySelectorAll('[data-kind]').forEach(b=>b.onclick=()=>{kind=b.dataset.kind;document.querySelectorAll('[data-kind]').forEach(x=>x.classList.toggle('on',x===b));});
document.getElementById('send').onclick=async()=>{
 const o=document.getElementById('out');
 const body=new URLSearchParams({kind,area:document.getElementById('area').value,details:document.getElementById('details').value,
  contact:document.getElementById('contact').value,language:document.documentElement.lang==='ar'?'Arabic':'English'});
 try{const r=await fetch('/api/public/report',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body});
  const j=await r.json();o.className=j.ok?'ok':'bad';o.textContent=T(j.message);if(j.ok)document.getElementById('details').value='';}
 catch(e){o.className='bad';o.textContent=T('No connection: please ask a member of staff.');}
};
