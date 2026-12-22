// The recording in the first screen, the wave behind it and the two DAC scenes of "Why Contour?".
(()=>{
'use strict';
const words=JSON.parse(document.querySelector('#demo-text')?.textContent||'{}'),t=s=>words[s]||s;
const $=s=>document.querySelector(s),all=s=>[...document.querySelectorAll(s)],dsp=window.ContourDSP;
const band=(type,freqHz,gainDb,q)=>({type,freqHz,gainDb,q});
const WARM=[band('LOW_SHELF',105,4.5,.71),band('PEAK',2050,-3,1.3),band('HIGH_SHELF',6000,2,.71)];
const BASS=[band('LOW_SHELF',105,5,.7)];
const NIGHT=[band('LOW_SHELF',165,3,.71),band('PEAK',2600,-2,.8),band('HIGH_SHELF',6700,2.5,.71)];
const FLAT=[band('PEAK',1000,0,.71)];
function trace(values,w,h,amp,pad=0,n=128){
 let d='';
 for(let i=0;i<=n;i++)d+=(i?'L':'M')+(pad+i*(w-2*pad)/n).toFixed(2)+' '+(h/2-amp*values[Math.round(i*(values.length-1)/n)]).toFixed(2);
 return d;
}
const spark=bands=>'<svg class="spark" viewBox="0 0 74 28" aria-hidden="true"><path d="'+trace(dsp.responseDb(bands),74,28,1.38,2,70)+'"/></svg>';
const line=trace(dsp.responseDb(WARM),860,240,17);
$('.ribbons').innerHTML='<svg viewBox="0 0 860 240">'+Array.from({length:18},(_,k)=>'<path d="'+line+'" opacity="'+(.15+Math.sin(k/17*Math.PI)*.35).toFixed(2)+'" transform="translate(0 '+(k*5-42)+')"/>').join('')+'</svg>';
$('.pearl-line').innerHTML=spark(FLAT);

// A loop longer than 5 seconds needs a way to stop it. With reduced motion it waits on "On DAC". It also stops when the film opens.
const take=$('#take'),pause=$('#takepause');
const label=()=>{pause.textContent=take.paused?pause.dataset.play:pause.dataset.pause};
pause.hidden=false;pause.onclick=()=>{if(take.paused)take.play().catch(()=>{});else take.pause()};
take.addEventListener('play',label);take.addEventListener('pause',label);
if(matchMedia('(prefers-reduced-motion: reduce)').matches){take.autoplay=false;take.loop=false;take.poster='/media/home-send-end.webp';take.load()}
label();
$('.hero .watch')?.addEventListener('click',()=>take.pause());

// Three slots. Match HoldToSend: a preloaded slot ramps to 85% in 800 ms, finishes in 150 ms, then settles until 250 ms after the switch.
// The Melody stores a slot name in at most 8 characters, A-Z and 0-9 (FiioCodec.slotName), so the switcher shows short names the DAC keeps as they are.
const buttons=all('.slots button'),transfer=$('.slot-transfer'),names=['WARM','BASS','NIGHT'],curves=[WARM,BASS,NIGHT];
let timer;
function slot(k,animate=false){
 clearTimeout(timer);
 buttons.forEach((b,i)=>b.setAttribute('aria-pressed',String(k===i)));
 $('.slot-head span').textContent=names[k];$('.slotpath').innerHTML=spark(curves[k]);
 transfer.classList.remove('saving');
 const complete=()=>{
  transfer.classList.remove('saving');
  transfer.querySelector('span').textContent=t('ON DAC · SAFE TO UNPLUG');
  transfer.setAttribute('aria-label',names[k]+' '+t('on DAC. Safe to unplug.'));
 };
 if(!animate)return complete();
 // Fresh animation on consecutive taps. Only the latest tap may confirm.
 void transfer.offsetWidth;
 transfer.classList.add('saving');
 transfer.querySelector('span').textContent=t('READING THE DAC');
 transfer.setAttribute('aria-label',t('Switching to {name}').replace('{name}',names[k]));
 timer=setTimeout(complete,1050);
}
buttons.forEach((b,i)=>{b.textContent=names[i];b.onclick=()=>slot(i,true)});
slot(0);
})();
