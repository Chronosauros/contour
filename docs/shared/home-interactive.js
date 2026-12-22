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
