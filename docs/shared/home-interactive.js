(()=>{
'use strict';
const $=(s,r=document)=>r.querySelector(s), $$=(s,r=document)=>[...r.querySelectorAll(s)];
const root=document.documentElement;
const words=JSON.parse($('#demo-text')?.textContent || '{}');
if(root.dataset.mode==='dark'){
 const th=$('#theme');th.setAttribute('aria-label',th.dataset.light);$('use',th).setAttribute('href','#sun');
}
const tabs=$$('[data-show]');
tabs.forEach((b,i)=>{
 b.onclick=()=>{
  tabs.forEach((el,j)=>el.setAttribute('aria-pressed',String(j===i)));
  $$('[data-story]').forEach((el,k)=>{el.inert=i!==k});
 };
 b.addEventListener('keydown',e=>{
  if(!['ArrowLeft','ArrowRight'].includes(e.key))return;
  e.preventDefault();const n=tabs[(i+(e.key==='ArrowRight'?1:-1)+tabs.length)%tabs.length];n.focus();n.click();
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
// The slot icon in the Three slots note follows the slot picked in the scene.
const slotNote=$('.slotsnote'),slotBtns=$$('.slots button');
if(slotNote&&slotBtns.length){
 const mark=()=>{const k=Math.max(0,slotBtns.findIndex(b=>b.getAttribute('aria-pressed')==='true'));$$('.sl',slotNote).forEach((el,i)=>el.classList.toggle('on',i===k))};
 mark();new MutationObserver(mark).observe($('.slots'),{attributes:true,attributeFilter:['aria-pressed'],subtree:true});
}
// Films: two narrated recordings, each on its own white stage (film-stage.js), built at the first click. One plays at a time.
// Under the first screen the stage unfolds below both columns; in Another DAC it widens from the photo over the whole story.
const filmData=JSON.parse($('#film-data')?.textContent||'null');
if(filmData){
 const still=matchMedia('(prefers-reduced-motion: reduce)'),stages={};let now=null;
 const reveal=el=>{const r=el.getBoundingClientRect(),low=r.bottom-innerHeight+20;if(low>0||r.top<0)scrollBy({top:r.height>innerHeight-40?r.top-20:r.top<0?r.top-20:low,behavior:still.matches?'auto':'smooth'})};
 function close(focus){
  if(!now)return;const {btn,film,el,story,label}=now;now=null;
  el.getAnimations().forEach(a=>a.cancel());film.close();story?.classList.remove('filming');
  btn.setAttribute('aria-expanded','false');if(label)btn.innerHTML=label;
  if(focus)btn.focus({preventScroll:!!story});
 }
 function open(btn){
  const id=btn.dataset.film,el=$('#film-'+id),story=btn.closest('.story');close();
  const from=story&&btn.closest('.scene').getBoundingClientRect();
  const film=stages[id]??=ContourFilm(el,filmData[id]);
  now={btn,film,el,story,label:story?'':btn.innerHTML};
  btn.setAttribute('aria-expanded','true');story?.classList.add('filming');
  if(!story)btn.innerHTML=btn.innerHTML.replace(/<path[^>]*>/,'<path d="M1 1h3.6v12H1zM7.4 1H11v12H7.4z"/>').replace(/<\/i>[\s\S]*$/,'</i>'+btn.dataset.hide);
  film.video.currentTime=0;film.open(); // inside the click, so the narrator may speak
  if(!el.dataset.bound){el.dataset.bound='1';el.addEventListener('filmclose',()=>close(true))}
  const to=el.getBoundingClientRect(),o={duration:480,easing:'cubic-bezier(.2,.75,.25,1)'};
  if(!still.matches)el.animate(story
   ?[{clipPath:`inset(${Math.max(0,from.top-to.top)}px ${Math.max(0,to.right-from.right)}px ${Math.max(0,to.bottom-from.bottom)}px ${Math.max(0,from.left-to.left)}px round 26px)`},{clipPath:'inset(0 round 26px)'}]
   :[{clipPath:'inset(0 0 100% round 26px)',opacity:.3},{clipPath:'inset(0 round 26px)',opacity:1}],o);
  reveal(el);if(story)$('.cf-pp',el).focus({preventScroll:true});
 }
 $$('[data-film]').forEach(b=>b.addEventListener('click',()=>b.getAttribute('aria-expanded')==='true'?close():open(b)));
 tabs.forEach(b=>b.addEventListener('click',()=>{if(now?.story)close()}));
 // Escape belongs to the film only while the focus is on it, its button or nowhere.
 document.addEventListener('keydown',e=>{const f=document.activeElement;if(now&&e.key==='Escape'&&!e.defaultPrevented&&(now.el.contains(f)||f===now.btn||f===document.body))close(true)});
}
})();
(()=>{
 const plot=document.querySelector('#plot'),label=document.querySelector('.reading'),buttons=[...document.querySelectorAll('.switch button')];
 const words=JSON.parse(document.querySelector('#demo-text')?.textContent || '{}');
 const t=s=>words[s] || s;
 const afterText=label.textContent;
 const dots=[...plot.querySelectorAll('circle')];
 const corrected=()=>buttons[1].getAttribute('aria-pressed')==='true';
 const points=dots.map(el=>({el,x:Number(el.getAttribute('cx')),f:+el.dataset.hz,t:+el.dataset.aim,b:+el.dataset.raw,a:+el.dataset.comp}));
 points.push({x:42+502*Math.log10(300)/3,f:6000,t:4.9603086557});
 points.sort((a,b)=>a.f-b.f);
 const val=v=>(v>0?'+':'')+v.toFixed(2)+' dB';
 let current=-1;
 function mark(i){
  if(current>=0)points[current].el?.classList.remove('inspected');
  current=i;label.classList.toggle('inspecting',i>=0);
  if(i<0){label.textContent=corrected()?afterText:t('Before correction, the DS3 plays wider peaks.');return}
  const p=points[i];p.el?.classList.add('inspected');
  label.textContent=Math.round(p.f).toLocaleString(document.documentElement.lang)+' Hz · '+t('Target')+' '+val(p.t)+' · '+(p.el?t('Measured')+' '+val(corrected()?p.a:p.b):t('No sample'))
 }
 function inspect(e){
  if(document.documentElement.matches('.rv-m-mark,.rv-m-draw'))return;
  const r=plot.getBoundingClientRect();
  const x=(e.clientX-r.left)*560/r.width;
  let k=0;
  points.forEach((p,i)=>{if(Math.abs(p.x-x)<Math.abs(points[k].x-x))k=i});
  if(k!==current)mark(k)
 }
 plot.addEventListener('pointermove',e=>{if(e.pointerType==='mouse')inspect(e)});
 plot.addEventListener('click',inspect);
 plot.addEventListener('pointerleave',e=>{if(e.pointerType==='mouse')mark(-1)});
 plot.addEventListener('blur',()=>mark(-1));
 plot.addEventListener('keydown',e=>{
   if(e.key==='Escape'){mark(-1);return}
   if(!['ArrowLeft','ArrowRight','Home','End'].includes(e.key))return;e.preventDefault();
   const n=e.key==='Home'?0:e.key==='End'?points.length-1:current+(e.key==='ArrowRight'?1:-1);
   mark(Math.max(0,Math.min(points.length-1,n)))
 });
 buttons.forEach(b=>b.addEventListener('click',()=>mark(current)));
})();
