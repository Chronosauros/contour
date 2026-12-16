(()=>{
'use strict';
const $=(s,r=document)=>r.querySelector(s), $$=(s,r=document)=>[...r.querySelectorAll(s)];
const root=document.documentElement;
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
// The slot icon in the Three slots note follows the slot picked in the scene.
const slotNote=$('.slotsnote'),slotBtns=$$('.slots button');
if(slotNote&&slotBtns.length){
 const mark=()=>{const k=Math.max(0,slotBtns.findIndex(b=>b.getAttribute('aria-pressed')==='true'));$$('.sl',slotNote).forEach((el,i)=>el.classList.toggle('on',i===k))};
 mark();new MutationObserver(mark).observe($('.slots'),{attributes:true,attributeFilter:['aria-pressed'],subtree:true});
}
const layer=$('.film-layer'),video=$('video',layer),cue=$('.cue',layer),scrub=$('input',layer),pause=$('.pause',layer),exit=$('.exit',layer);
// Timed to the actual recording, including the DS3 read-back.
const cues = [
 [0, 'Custom2 is on the DS3'],
 [1.46, 'Pick WARM from Library'],
 [3.58, 'Drag the low shelf'],
 [7.65, 'Set preamp to AUTO'],
 [10.18, 'Hold to send'],
 [12.45, 'Saving WARM to the DS3'],
 [17.87, 'WARM is on the DS3']
];
let caller;
function paint(){
 const time=video.currentTime;
 const title=cues.filter(([s])=>s<=time).pop()[1];
 if(cue.textContent!==title)cue.textContent=title;
 $('output',layer).textContent='0:'+String(Math.floor(time)).padStart(2,'0');scrub.value=time;
 pause.textContent=video.ended?'Replay':video.paused?'Play':'Pause';
 scrub.setAttribute('aria-valuetext', Math.floor(time)+' seconds · '+title);
}
async function run(){try{await video.play()}catch(err){if(!layer.hidden){paint();cue.innerHTML='<a href="https://contoureq.app/guide/" class="link">Open the video guide</a>'}}}
for(const ev of ['timeupdate','seeked','playing','pause','ended'])video.addEventListener(ev,paint);
$$('.watch').forEach(b=>b.onclick=()=>{
 caller=b;layer.hidden=false;root.classList.add('showing');
 video.currentTime=0;paint();exit.focus({preventScroll:true});run();
});
exit.onclick=()=>{video.pause();layer.hidden=true;root.classList.remove('showing');caller.focus({preventScroll:true})};
layer.addEventListener('click',e=>{if(e.target===layer)exit.click()});
document.addEventListener('keydown',e=>{
 if(layer.hidden||$('.rv-pop')||e.defaultPrevented)return;
 if(e.key==='Escape')exit.click();
 if(e.key==='Tab'&&(e.target===exit&&e.shiftKey||e.target===scrub&&!e.shiftKey)){
 e.preventDefault();(e.shiftKey?scrub:exit).focus()}
});
pause.onclick=()=>{if(video.paused){if(video.ended)video.currentTime=0;run()}else video.pause()};
video.onclick=()=>pause.click();scrub.oninput=()=>{video.currentTime=Number(scrub.value);paint()};
})();
(()=>{
 const plot=document.querySelector('#plot'),label=document.querySelector('.reading'),buttons=[...document.querySelectorAll('.switch button')];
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
  if(i<0){label.textContent=corrected()?'With Contour, the measured points follow the target.':'Before correction, the DS3 plays wider peaks.';return}
  const p=points[i];p.el?.classList.add('inspected');
  label.textContent=Math.round(p.f).toLocaleString('en-US')+' Hz · Target '+val(p.t)+' · '+(p.el?'Measured '+val(corrected()?p.a:p.b):'No sample')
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
