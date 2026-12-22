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
// Android comes first on a touch screen, for the eye (CSS order) and for a screen reader.
if(matchMedia('(pointer:coarse)').matches)$('.ways').prepend($('.way-app'));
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
// Film: a white stage unfolds from the button that was pressed (hero: under it; Another DAC: the scene widens).
const film=$('#film');
if(film){
 const video=$('video',film),steps=$$('.film-steps button',film),pp=$('.film-pp',film),slot=$('.film-dac',film),inner=$('.film-in',film),strip=$('.film-steps',film);
 const homeSpot=film.previousElementSibling,still=matchMedia('(prefers-reduced-motion: reduce)');
 const starts=steps.map(b=>Number(b.dataset.t)),ease='cubic-bezier(.2,.75,.25,1)',D=480;
 let caller=null,stage=null,label='',shown=-1,raf=0,queue=Promise.resolve();
 const run=async()=>{try{await video.play()}catch(err){paint()}};
 function paint(){
  const t=video.currentTime,end=video.duration||Number(film.dataset.length);
  const k=Math.max(0,starts.filter(s=>s<=t+.01).length-1),e=starts[k+1]??end;
  if(k!==shown){
   shown=k;steps.forEach((b,i)=>{b.classList.toggle('done',i<k);if(i===k)b.setAttribute('aria-current','step');else b.removeAttribute('aria-current')});
   // Phones: the steps are one row under the screen; keep the current one in sight.
   if(strip.scrollWidth>strip.clientWidth+2)strip.scrollTo({left:strip.scrollLeft+steps[k].getBoundingClientRect().left-strip.getBoundingClientRect().left-parseFloat(getComputedStyle(strip).paddingLeft),behavior:still.matches?'auto':'smooth'});
  }
  steps[k].style.setProperty('--f',Math.min(100,Math.max(0,(t-starts[k])/(e-starts[k])*100))+'%');
  const key=video.ended?'Replay':video.paused?'Play':'Pause',word=words[key] || key;
  if(pp.textContent!==word)pp.textContent=word;
 }
 const frame=()=>{paint();raf=video.paused?0:requestAnimationFrame(frame)};
 for(const ev of ['seeked','pause','ended','timeupdate'])video.addEventListener(ev,paint);
 video.addEventListener('playing',()=>{cancelAnimationFrame(raf);raf=requestAnimationFrame(frame)});
 const anim=(el,frames,o={})=>still.matches?null:el.animate(frames,{duration:D,easing:ease,fill:'both',...o});
 const done=a=>a?a.finished.catch(()=>{}):Promise.resolve();
 const box=(el,r=el.offsetParent.getBoundingClientRect())=>({x:r.left+el.offsetLeft,y:r.top+el.offsetTop,w:el.offsetWidth,h:el.offsetHeight});
 // Transform that draws an absolutely placed element's layout box b over the rectangle r.
 const fit=(b,r)=>{const s=r.width/b.w;return `translate(${r.left-b.x}px,${r.top+(r.height-b.h*s)/2-b.y}px) scale(${s})`};
 const clear=els=>els.forEach(el=>el.getAnimations().forEach(x=>x.cancel()));
 // One change at a time: a new request first finishes the motion in progress.
 const act=f=>{for(const el of [film,inner,...$$('.scene,.gear,.storycopy,.watch')])el.getAnimations().forEach(x=>{if(x.playState!=='finished')x.finish()});queue=queue.then(f).catch(()=>{});return queue};
 function start(){video.preload='auto';video.currentTime=0;shown=-1;paint();run()}
 // Bring the opened stage into view without losing the button above it.
 function reveal(top,bottom){const over=bottom-innerHeight+24;if(over>0)scrollBy({top:Math.min(over,top-16),behavior:still.matches?'auto':'smooth'})}
 function rest(lay){lay.style.alignItems='';[...lay.children].forEach(c=>c.style.marginTop='')}

 async function open(btn){
  caller=btn;btn.setAttribute('aria-expanded','true');
  const sc=btn.closest('.scene');
  if(!sc){ // hero: keep both columns where they are while the pitch grows
   const lay=btn.closest('.layout');
   if(getComputedStyle(lay).display==='grid'){const top=lay.getBoundingClientRect().top+parseFloat(getComputedStyle(lay).paddingTop);[...lay.children].forEach(c=>c.style.marginTop=c.getBoundingClientRect().top-top+'px');lay.style.alignItems='start'}
   btn.after(film);film.hidden=false;
   label=btn.innerHTML;btn.innerHTML=label.replace(/<path[^>]*>/,'<path d="M1 1h3.6v12H1zM7.4 1H11v12H7.4z"/>').replace(/<\/i>[\s\S]*$/,'</i>'+btn.dataset.hide);
   start();
   const h=film.offsetHeight,r=film.getBoundingClientRect();
   anim(film,[{height:0,overflow:'clip'},{height:h+'px',overflow:'clip'}]);
   const a=anim(inner,[{opacity:0,transform:'translateY(-10px)'},{opacity:1,transform:'none'}],{delay:90});
   reveal(btn.getBoundingClientRect().top,r.top+h);
   await done(a);clear([film,inner]);
   return;
  }
  // Another DAC: the white scene widens over the copy and grows down; the DS3 moves aside.
  stage=sc;const story=sc.closest('.story'),copy=$('.storycopy',story),gear=$('.gear',sc);
  const wide=getComputedStyle(story).gridTemplateColumns.split(' ').length>1;
  await Promise.all([done(anim(btn,[{opacity:1},{opacity:0}],{duration:160})),wide?done(anim(copy,[{opacity:1},{opacity:0}],{duration:160})):0]);
  const r0=sc.getBoundingClientRect(),g0=gear.getBoundingClientRect();
  sc.append(film);film.hidden=false;story.classList.add('filming');sc.classList.add('filming');
  const r1=sc.getBoundingClientRect(),gb=box(gear),dy=r0.top-r1.top;
  const gt=slot.offsetParent?fit(gb,slot.getBoundingClientRect()):'none';
  gear.style.transformOrigin='0 0';gear.style.transform=gt;if(gt==='none')gear.style.opacity=0;
  start();pp.focus({preventScroll:true});reveal(r1.top,r1.bottom);
  anim(sc,[{height:r0.height+dy+'px',clipPath:`inset(${dy}px 0 0 ${r0.left-r1.left}px round 26px)`},{height:r1.height+'px',clipPath:'inset(0 0 0 0 round 26px)'}]);
  anim(gear,gt==='none'?[{opacity:1,transform:'none'},{opacity:0,transform:'none'}]:[{transform:fit(gb,g0)},{transform:gt}]);
  const a=anim(inner,[{opacity:0},{opacity:1}],{delay:160,duration:360});
  await done(a);clear([sc,gear,inner,btn,copy]);
 }

 async function close(){
  if(film.hidden)return;video.pause();
  const btn=caller;btn.setAttribute('aria-expanded','false');
  if(!stage){
   const a=anim(film,[{height:film.offsetHeight+'px',overflow:'clip',opacity:1},{height:0,overflow:'clip',opacity:0}],{duration:380});
   await done(a);film.hidden=true;clear([film]);rest(btn.closest('.layout'));btn.innerHTML=label;
  }else{
   const sc=stage,story=sc.closest('.story'),copy=$('.storycopy',story),gear=$('.gear',sc);
   const r1=sc.getBoundingClientRect(),gt=gear.style.transform;
   // Measure the closed layout without painting it.
   story.classList.remove('filming');sc.classList.remove('filming');film.hidden=true;gear.style.transform='';gear.style.opacity='';
   const r0=sc.getBoundingClientRect(),g0=gear.getBoundingClientRect();
   story.classList.add('filming');sc.classList.add('filming');film.hidden=false;gear.style.transform=gt;if(gt==='none')gear.style.opacity=0;
   const gb=box(gear),dy=r0.top-r1.top;
   await done(anim(inner,[{opacity:1},{opacity:0}],{duration:160}));
   anim(sc,[{height:r1.height+'px',clipPath:'inset(0 0 0 0 round 26px)'},{height:r0.height+dy+'px',clipPath:`inset(${dy}px 0 0 ${r0.left-r1.left}px round 26px)`}]);
   await done(anim(gear,gt==='none'?[{opacity:0,transform:'none'},{opacity:1,transform:'none'}]:[{transform:gt},{transform:fit(gb,g0)}]));
   story.classList.remove('filming');sc.classList.remove('filming');film.hidden=true;gear.style.transform='';gear.style.opacity='';
   clear([sc,gear,inner]);homeSpot.after(film);stage=null;
   anim(copy,[{opacity:0},{opacity:1}],{duration:220,fill:'none'});anim(btn,[{opacity:0},{opacity:1}],{duration:220,fill:'none'});
  }
  clear([inner]);btn.focus({preventScroll:true});
 }
 // Instant close: another tab, or the other button while this stage is open.
 function shut(){
  if(film.hidden)return;video.pause();caller.setAttribute('aria-expanded','false');
  clear([film,inner,...$$('.scene,.gear,.watch,.storycopy')]);
  if(stage){const story=stage.closest('.story');story.classList.remove('filming');stage.classList.remove('filming');const g=$('.gear',stage);g.style.transform='';g.style.opacity='';homeSpot.after(film);stage=null}
  else{rest(caller.closest('.layout'));caller.innerHTML=label}
  film.hidden=true;
 }

 $$('.watch').forEach(b=>b.addEventListener('click',()=>act(()=>b.getAttribute('aria-expanded')==='true'?close():(shut(),open(b)))));
 $('.film-close',film).onclick=()=>act(close);
 pp.onclick=()=>{if(video.paused){if(video.ended)video.currentTime=0;run()}else video.pause()};
 $('.film-screen',film).onclick=()=>pp.click();
 steps.forEach((b,i)=>b.onclick=()=>{video.currentTime=starts[i]+.01;paint();run()});
 $$('[data-show]').forEach(t=>t.addEventListener('click',()=>act(()=>{if(stage)shut()})));
 // Escape belongs to the film only while focus is on it, its button or nowhere (not inside the demo's sheet).
 document.addEventListener('keydown',e=>{const f=document.activeElement;if(!film.hidden&&e.key==='Escape'&&!$('.rv-pop')&&!e.defaultPrevented&&(film.contains(f)||f===caller||f===document.body))act(close)});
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
