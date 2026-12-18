(()=>{
 const contact=document.getElementById('wechat');
 if (!contact) return;
 const id=contact.querySelector('bdi'), copy=contact.querySelector('button'), status=contact.querySelector('[role=status]');
 copy.hidden=false;
 let timer;
 copy.addEventListener('click',async()=>{
   let ok=false;
   try{await navigator.clipboard.writeText(id.textContent);ok=true}
   catch{
     const range=document.createRange(),selection=window.getSelection();
     range.selectNodeContents(id);selection.removeAllRanges();selection.addRange(range);
     try{ok=document.execCommand('copy')}catch{}
     if(ok)selection.removeAllRanges();
   }
   status.textContent=ok?contact.dataset.success:contact.dataset.fallback;
   clearTimeout(timer);
   timer=setTimeout(()=>{status.textContent=''},2600);
 });
})();
