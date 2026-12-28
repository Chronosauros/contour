// The corrected plot is already in the page. Only the DS3 dots have a before state.
(()=>{
'use strict';
const stage=document.querySelector('#testing .stage');
const $=s=>stage.querySelector(s),$$=s=>[...stage.querySelectorAll(s)];
const art=$('.art'),plot=$('.plot'),stems=$('.stems'),cord=$('.cord'),loop=$('.loop path');
const buttons=$$('.switch button'),legend=$$('.legend span'),ridges=$$('.rig path'),names=$$('.names g');
const still=matchMedia('(prefers-reduced-motion:reduce)');
const {width,height}=plot.viewBox.baseVal;
const points=$$('.dots path').map(el=>{
 const {x,y}=el.getPointAtLength(0),{hz,set,before,after}=el.dataset;
 const stem=document.createElementNS(plot.namespaceURI,'path');
 stems.append(stem);
 return {el,stem,x,y,hz:+hz,set:+set,before:+before,after:+after};
});
let corrected=true,shown=true,frame,timer,current=-1,dim=1;
const dots=points.map(()=>1),rise=ridges.map(()=>1);
const ease=t=>t<=0?0:t>=1?1:t<.5?4*t*t*t:1-4*(1-t)**3;
const mix=(from,to,p)=>from+(to-from)*p;
// Without conversion the grey lines and their names step back. A name keeps a grey that still reads on white, 4.5:1.
const back=(el,ink,grey)=>Math.min(1,(255-grey)/(255-parseInt(el.getAttribute(ink).slice(3,5),16)));
const low=ridges.map((r,i)=>[.6,back(names[i],'fill',114)]);

// Use the same coordinates as the static SVG, 24 units per dB. The cable moves with the first dot.
function paint(){
 points.forEach((p,i)=>{
  const shift=24*(p.after-p.before)*(1-dots[i]);
  p.el.setAttribute('transform','translate(0 '+shift+')');
  p.stem.setAttribute('d','M'+p.x+' '+(p.y+24*(p.after-p.set))+'V'+(p.y+shift));
  if(!i){
   cord.style.height=p.y+shift-265+'px';
   loop.setAttribute('d',loopStart+(376+shift*phoneScale));
  }
 });
 ridges.forEach((r,i)=>{
  r.style.setProperty('--rise',rise[i]);
  r.style.opacity=rise[i]*mix(low[i][0],1,dim);
  names[i].style.opacity=rise[i]*mix(low[i][1],1,dim);
 });
 // The grey lines and their key arrive together.
 legend[2].style.opacity=rise.at(-1);
 if(current>=0)inspect(current);
}
const loopStart=loop.getAttribute('d').replace(/\d+$/,'');
let phoneScale=1;
function choose(after,intro=false){
 cancelAnimationFrame(frame);clearTimeout(timer);
 corrected=after;
 buttons.forEach(b=>b.setAttribute('aria-pressed',String((b.dataset.line==='after')===after)));
 const from=dots.slice(),up=rise.slice(),level=dim,start=performance.now();
 const duration=intro?1200:600,slide=intro?420:260,lift=intro?480:320;
 function tick(now){
  const t=still.matches||!shown?2*duration:now-start; // out of view it goes straight to the end
  // Lift the highest curves first, so they never have to pass through the lower ones.
  dots.forEach((_,i)=>dots[i]=mix(from[i],+after,ease((t-i*(duration-slide)/(dots.length-1))/slide)));
  rise.forEach((_,i)=>rise[i]=mix(up[i],1,ease((t-(intro?duration:0)-i*(duration-lift)/Math.max(1,rise.length-1))/lift)));
  dim=mix(level,+after,ease(t/duration));
  paint();
  if(t<(intro?2:1)*duration)frame=requestAnimationFrame(tick);
 }
 tick(start);
}

// A tag on the selected reading, with the same values for touch and keyboard.
const tag=$('.tag'),say=$('.say');
const db=v=>{const s=Math.abs(v).toFixed(2);return(s==='0.00'?'':v>0?'+':'−')+s+' dB'};
const hertz=p=>Math.round(p.hz).toLocaleString(document.documentElement.lang)+' Hz';
const words=p=>hertz(p)+'. '+legend[0].textContent+' '+db(p.set)+'. '+legend[1].textContent+' '+db(corrected?p.after:p.before)+'.';
function inspect(i,by){
 current=i;
 tag.hidden=i<0;
 art.classList.toggle('inspecting',i>=0);
 if(i<0)return;
 const p=points[i],v=corrected?p.after:p.before;
 const y=p.y+24*(p.after-p.before)*(1-dots[i]);
 art.style.setProperty('--x',100*p.x/width+'%');
 art.style.setProperty('--y',100*y/height+'%');
 tag.children[0].textContent=hertz(p);
 tag.children[1].textContent=db(p.set);
 tag.children[2].textContent=db(v);
 // The keys move a slider, which reads its own value. A tap has the live line.
 if(by){art.setAttribute('aria-valuenow',i);art.setAttribute('aria-valuetext',words(p))}
 if(by==='tap')say.textContent=words(p);
 const left=art.offsetLeft+p.x*art.clientWidth/width-tag.offsetWidth/2;
 tag.style.left=Math.max(8,Math.min(stage.clientWidth-tag.offsetWidth-8,left))+'px';
 tag.style.top=art.offsetTop+Math.min(y,p.y+24*(p.after-p.set))*art.clientHeight/height-tag.offsetHeight-14+'px';
}
function nearest(e){
 const r=art.getBoundingClientRect(),x=(e.clientX-r.left)*width/r.width;
 return points.reduce((best,p,i)=>Math.abs(p.x-x)<Math.abs(points[best].x-x)?i:best,0);
}
art.tabIndex=0;
// Without this script the chart is a picture. With it the arrow keys walk the points, so it says so.
for(const [k,v] of Object.entries({role:'slider','aria-valuemin':0,'aria-valuemax':points.length-1,'aria-valuenow':0,'aria-valuetext':words(points[0])}))art.setAttribute(k,v);
art.setAttribute('aria-describedby','probehelp');
art.addEventListener('pointermove',e=>{if(e.pointerType==='mouse')inspect(nearest(e))});
art.addEventListener('pointerleave',e=>{if(e.pointerType==='mouse')inspect(-1)});
art.addEventListener('click',e=>inspect(nearest(e),'tap'));
art.addEventListener('blur',()=>inspect(-1));
art.addEventListener('keydown',e=>{
 if(e.key==='Escape'){inspect(-1);return}
 if(!['ArrowLeft','ArrowRight','Home','End'].includes(e.key))return;
 e.preventDefault();
 const i=e.key==='Home'?0:e.key==='End'?points.length-1:current<0?0:current+(e.key==='ArrowRight'?1:-1);
 inspect(Math.max(0,Math.min(points.length-1,i)),'keys');
});
document.addEventListener('pointerdown',e=>{if(!art.contains(e.target))inspect(-1)});

// Start when most of the line is visible. Waiting for all of it leaves people with the uncorrected state under a sentence about the corrected one.
const trough=document.createElement('i');
trough.style.cssText='position:absolute;bottom:30%;left:55%;width:1px;height:1px';
art.append(trough);
new IntersectionObserver(([e])=>{shown=e.isIntersecting}).observe(stage);
const intro=new IntersectionObserver(entries=>{
 if(!entries.some(e=>e.isIntersecting))return;
 intro.disconnect();
 timer=setTimeout(()=>choose(true,true),1200);
});
function select(after){
 intro.disconnect();
 choose(after);
}
$('.switch').hidden=false;
buttons.forEach(b=>b.addEventListener('click',()=>select(b.dataset.line==='after')));
still.addEventListener('change',()=>{if(still.matches)select(true)});
new ResizeObserver(()=>{
 const w=$('.loop').getBoundingClientRect().width;
 phoneScale=w?art.clientHeight/height*350/w:1;
 inspect(-1);paint();
}).observe(stage);
// The question can wrap. Keep the end of the second cable beside its first line.
const floor=stage.parentElement.querySelector('.floor'),ghost=floor.querySelector('.ghost'),ask=floor.querySelector('h3');
new ResizeObserver(()=>{
 const r=ghost.getBoundingClientRect();
 if(!r.height)return;
 const y=(ask.getBoundingClientRect().top-r.top+parseFloat(getComputedStyle(ask).lineHeight)/2)*224/r.height;
 ghost.querySelector('.cable').setAttribute('d',`M313 125C372 141 379 ${y} 440 ${y}`);
 ghost.querySelector('circle').setAttribute('cy',y);
}).observe(ask);
if(!still.matches){
 dots.fill(0);rise.fill(0);corrected=false;
 buttons.forEach(b=>b.setAttribute('aria-pressed',String(b.dataset.line==='before')));
 paint();intro.observe(trough);
}
})();
