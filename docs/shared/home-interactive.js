(()=>{
'use strict';
const $=(s,r=document)=>r.querySelector(s), $$=(s,r=document)=>[...r.querySelectorAll(s)];
const story=$('.story'),reasons=$$('[data-show]',story);
const panels=reasons.map(b=>document.getElementById(b.getAttribute('aria-controls')));
function show(index){
 // One heading and the buttons up to the open one precede the shared text row.
 story.style.setProperty('--text-row',index+3);
 reasons.forEach((b,i)=>{
  b.setAttribute('aria-expanded',String(i===index));
  b.setAttribute('aria-disabled',String(i===index));
  panels[i].toggleAttribute('inert',i!==index);
 });
}
show(0);
story.classList.add('ready');
reasons.forEach((b,i)=>{
 b.disabled=false;
 b.addEventListener('click',()=>{
  show(i);
  if(matchMedia('(max-width:680px)').matches&&b.getBoundingClientRect().top<0)b.scrollIntoView({block:'start'});
 });
 b.addEventListener('keydown',e=>{
  if(!['ArrowUp','ArrowDown'].includes(e.key))return;
  e.preventDefault();
  reasons[(i+(e.key==='ArrowDown'?1:-1)+reasons.length)%reasons.length].focus();
 });
});
// Contour Web needs a computer. On a touch screen its link is copied instead of opened (same query as .by-touch).
const touch=matchMedia('(pointer:coarse) and (scripting:enabled)');
async function copy(text){
 try{await navigator.clipboard.writeText(text);return true}catch{}
 const box=document.createElement('textarea');box.value=text;box.readOnly=true;box.style.cssText='position:fixed;top:0;opacity:0';
 document.body.append(box);box.select();
 try{return document.execCommand('copy')}catch{return false}finally{box.remove()}
}
$$('.webopen').forEach(a=>{
 const say=$('.by-touch',a),label=say.textContent;let timer;
 a.addEventListener('click',async e=>{
  if(!touch.matches)return;
  e.preventDefault();
  if(!await copy(a.href)){location.href=a.href;return}
  say.textContent=a.dataset.copied;clearTimeout(timer);timer=setTimeout(()=>{say.textContent=label},2400);
 });
});

// Use the player's own close and click handlers, including its focus return, Escape and outside click.
const watches=$$('[data-film]',story);
if(window.ContourFilm)watches.forEach(b=>b.hidden=false);
story.addEventListener('contour-film-next',e=>{
 const button=watches.find(b=>b.dataset.film===e.detail.id);
 if(!button||e.target.hidden)return;
 const top=scrollY;
 e.target.dispatchEvent(new Event('filmclose'));
 show(panels.indexOf(button.closest('.panel')));
 button.click(); // still in the user gesture, so the narrator can start
 // The stage already occupies this part of the page. Cancel the normal reveal for a new opener.
 const stage=document.getElementById(button.getAttribute('aria-controls'));
 stage.getAnimations().forEach(a=>a.cancel());
 window.scrollTo({top,behavior:'instant'});
});
})();
