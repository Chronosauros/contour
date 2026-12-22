(()=>{
'use strict';
const words=JSON.parse(document.querySelector('#demo-text')?.textContent || '{}');
const t=s=>words[s] || s;
const avatar={
  "flame": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-opacity=\"0.4\" d=\"M12 21.625C8.184 21.625 5.375 18.816 5.375 15.106C5.375 11.184 7.972 9.276 9.244 5.46C10.728 6.944 11.576 8.64 11.576 10.336C13.696 9.064 14.756 5.99 14.438 2.015C17.724 4.718 18.625 9.276 18.625 15.106C18.625 18.816 15.816 21.625 12 21.625Z\"/><path d=\"M12 21.5C9.375 21.5 7.75 19.5 7.75 17.25C7.75 14.375 9.875 12.625 12 10.125C14.125 12.625 16.25 14.375 16.25 17.25C16.25 19.5 14.625 21.5 12 21.5Z\"/></svg>\n",
  "speaker": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-rule=\"evenodd\" d=\"M8.25 2H15.75A3.25 3.25 0 0 1 19 5.25V18.75A3.25 3.25 0 0 1 15.75 22H8.25A3.25 3.25 0 0 1 5 18.75V5.25A3.25 3.25 0 0 1 8.25 2ZM7.4 14.5a4.6 4.6 0 1 0 9.2 0a4.6 4.6 0 1 0 -9.2 0ZM10.4 7.25a1.6 1.6 0 1 0 3.2 0a1.6 1.6 0 1 0 -3.2 0Z\"/><path fill-opacity=\"0.4\" d=\"M9 14.5a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z\"/></svg>\n",
  "leaf": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-rule=\"evenodd\" d=\"M4.5 19.5C4.5 10.2 9.8 4 20 4C20 14 14 19.5 4.5 19.5ZM8.095 16.895L15.095 9.895A0.7 0.7 0 0 0 14.105 8.905L7.105 15.905A0.7 0.7 0 0 0 8.095 16.895Z\"/><path fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.25\" stroke-linecap=\"round\" stroke-linejoin=\"round\" stroke-opacity=\"0.4\" d=\"M5 19L2.75 21.25\"/></svg>\n",
  "sun": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.25\" stroke-linecap=\"round\" stroke-linejoin=\"round\" stroke-opacity=\"0.4\" d=\"M12 4.25L12 2.5M17.48 6.52L18.718 5.282M19.75 12L21.5 12M17.48 17.48L18.718 18.718M12 19.75L12 21.5M6.52 17.48L5.282 18.718M4.25 12L2.5 12M6.52 6.52L5.282 5.282\"/><path d=\"M6.75 12a5.25 5.25 0 1 0 10.5 0a5.25 5.25 0 1 0 -10.5 0Z\"/></svg>\n",
  "moon": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-opacity=\"0.4\" d=\"M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0Z\"/><path d=\"M10.89 3.069A9 9 0 1 0 20.753 14.092A7.5 7.5 0 0 1 10.89 3.069Z\"/></svg>\n",
  "mic": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill=\"none\" stroke=\"currentColor\" stroke-width=\"2.25\" stroke-linecap=\"round\" stroke-linejoin=\"round\" stroke-opacity=\"0.4\" d=\"M5.75 10.5a6.25 6.25 0 0 0 12.5 0M12 16.75V21.5M8.5 21.5H15.5\"/><path d=\"M12 2H12A3.5 3.5 0 0 1 15.5 5.5V10.5A3.5 3.5 0 0 1 12 14H12A3.5 3.5 0 0 1 8.5 10.5V5.5A3.5 3.5 0 0 1 12 2Z\"/></svg>\n",
  "guitar": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-opacity=\"0.4\" d=\"M13.856 11.735L19.159 6.432A1.125 1.125 45 0 0 17.568 4.841L12.265 10.144A1.125 1.125 45 0 0 13.856 11.735Z\"/><path fill-rule=\"evenodd\" d=\"M7.54 12.226A4.75 4.75 45 1 0 11.774 16.46A3.5 3.5 45 1 0 7.54 12.226ZM7.616 14.121a1.6 1.6 45 1 0 2.263 2.263a1.6 1.6 45 1 0 -2.263 -2.263Z\"/><path d=\"M20.662 2.984L21.016 3.338A1.5 1.5 45 0 1 21.016 5.459L20.309 6.166A1.5 1.5 45 0 1 18.187 6.166L17.834 5.813A1.5 1.5 45 0 1 17.834 3.691L18.541 2.984A1.5 1.5 45 0 1 20.662 2.984Z\"/></svg>\n",
  "wave": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-opacity=\"0.4\" d=\"M2.875 10L2.875 14A1.375 1.375 0 0 0 5.625 14L5.625 10A1.375 1.375 0 0 0 2.875 10Z\"/><path d=\"M6.745 6.5L6.745 17.5A1.375 1.375 0 0 0 9.495 17.5L9.495 6.5A1.375 1.375 0 0 0 6.745 6.5Z\"/><path d=\"M10.625 3L10.625 21A1.375 1.375 0 0 0 13.375 21L13.375 3A1.375 1.375 0 0 0 10.625 3Z\"/><path d=\"M14.505 7L14.505 17A1.375 1.375 0 0 0 17.255 17L17.255 7A1.375 1.375 0 0 0 14.505 7Z\"/><path fill-opacity=\"0.4\" d=\"M18.375 10L18.375 14A1.375 1.375 0 0 0 21.125 14L21.125 10A1.375 1.375 0 0 0 18.375 10Z\"/></svg>\n",
  "headphones": "<svg aria-hidden=\"true\" xmlns=\"http://www.w3.org/2000/svg\" width=\"24\" height=\"24\" viewBox=\"0 0 24 24\" fill=\"currentColor\"><path fill-opacity=\"0.4\" d=\"M3 15V12.5A9 9 0 0 1 21 12.5V15H18.75V12.5A6.75 6.75 0 0 0 5.25 12.5V15Z\"/><path d=\"M5 13H6.25A2.5 2.5 0 0 1 8.75 15.5V19A2.5 2.5 0 0 1 6.25 21.5H5A2.5 2.5 0 0 1 2.5 19V15.5A2.5 2.5 0 0 1 5 13Z\"/><path d=\"M17.75 13H19A2.5 2.5 0 0 1 21.5 15.5V19A2.5 2.5 0 0 1 19 21.5H17.75A2.5 2.5 0 0 1 15.25 19V15.5A2.5 2.5 0 0 1 17.75 13Z\"/></svg>\n"
};
const $=s=>document.querySelector(s),all=s=>[...document.querySelectorAll(s)],dsp=window.ContourDSP;
const demo=$('.sim'),phone=$('.livephone'),graph=$('.graph'),hold=$('.press'),form=$('.profile-sheet'),nameInput=$('#profile-name');
const clone=v=>JSON.parse(JSON.stringify(v));
const clip=(v,l,h)=>Math.max(l,Math.min(h,v)),round=(v,n=1)=>Number(v.toFixed(n));
const band=(freqHz=1000,gainDb=0,q=1,type='PEAK')=>({type,freqHz,gainDb,q});
// One flat band, as the app's flatBand(): a profile always keeps at least one band.
const flat=()=>band(1000,0,.71);
const low=(f,g,q=.71)=>band(f,g,q,'LOW_SHELF'), high=(f,g,q=.71)=>band(f,g,q,'HIGH_SHELF');
const profile=(name,sub,icon,bands)=>({name,sub,icon,bands,pre:null});
const seeds=[
 profile('WARM','Everyday listening','flame',[low(105,4.5),band(2050,-3,1.3),high(6000,2)]),
 profile('BASS BOOST','Sub-bass lift','speaker',[low(105,5,.7)]),
 profile('SOFTER VOCALS','Relaxed upper mids','leaf',[band(3196,-3,.85),band(6001,-1.2,2.06)]),
 profile('TREBLE BOOST','Extra air & detail','sun',[high(7000,4,.7)]),
 profile('LATE NIGHT','Low-volume balance','moon',[low(165,3),band(2600,-2,.8),high(6700,2.5)]),
 profile('VOCAL FOCUS','Voices & podcasts','mic',[band(1300,2.6,.68),band(3700,1.3,1.7)]),
 profile('FLAT','Reference','wave',[flat()])
];
let lib,current,selected,sent,page,busy=false,history=[],future=[],held=null,timer,drag,editStart;
const currentProfile=()=>lib[current],active=()=>currentProfile().bands[selected];
const eqState=p=>JSON.stringify([p.bands,p.pre]);
const matches=p=>p.name===sent.name && eqState(p)===eqState(sent);
const reviewing=()=>document.documentElement.matches('.rv-m-mark,.rv-m-draw');
const signed=v=>(v>0?'+':'')+v.toFixed(1);
const grab=()=>({p:clone(currentProfile()),s:selected});
function record(s){
 if(!s||eqState(s.p)===eqState(currentProfile()))return;
 history.push(s);if(history.length>60)history.shift();future=[];edits()
}
function edits(){$('.undo').disabled=!history.length;$('.redo').disabled=!future.length}
function restore(from,to){
 if(busy||!from.length)return;
 to.push(grab());const prev=from.pop();lib[current]=prev.p;selected=prev.s;drawEditor();hint()
}
$('.undo').onclick=()=>restore(history,future);
$('.redo').onclick=()=>restore(future,history);
function hint(s){
 const eq=page==='eq',msg=s||(eq?(matches(currentProfile())?'On DAC. Edit a band':'Drag a point'):'Pick a profile or tap +');
 $('.notice').textContent=t(msg);
 $('.jump-tab').firstChild.textContent=t(eq?'Try Library':'Back to EQ')+' ';
}
function trace(values,w,h,amp,pad=0,n=128){
 let d='';
 for(let i=0;i<=n;i++){
  const y=h/2-amp*values[Math.round(i*(values.length-1)/n)];
  d+=(i?'L':'M')+(pad+i*(w-2*pad)/n).toFixed(2)+' '+y.toFixed(2);
 }return d
}
function spark(p){return '<svg class="spark" viewBox="0 0 74 28" aria-hidden="true"><path d="'+trace(dsp.responseDb(p.bands),74,28,1.38,2,70)+'"/></svg>'}
let frame;
function waves(vals){
 cancelAnimationFrame(frame);
 frame=requestAnimationFrame(()=>{
  const line=trace(vals,860,340,20);
  $('.ribbons').innerHTML='<svg viewBox="0 0 860 340"><defs><path id="curved-ribbon" d="'+line+'"/></defs>'+Array.from({length:18},(_,k)=>'<use href="#curved-ribbon" stroke="currentColor" opacity="'+(.15+Math.sin(k/17*Math.PI)*.35)+'" transform="translate(0 '+(k*5-27)+')"/>').join('')+'<circle cx="137" cy="'+(170-vals[81]*20)+'" r="6"/><circle cx="715" cy="'+(170-vals[425]*20)+'" r="6"/></svg>'
 })
}
function renderLib(){
 const list=$('.library-list');
 list.innerHTML=lib.map((p,i)=>'<button class="profile" data-profile="'+i+'" aria-pressed="'+(i===current)+'">'+avatar[p.icon]+'<span><strong></strong><small>'+(matches(p)?'<b>'+t('On DAC')+'</b> · ':'')+t(p.sub)+'</small></span>'+spark(p)+'</button>').join('');
 all('.profile').forEach((el,k)=>{el.querySelector('strong').textContent=lib[k].name;el.onclick=()=>{
  if(busy)return;
  if(current!==k){current=k;selected=0;history=[];future=[]}
  switchTo('eq');hint(matches(currentProfile())?'Already on DAC.':'Hold to send')
 }});
 $('.libstatus b').textContent=sent.name+' '+t('on DAC');
 const row=list.children[current];if(row&&(row.offsetTop<list.scrollTop||row.offsetTop+row.offsetHeight>list.scrollTop+list.clientHeight))list.scrollTop=row.offsetTop;
}
function centerPhone(){
 if(innerWidth>680||innerHeight<480)return;
 const r=demo.getBoundingClientRect();
 if(r.bottom>innerHeight-57||r.top<0)demo.scrollIntoView({block:'center',behavior:matchMedia('(prefers-reduced-motion:reduce)').matches?'instant':'smooth'})
}
function switchTo(next,center=true){
 if(busy||!form.hidden)return;
 stopHold();page=next;const eq=next==='eq';
 $('#eq-screen').hidden=!eq;$('#library-screen').hidden=eq;
 $('#eq-tab').setAttribute('aria-pressed',String(eq));$('#library-tab').setAttribute('aria-pressed',String(!eq));
 if(eq)drawEditor();else renderLib();
 hint();if(center)centerPhone();
}
$('#library-tab').onclick=()=>switchTo('library');$('#eq-tab').onclick=()=>switchTo('eq');
$('.copy-library').onclick=()=>{if(!busy){closeForm();switchTo('library');bringUp()}};
$('.copy-new').onclick=()=>{if(!busy){closeForm();switchTo('library');bringUp();$('.new-profile').click()}};
function bringUp(){const r=demo.getBoundingClientRect();if(r.top<0||r.bottom>innerHeight-54)demo.scrollIntoView({block:'center',behavior:'instant'})}
$('.jump-tab').onclick=()=>switchTo(page==='eq'?'library':'eq');
$('.new-profile').onclick=()=>{
 form.hidden=false;$('.library-page').inert=true;$('.tabbar').inert=true;
 nameInput.value='';nameInput.placeholder=t('PROFILE')+' '+(lib.length+1);$('.formhint').textContent=t('Start with a flat EQ.');
 nameInput.focus({preventScroll:true})
};
function closeForm(){form.hidden=true;$('.library-page').inert=false;$('.tabbar').inert=false}
$('.dismiss').onclick=()=>{closeForm();$('.new-profile').focus({preventScroll:true})};
form.onkeydown=e=>{if(e.key==='Escape')$('.dismiss').click()};
form.onsubmit=e=>{
 e.preventDefault();const n=nameInput.value.trim().toUpperCase().slice(0,16);
 if(!n||lib.some(p=>p.name===n)){$('.formhint').textContent=t('Give this profile a unique name.');nameInput.focus();return}
 lib.unshift(profile(n,'My EQ profile','headphones',[band()]));current=selected=0;history=[];future=[];
 closeForm();switchTo('eq');hint('Drag point 1')
};
const hzX=f=>12+276*Math.log10(f/20)/3,dbY=g=>72-g*5.2;
$('.gridlines').innerHTML=[50,100,200,500,1000,2000,5000,10000].map(f=>'<path d="M'+hzX(f)+' 0v144"/>'+(f===50||f===200||f===500?'':'<text x="'+hzX(f)+'" y="133" text-anchor="middle">'+(f<1000?f:f/1000+'K')+'</text>')).join('')+[-12,-6,0,6,12].map(g=>'<path d="M0 '+dbY(g)+'h300"/>'+(g?'<text x="9" y="'+(dbY(g)+(g===12?0:3))+'">'+(g>0?'+':'')+g+'</text>':'')).join('');
const ctl=[['freqHz',t('Freq'),'Hz',20,20000,1,true],['gainDb',t('Gain'),'dB',-12,10,.1],['q','Q','',.1,10,.01,true],['pre',t('Preamp'),'dB',-30,0,1]];
const controls=$('.adjustments');
for(const [key,title,unit,min,max,step,log] of ctl){
 const el=document.createElement('label');el.className='meterrow';el.dataset.key=key;
 el.innerHTML='<span class="meterlabel"><small>'+title+'</small><span><b></b><small>'+unit+'</small></span></span><span class="fader"><i></i><input aria-label="'+title+'" type="range" min="'+(log?0:min)+'" max="'+(log?1000:max)+'" step="'+(log?1:step)+'"></span>';
 if(key==='pre'){
  const group=document.createElement('div');group.className='preamp';group.append(el);group.insertAdjacentHTML('beforeend','<button class="automode" aria-pressed="true">'+t('Auto')+'</button>');controls.append(group)
 }else controls.append(el);
 const slider=el.querySelector('input');
 slider.addEventListener('pointerdown',()=>{editStart=grab()});
 slider.onkeydown=()=>{if(!editStart)editStart=grab()};
 slider.oninput=()=>{
  if(busy||reviewing())return;
  if(!editStart)editStart=grab();
  const maxN=key==='q'&&active().type!=='PEAK'?8:max;
  const v=log?round(min*Math.pow(maxN/min,slider.valueAsNumber/1000),key==='q'?2:0):slider.valueAsNumber;
  if(key==='pre')currentProfile().pre=v;else active()[key]=v;
  sync();hint()
 };
 const end=()=>{if(editStart){record(editStart);editStart=null}};
 slider.onchange=end;slider.onblur=end;slider.onpointercancel=end;slider.onpointerup=end
}
function sync(){
 const p=currentProfile(),b=active(),same=matches(p);
 // The TRN sends computed RBJ shelves. Keep S below the gain-dependent real-valued limit.
 for(const v of p.bands){
  if(v.type==='PEAK')continue;
  const a=10**(v.gainDb/40),limit=1/(1-2/(a+1/a));
  if(v.q>=limit-.001)v.q=Math.floor((limit-.001)*100)/100
 }
 const out=dsp.responseDb(p.bands);
 const pad=dsp.autoPreamp(p.bands);
 $('.eqline').setAttribute('d',trace(out,300,144,5.2,12,350));waves(out);
 $('.statusline').textContent=same?t('ON DAC'):'TRN BLACK PEARL';$('.statusline').classList.toggle('ok',same);
 hold.setAttribute('aria-label',t(same?'On DAC, safe to unplug':(pad< -30&&p.pre===null?'Reduce gain':'Hold to send')));
 hold.setAttribute('aria-disabled',String(same||pad< -30&&p.pre===null));
 $('button.press span').textContent=t(same?'On DAC · Safe to unplug':(pad< -30&&p.pre===null?'Reduce gain':'Hold to send'));
 all('.knot-btn').forEach((node,i)=>{
  const v=p.bands[i];node.style.left=hzX(v.freqHz)/3+'%';node.style.top=dbY(v.gainDb)/1.44+'%';
  node.setAttribute('aria-label',t('Band')+' '+(i+1)+', '+v.freqHz+' Hz, '+signed(v.gainDb)+' dB');
  node.setAttribute('aria-pressed',String(selected===i))
 });
 all('.chips button').forEach((btn,i)=>btn.setAttribute('aria-pressed',String(i===selected)));
 all('.type-picker button').forEach(el=>{el.disabled=!b;el.setAttribute('aria-pressed',String(el.dataset.filter===b?.type))});
 for(const [key,title,unit,min,max,step,log] of ctl){
  const row=$('.meterrow[data-key="'+key+'"]'),slider=row.querySelector('input');
  const hi=key==='q'&&b?.type!=='PEAK'?8:max;
  const val=key==='pre'?(p.pre??pad):b?.[key],none=val==null;
  const t=none?0:clip(log?Math.log(val/min)/Math.log(hi/min):(val-min)/(hi-min),0,1);
  const pretty=none?'—':key==='gainDb'?signed(val):key==='q'?val.toFixed(2):String(val);
  row.querySelector('b').textContent=pretty;slider.disabled=none||(key==='pre'&&p.pre===null);
  slider.value=log?Math.round(t*1000):none?min:val;
  slider.setAttribute('aria-valuetext',pretty+' '+unit);
  row.querySelector('.fader i').style.width=t*100+'%';
 }
 $('.automode').setAttribute('aria-pressed',String(p.pre===null));edits();
}
function choose(k){
 selected=k;sync();const chip=$('.chips').children[selected];
 if(chip) $('.chips').scrollLeft=chip.offsetLeft-($('.chips').clientWidth-chip.offsetWidth)/2;
}
function drawEditor(){
 const p=currentProfile();
 $('#eq-name').textContent=p.name;$('#eq-name').style.fontSize=p.name.length>11?'13px':p.name.length>7?'16px':'22px';
 $('.knots').innerHTML=p.bands.map((v,k)=>'<button type="button" class="knot-btn" tabindex="0"><span>'+(k+1)+'</span></button>').join('');
 $('.chips').innerHTML=p.bands.map((v,k)=>'<button aria-label="'+t('Select band')+' '+(k+1)+'">'+(k+1)+'</button>').join('');
 // The last band stays, as in the app: "-" is off while it is the only band.
 $('.removeband').disabled=p.bands.length<=1;
 $('.addband').disabled=p.bands.length>=10;
 all('.chips button').forEach((b,k)=>b.onclick=()=>choose(k));
 all('.knot-btn').forEach((n,k)=>{
  n.onclick=()=>choose(k);
  n.onkeydown=e=>{
   if(!e.key.startsWith('Arrow'))return;e.preventDefault();choose(k);
   change(()=>{const b=active();
    if(e.key==='ArrowLeft'||e.key==='ArrowRight')b.freqHz=clip(Math.round(b.freqHz*(e.key==='ArrowRight'?1.06:.94)),20,20000);
    else b.gainDb=round(clip(b.gainDb+(e.key==='ArrowUp'?.1:-.1),-12,10))},false)
  }
 });choose(selected)
}
function change(fn,rebuild=true){
 if(busy||reviewing())return;
 const prev=grab();fn();record(prev);if(rebuild)drawEditor();else sync();hint()
}
$('.automode').onclick=()=>change(()=>{const p=currentProfile();p.pre=p.pre===null?Math.max(-30,dsp.autoPreamp(p.bands)):null},false);
// CLEAR EQ: back to one flat band and AUTO preamp, as the app's clearEq.
$('.clear-eq').onclick=()=>change(()=>{const p=currentProfile();p.bands=[flat()];p.pre=null;selected=0});
$('.removeband').onclick=()=>change(()=>{const bs=currentProfile().bands;if(bs.length<=1)return;bs.splice(selected,1);selected=Math.max(0,selected-1)});
$('.addband').onclick=()=>change(()=>{
 const bs=currentProfile().bands;if(bs.length>=10)return;
 const f=[20,...bs.map(b=>b.freqHz).sort((a,b)=>a-b),20000];let freq=1000,max=0;
 if(bs.length) for(let j=1;j<f.length;j++)if(f[j]/f[j-1]>max){max=f[j]/f[j-1];freq=Math.round(Math.sqrt(f[j]*f[j-1]))}
 selected=bs.length;bs.push(band(freq))
});
all('.type-picker button').forEach(el=>el.onclick=()=>change(()=>{
 const b=active();b.type=el.dataset.filter;if(b.type!=='PEAK')b.q=Math.min(8,b.q)
},false));
graph.onpointerdown=e=>{
 if(reviewing()||busy||e.button!==0||!e.isPrimary)return;
 const n=e.target.closest('.knot-btn');if(!n)return;
 const k=all('.knot-btn').indexOf(n);
 choose(k);n.setPointerCapture(e.pointerId);const r=graph.getBoundingClientRect();
 drag={id:e.pointerId,x:e.clientX,y:e.clientY,w:r.width,h:r.height,source:grab(),f:active().freqHz,g:active().gainDb};
 graph.classList.add('dragging')
};
graph.onpointermove=e=>{
 if(!drag||e.pointerId!==drag.id)return;
 const dx=(e.clientX-drag.x)*300/drag.w,dy=(e.clientY-drag.y)*144/drag.h;
 active().freqHz=clip(Math.round(drag.f*Math.pow(10,dx*3/276)),20,20000);
 active().gainDb=round(clip(drag.g-dy/5.2,-12,10));
 sync();hint('Hold to send')
};
function drop(e){if(!drag||e.pointerId!==drag.id)return;graph.classList.remove('dragging');record(drag.source);drag=null}
graph.onpointerup=graph.onlostpointercapture=graph.onpointercancel=drop;
function showBadge(){$('.pearl-now').textContent=sent.name;$('.pearl-line').innerHTML=spark(sent)}
function stopHold(brief=false){
 if(held===null)return;
 clearTimeout(timer);held=null;hold.classList.remove('holding');
 if(brief)hint('Hold until it fills')
}
function send(){
 stopHold();busy=true;demo.classList.add('is-sending');$('.editor').inert=true;$('.tabbar').inert=true;
 $('button.press span').textContent=t('Saving to DAC');hint(t('Saving {name}…').replace('{name}',()=>currentProfile().name));$('.jump-tab').hidden=true;
 setTimeout(()=>{$('button.press span').textContent=t('Checking');hint('Reading back the EQ…')},460);
 setTimeout(()=>{
  sent=clone(currentProfile());showBadge();busy=false;
  demo.classList.remove('is-sending');$('.editor').inert=false;$('.tabbar').inert=false;$('.jump-tab').hidden=false;
  sync();hint('Saved and verified.')
 },960)
}
function start(id){
 if(held!==null||busy||reviewing()||hold.getAttribute('aria-disabled')==='true')return;
 held=id;hold.classList.add('holding');timer=setTimeout(send,700)
}
hold.onpointerdown=e=>{if(!reviewing()&&e.isPrimary&&e.button===0){hold.setPointerCapture(e.pointerId);start(e.pointerId)}};
hold.oncontextmenu=e=>e.preventDefault();
hold.onpointermove=e=>{if(e.pointerId===held){const r=hold.getBoundingClientRect();if(e.clientX<r.left-10||e.clientX>r.right+10||e.clientY<r.top-10||e.clientY>r.bottom+10)stopHold()}};
hold.onpointerup=hold.onpointercancel=hold.onlostpointercapture=e=>{if(e.pointerId===held)stopHold(e.type==='pointerup')};
hold.onkeydown=e=>{if(['Enter',' '].includes(e.key)){e.preventDefault();if(!e.repeat)start('key')}};
hold.onkeyup=e=>{if(['Enter',' '].includes(e.key)){e.preventDefault();if(held==='key')stopHold(true)}};
hold.onclick=e=>{if(e.detail===0&&!e.pointerType)start('assistive')};
hold.onblur=()=>{if(held==='key')stopHold()};
window.addEventListener('blur',()=>stopHold());
document.addEventListener('visibilitychange',()=>{if(document.hidden)stopHold()});
// Match HoldToSend: a preloaded slot ramps to 85% in 800 ms,
// finishes in 150 ms, then settles until 250 ms after the switch.
const slotButtons = all('.slots button');
const transfer = $('.slot-transfer');
const slotLabel = $('.slot-head span');
let slotTimer;
// The three slots hold library profiles (their curves). The Melody stores a slot name in at most 8 characters, A-Z and 0-9
// (FiioCodec.slotName), so the switcher shows short names the DAC keeps as they are.
const slotSeeds = [seeds[0], seeds[1], seeds[4]];
const slotNames = ['WARM', 'BASS', 'NIGHT'];
slotButtons.forEach((b, i) => b.textContent = slotNames[i]);
function slot(k, animate = false) {
  clearTimeout(slotTimer);
  const title = slotNames[k];
  slotButtons.forEach((b, i) => b.setAttribute('aria-pressed', String(k === i)));
  slotLabel.textContent = title;
  $('.slotpath').innerHTML = spark(slotSeeds[k]);
  transfer.classList.remove('saving');
  const complete = () => {
    transfer.classList.remove('saving');
    transfer.querySelector('span').textContent = t('ON DAC · SAFE TO UNPLUG');
    transfer.setAttribute('aria-label', title + ' ' + t('on DAC. Safe to unplug.'));
  };
  if (!animate) return complete();
  // Fresh animation on consecutive taps. Only the latest tap may confirm.
  void transfer.offsetWidth;
  transfer.classList.add('saving');
  transfer.querySelector('span').textContent = t('READING THE DAC');
  transfer.setAttribute('aria-label', t('Switching to {name}').replace('{name}', title));
  slotTimer = setTimeout(complete, 1050);
}
slotButtons.forEach((b, i) => b.onclick = () => slot(i, true));
function reset(){
 if(busy)return;
 stopHold();closeForm();lib=clone(seeds);sent=clone(lib[6]);selected=current=0;history=[];future=[];slot(0);showBadge();switchTo('eq',false)
}
$('.reset-demo').onclick=reset;reset();
})();
