(()=>{
'use strict';
const $=(s,r=document)=>r.querySelector(s), $$=(s,r=document)=>[...r.querySelectorAll(s)];
// The reasons themselves are switched by the script in the page (story.show), so they work before this file arrives.
const story=$('.story'),panels=$$('.panel',story);
// The photos of the closed reasons wait until the page has loaded, then they are ready for a tap.
const rest=()=>(window.requestIdleCallback||setTimeout)(()=>$$('.panel img[loading=lazy]',story).forEach(i=>{i.loading='eager'}));
if(!navigator.connection?.saveData){if(document.readyState==='complete')rest();else addEventListener('load',rest,{once:true})}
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
// A film shows its photo at full size. Fetch it when the pointer, a finger or the keyboard reaches the button.
const warm=e=>JSON.parse($('#film-data').textContent)[e.currentTarget.dataset.film].gear.forEach(g=>{new Image().src=g.src});
watches.forEach(b=>['pointerenter','focus'].forEach(type=>b.addEventListener(type,warm,{once:true})));
story.addEventListener('contour-film-next',e=>{
 const button=watches.find(b=>b.dataset.film===e.detail.id);
 if(!button||e.target.hidden)return;
 const top=scrollY;
 e.target.dispatchEvent(new Event('filmclose'));
 story.show(panels.indexOf(button.closest('.panel')));
 button.click(); // still in the user gesture, so the narrator can start
 // The stage already occupies this part of the page. Cancel the normal reveal for a new opener.
 const stage=document.getElementById(button.getAttribute('aria-controls'));
 stage.getAnimations().forEach(a=>a.cancel());
 window.scrollTo({top,behavior:'instant'});
});
})();
