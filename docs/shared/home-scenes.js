// The two silent recordings and the simulated Melody slot switch.
(()=>{
'use strict';
const words=JSON.parse(document.querySelector('#demo-text')?.textContent||'{}'),t=s=>words[s]||s;
const $=(s,r=document)=>r.querySelector(s),$$=(s,r=document)=>[...r.querySelectorAll(s)];
const calm=matchMedia('(prefers-reduced-motion:reduce)'),dsp=window.ContourDSP;
const band=(type,freqHz,gainDb,q)=>({type,freqHz,gainDb,q});
const WARM=[band('LOW_SHELF',105,4.5,.71),band('PEAK',2050,-3,1.3),band('HIGH_SHELF',6000,2,.71)];
const BASS=[band('LOW_SHELF',105,5,.7)];
const NIGHT=[band('LOW_SHELF',165,3,.71),band('PEAK',2600,-2,.8),band('HIGH_SHELF',6700,2.5,.71)];
function trace(values,w,h,amp,n=128){
 let d='';
 for(let i=0;i<=n;i++)d+=(i?'L':'M')+(i*w/n).toFixed(2)+' '+(h/2-amp*values[Math.round(i*(values.length-1)/n)]).toFixed(2);
 return d;
}
const take=$('#take'),proof=$('.proof'),video=$('video',proof),story=$('.story');
// A silent recording plays while its block is in view, no film is open and the tab is visible. A press on its button wins and is remembered.
function recording(v,b){
 const own={seen:false,stopped:calm.matches,sync(){
  if(own.stopped||!own.seen||document.hidden||story.classList.contains('filming'))v.pause();
  else v.play().catch(()=>{});
 }};
 own.button=()=>{
  const label=()=>{b.textContent=v.paused?words.play:words.pause};
  b.hidden=false;
  b.onclick=()=>{own.stopped=!v.paused;if(v.paused)v.play().catch(()=>{});else v.pause()};
  v.addEventListener('play',label);v.addEventListener('pause',label);label();
 };
 return own;
}
const hero=recording(take,$('#takepause')),speed=recording(video,$('.proofpause'));
if(calm.matches){take.autoplay=false;take.loop=false;take.poster='/media/home-send-end.webp';take.load()}
hero.button();
new IntersectionObserver(([e])=>{hero.seen=e.isIntersecting;hero.sync()}).observe(take.closest('figure'));

// Keep the poster and recording out of the initial load.
function load(){
 if(video.hasAttribute('src'))return;
 video.poster=video.dataset.poster;video.src=video.dataset.src;video.hidden=false;
 speed.button();
}
if(!calm.matches)proof.classList.add('wait');
new IntersectionObserver(([e],observer)=>{
 if(e.isIntersecting){load();observer.disconnect()}
},{rootMargin:'320px 0px'}).observe(proof);
new IntersectionObserver(([e])=>{
 speed.seen=e.intersectionRatio>=.45;
 if(speed.seen){load();proof.classList.replace('wait','go')}
 speed.sync();
},{threshold:[0,.45]}).observe(proof);
const both=()=>{hero.sync();speed.sync()};
document.addEventListener('visibilitychange',both);
new MutationObserver(both).observe(story,{attributes:true,attributeFilter:['class']});

// In home-5000-2 the app leaves the screen at 1.4 s, starts to return at 2.45 s and the list stands still 0.52 s later.
const LEAVE=1.4,RETURN=2.45,READY=.52,clock=$('.clock b'),framed='requestVideoFrameCallback' in video;
let sync=0;
function follow(_,frame){
 const t=frame?.mediaTime??video.currentTime,away=t>=LEAVE&&t<RETURN;
 const text=(away?0:t<LEAVE?READY:Math.min(READY,t-RETURN)).toFixed(1)+' s';
 proof.classList.toggle('away',away);
 if(clock.textContent!==text)clock.textContent=text;
 sync=framed?video.requestVideoFrameCallback(follow):video.paused?0:requestAnimationFrame(follow);
}
const halt=()=>{framed?video.cancelVideoFrameCallback(sync):cancelAnimationFrame(sync)};
video.addEventListener('play',()=>{halt();follow()});
video.addEventListener('pause',halt);
calm.addEventListener('change',()=>{
 if(calm.matches){hero.stopped=speed.stopped=true;both();proof.classList.remove('wait')}
});

// The recordings above need no EQ maths. The curves below do.
if(!dsp)return;
const ribbon=trace(dsp.responseDb(WARM),860,240,17);
$('.ribbons').innerHTML='<svg viewBox="0 0 860 240">'+Array.from({length:18},(_,k)=>'<path d="'+ribbon+'" opacity="'+(.15+Math.sin(k/17*Math.PI)*.35).toFixed(2)+'" transform="translate(0 '+(k*5-42)+')"/>').join('')+'</svg>';

// A static WARM curve also works without scripting. Give each trail its own path for the delayed frames.
const scene=$('.melody-photo'),wave=$('.eqwave',scene),line=$('#warm',wave),photo=$('img.melody',scene);
const trails=$$('.trail',wave).map(use=>{
 const path=document.createElementNS(wave.namespaceURI,'path');
 path.classList.add('trail');path.setAttribute('opacity',use.getAttribute('opacity'));use.replaceWith(path);
 return path;
});
const over=wave.cloneNode(false),ghost=document.createElementNS(wave.namespaceURI,'path');
over.classList.add('over');over.append(ghost);$('img.cut',scene).after(over);
const N=128,values=[WARM,BASS,NIGHT].map(b=>{const v=dsp.responseDb(b);return Array.from({length:N+1},(_,i)=>v[Math.round(i*(v.length-1)/N)])});
const flat=Array(N+1).fill(0);
const LAG=28,SEND=950;
// same curve of time as the bar: 85 % after 800 ms, the rest in 150 ms
const progress=ms=>ms<=0?0:ms<800?.85*ms/800:ms<SEND?.85+.15*(1-(1-(ms-800)/150)**3):1;
let from=values[0],to=values[0],started=-1e9,frame=0,size=null;
const at=ms=>{const p=progress(ms);return from.map((v,i)=>v+(to[i]-v)*p)};
function measure(){
 const W=scene.clientWidth,H=scene.clientHeight;
 if(!W||!H)return;
 // the zero line runs a little under the middle of the DAC, so the curve shows on both sides of it
 const box=photo.getBoundingClientRect(),top=box.top-scene.getBoundingClientRect().top;
 const shown=Math.min(box.height,box.width*.75);
 size={W,H,cy:top+box.height/2+shown*.04,k:W*.046,gap:Math.min(1,W/520)};
 [wave,over].forEach(el=>el.setAttribute('viewBox','0 0 '+W+' '+H));
 trails.forEach((el,n)=>{const i=trails.length-n;el.setAttribute('transform','translate(0 '+((i*9+i*i*.42)*size.gap).toFixed(1)+')')});
}
const path=v=>v.reduce((d,y,i)=>d+(i?'L':'M')+(-6+i*(size.W+12)/N).toFixed(1)+' '+(size.cy-y*size.k).toFixed(1),'');
function draw(ms){
 if(!size)return;
 const d=path(at(ms));line.setAttribute('d',d);ghost.setAttribute('d',d);
 // the faint ribbons are older moments of the same curve, so a change rolls through them
 trails.forEach((el,n)=>el.setAttribute('d',path(at(ms-(trails.length-n)*LAG))));
}
function run(){
 const ms=performance.now()-started;
 draw(ms);
 frame=ms<SEND+trails.length*LAG?requestAnimationFrame(run):0;
}
function morph(next){
 from=frame?at(performance.now()-started):to;
 to=next;
 cancelAnimationFrame(frame);frame=0;
 if(calm.matches){from=to;draw(SEND*2);return}
 started=performance.now();frame=requestAnimationFrame(run);
}

// Only the latest tap may confirm. The slot icon and the curve follow the dock.
const buttons=$$('.slots button',scene),transfer=$('.slot-transfer',scene),icons=$$('.i-slots .sl');
let timer,played=calm.matches;
function slot(k,animate=false){
 clearTimeout(timer);
 buttons.forEach((b,i)=>{b.setAttribute('aria-pressed',String(k===i));icons[i].classList.toggle('on',i===k)});
 const name=buttons[k].textContent;
 transfer.classList.remove('saving');
 const complete=()=>{
  transfer.classList.remove('saving');
  $('span',transfer).textContent=t('ON DAC · SAFE TO UNPLUG');
  transfer.setAttribute('aria-label',name+' '+t('on DAC. Safe to unplug.'));
 };
 if(!animate)return complete();
 void transfer.offsetWidth;
 transfer.classList.add('saving');
 $('span',transfer).textContent=t('READING THE DAC');
 transfer.setAttribute('aria-label',t('Switching to {name}').replace('{name}',name));
 timer=setTimeout(complete,1050);
}
buttons.forEach((b,i)=>{b.disabled=false;b.onclick=()=>{played=true;slot(i,true);morph(values[i])}});
slot(0);
if(!played)from=to=flat;
const panel=scene.closest('.panel');
let seen=false;
function refresh(){
 measure();draw(performance.now()-started);
 if(!played&&seen&&!panel.inert){played=true;morph(values[0])}
}
new MutationObserver(refresh).observe(panel,{attributes:true,attributeFilter:['inert']});
new IntersectionObserver(([e])=>{seen=e.intersectionRatio>=.45;refresh()},{threshold:[0,.45]}).observe(scene);
new ResizeObserver(refresh).observe(scene);
photo.addEventListener('load',refresh);
refresh();
})();
