/* Contour films: a phone recording with a narrator, chapters, captions and one live picture beside it.
   Dark line = the profile on the phone. Orange line = the EQ the DAC is using. A send turns one into the other, at the pace of the real progress bar.
   ContourFilm(root, data): data comes from out/<film>.json plus { src, poster, vtt, gear:[{t,src,alt,aim}], text }. */
{
const EQ={flat:[],warm:[{"k": "LOW_SHELF", "f": 105, "g": 4.5, "q": 0.71}, {"k": "PEAK", "f": 2050, "g": -3, "q": 1.3}, {"k": "HIGH_SHELF", "f": 6000, "g": 2, "q": 0.71}]};
const ease=(t,a,b)=>{const x=Math.min(1,Math.max(0,(t-a)/(b-a)));return x*x*(3-2*x)};
const settle=(t,a,d)=>{const x=(t-a)/d;return x<=0?0:x>=1.6?1:1-Math.exp(-5.2*x)*Math.cos(7*x)};
const gainAt=(b,f)=>{ // RBJ biquads at 48 kHz, the same math as the app
 const w=2*Math.PI*f/48e3,w0=2*Math.PI*b.f/48e3,A=10**(b.g/40),c=Math.cos(w0),al=Math.sin(w0)/(2*b.q),s=2*Math.sqrt(A)*al;let n,d;
 if(b.k==='LOW_SHELF'){n=[A*(A+1-(A-1)*c+s),2*A*(A-1-(A+1)*c),A*(A+1-(A-1)*c-s)];d=[A+1+(A-1)*c+s,-2*(A-1+(A+1)*c),A+1+(A-1)*c-s]}
 else if(b.k==='HIGH_SHELF'){n=[A*(A+1+(A-1)*c+s),-2*A*(A-1+(A+1)*c),A*(A+1+(A-1)*c-s)];d=[A+1-(A-1)*c+s,2*(A-1-(A+1)*c),A+1-(A-1)*c-s]}
 else{n=[1+al*A,-2*c,1-al*A];d=[1+al/A,-2*c,1-al/A]}
 const m=p=>{const r=p[0]+p[1]*Math.cos(w)+p[2]*Math.cos(2*w),i=p[1]*Math.sin(w)+p[2]*Math.sin(2*w);return r*r+i*i};return 10*Math.log10(m(n)/m(d))};
const N=150,FQ=[...Array(N+1)].map((_,i)=>20*1000**(i/N));
const clone=b=>b.map(x=>({...x}));
const ICON={play:'<svg viewBox="0 0 24 24" aria-hidden="true"><path class="on" d="M11 5 6 9H3v6h3l5 4zM15.5 9a4.2 4.2 0 0 1 0 6M18.4 6.4a8 8 0 0 1 0 11.2"/><path class="off" d="M11 5 6 9H3v6h3l5 4zM16 9.5l5 5M21 9.5l-5 5"/></svg>',cc:'<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="2.5" y="5" width="19" height="14" rx="3.5"/><path d="M10.4 10.4a2.3 2.3 0 1 0 0 3.2M17 10.4a2.3 2.3 0 1 0 0 3.2"/><path class="off" d="M3 21 21 3"/></svg>'};
window.ContourFilm=(root,D)=>{
 const T=D.text,esc=s=>s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
 root.classList.add('cf');
 root.innerHTML=`<canvas aria-hidden="true"></canvas><canvas class="cf-zoom" aria-hidden="true"></canvas><div class="cf-side"><div><p class="cf-title" role="heading" aria-level="3">${esc(D.title)}</p><p class="cf-sub">${esc(D.subtitle)}</p>${D.note?`<p class="cf-sub cf-note">${esc(D.note)}</p>`:''}</div><ol class="cf-steps" aria-label="${esc(T.chapters)}">${D.chapters.map(c=>`<li><button type="button">${esc(c.label)}</button></li>`).join('')}</ol><div class="cf-ctl"><button type="button" class="cf-pp">${esc(T.pause)}</button><button type="button" class="cf-snd ic" aria-pressed="true" aria-label="${esc(T.sound)}">${ICON.play}</button><button type="button" class="cf-cc ic" aria-pressed="true" aria-label="${esc(T.captions)}">${ICON.cc}</button><button type="button" class="cf-x">${esc(T.close)}</button></div></div><div class="cf-phone"><div class="cf-glass"><div class="cf-bar" aria-hidden="true"><span>12:30</span><svg viewBox="0 0 60 14" fill="currentColor"><path d="M0 12h3V8.5H0zM4.5 12h3V6h-3zM9 12h3V3.5H9zM13.5 12h3V1h-3zM27 12.5 19.6 5.1a10.5 10.5 0 0 1 14.8 0z"/><rect x="39" y="2.5" width="18" height="9" rx="2.6" fill="none" stroke="currentColor" stroke-width="1.3"/><rect x="41" y="4.5" width="11.5" height="5" rx="1.2"/></svg></div><div class="cf-view"><video playsinline preload="none" poster="${D.poster}" src="${D.src}" aria-label="${esc(D.description)}"><track kind="captions" srclang="${D.lang??'en'}" label="${esc(T.captions)}" src="${D.vtt}"></video><i class="cf-lens"></i></div></div></div><div class="cf-gear">${D.gear.map(g=>`<img src="${g.src}" alt="${esc(g.alt)}">`).join('')}</div><p class="cf-cap" aria-hidden="true"></p>`;
 const q=s=>root.querySelector(s),v=q('video'),cv=q('canvas'),cx=cv.getContext('2d'),phone=q('.cf-phone'),gear=q('.cf-gear'),imgs=[...gear.children],cap=q('.cf-cap'),pp=q('.cf-pp'),steps=[...root.querySelectorAll('.cf-steps button')];
 // parts of the app screen, as shares of the picture: left, top, right, bottom
 // and how far each one is lifted: scale on a wide stage, scale on a phone
 const PART={row:[.032,.1275,.968,.1995,1.42,1.2],device:[.036,.083,.565,.111,1.75,1.6],list:[.032,.1275,.968,.6455,1.05,1.04],undo:[.51,.013,.7,.066,2.1,1.9],preamp:[.032,.6975,.748,.76,1.75,1.5],middleSlot:[.347,.777,.653,.8335,1.9,1.8],lastSlot:[.758,.777,.964,.8335,1.9,1.8],send:[.032,.8455,.968,.911,1.3,1.18]},lens=q('.cf-lens'),zoom=q('.cf-zoom'),zx=zoom.getContext('2d');let zoomed=null;
 const calm=matchMedia('(prefers-reduced-motion:reduce)');
 // D.read = [start, end] of the read-back: the write front finishes at its start, the light returns until its end
 // what the phone shows and what the DAC uses, as a function of film time
 const send=D.send,s0=send[0][0],s1=send.at(-1)[0],prog=t=>{if(t<=s0)return 0;for(let i=1;i<send.length;i++)if(t<send[i][0]){const[a,x]=send[i-1],[b,y]=send[i];return x+(y-x)*(t-a)/(b-a)}return 1},full=prog(D.read[0]),wrote=t=>Math.min(1,prog(t)/full);
 const warmAt=t=>{const b=clone(EQ.warm);for(const e of D.edit){const x=e.undo?0:Math.min(1,Math.max(0,(t-e.t0)/(e.t1-e.t0)));if(t<e.t0)continue;if(e.undo){const y=settle(t,e.t0,.42);b[0].f=e.f0+(e.f1-e.f0)*y;b[0].g=e.g0+(e.g1-e.g0)*y}else{b[0].f=e.f0*(e.f1/e.f0)**x;b[0].g=e.g0+(e.g1-e.g0)*x}}return b};
 const resp=(name,t)=>{const a=new Float32Array(N+1);if(name==='flat')return a;for(const b of warmAt(t))for(let i=0;i<=N;i++)a[i]+=gainAt(b,FQ[i]);return a};
 const lane=(key,t)=>{let k=0;D.wave.forEach((w,i)=>{if(w[key]!==undefined&&t>=w.t)k=i});const now=D.wave[k],pr=D.wave.slice(0,k).filter(w=>w[key]!==undefined).at(-1),y=pr?settle(t,now.t,.55):1,a=resp(now[key],t);if(y===1||!pr)return a;const b=resp(pr[key],t);return a.map((x,i)=>b[i]+(x-b[i])*y)};
 const memo=new Map(),phoneEq=t=>{const k=Math.round(t*120);let r=memo.get(k);if(!r){if(memo.size>900)memo.clear();r=lane('phone',k/120);memo.set(k,r)}return r};
 const final=()=>phoneEq(s1);
 let W=0,H=0,dpr=1,G={},vt=0,vw=0;const face=getComputedStyle(root).fontFamily;
 const box=e=>{const a=e.getBoundingClientRect(),b=root.getBoundingClientRect();return{x:a.left-b.left,y:a.top-b.top,w:a.width,h:a.height}};
 const layout=()=>{W=root.clientWidth;H=root.clientHeight;if(!W)return;dpr=Math.min(2.5,devicePixelRatio||1);cv.width=W*dpr;cv.height=H*dpr;const p=box(phone),g=box(gear),wide=g.x>p.x+p.w;
  G=wide?{x0:p.x+p.w-26,x1:W+8,y:H*.35,db:H*.0215,wide,p,g}:{x0:-4,x1:W+4,y:p.y+p.h+58,db:4.6,wide,p,g};draw()};
 const now=()=>{const c=v.currentTime;if(v.paused)return c;const n=performance.now();if(c!==vt){vt=c;vw=n}return c+Math.min(.05,(n-vw)/1000)};
 const line=(a,off=0,k=1)=>{cx.beginPath();for(let i=0;i<=N;i++){const x=G.x0+(G.x1-G.x0)*i/N,y=G.y+off-a[i]*G.db*k;i?cx.lineTo(x,y):cx.moveTo(x,y)}};
 const draw=()=>{
  if(!W)return;G.p=box(phone);G.g=box(gear);const t=now(),idle=calm.matches?0:performance.now()/1000,s=wrote(t),done=t>=s1-.01,ph=phoneEq(t),k=G.wide?1:.8;
  cx.setTransform(dpr,0,0,dpr,0,0);cx.clearRect(0,0,W,H);cx.lineJoin=cx.lineCap='round';
  // ribbons: older moments of the same curve, so an edit rolls through them like a wave
  const R=G.wide?20:8;for(let i=R;i>0;i--){const a=phoneEq(Math.max(0,t-i*.03)),b=calm.matches?0:Math.sin(idle*.7+i*.42)*1.6*k;line(a,(i*9.5+i*i*.42)*k+b,1-i*.022);cx.strokeStyle=`rgba(60,48,38,${(.17*(1-i/(R+1))**1.3).toFixed(3)})`;cx.lineWidth=1.1;cx.stroke()}
  // lift under the bass
  const base=G.y;let top=0;for(const x of ph)top=Math.max(top,x);
  cx.beginPath();cx.moveTo(G.x0,base);for(let i=0;i<=N*.55;i++)cx.lineTo(G.x0+(G.x1-G.x0)*i/N,base-Math.max(0,ph[i])*G.db);cx.lineTo(G.x0+(G.x1-G.x0)*.55,base);cx.closePath();const gr=cx.createLinearGradient(0,base-top*G.db,0,base);gr.addColorStop(0,'rgba(240,122,58,.26)');gr.addColorStop(1,'rgba(240,122,58,.03)');cx.fillStyle=gr;cx.fill();
  cx.strokeStyle='#d9d3cc';cx.lineWidth=1;cx.setLineDash([2,6]);cx.beginPath();cx.moveTo(G.x0,base);cx.lineTo(G.x1,base);cx.stroke();cx.setLineDash([]);
  line(ph);cx.strokeStyle='#1d1b19';cx.lineWidth=G.wide?3.4:2.6;cx.stroke();
  // the DAC's curve: old EQ, then the new one behind the moving front
  const old=lane('dac',t),nw=final(),fr=s*1.08-.04,dac=done?nw:s?old.map((x,i)=>{const m=ease(fr-i/N,-.035,.035);return x+(nw[i]-x)*m}):old;
  const pulse=done?Math.exp(-(t-s1)*2.2):0;cx.save();cx.shadowColor='rgba(240,122,58,.75)';cx.shadowBlur=(G.wide?14:9)+22*pulse;line(dac);cx.strokeStyle='#f07a3a';cx.lineWidth=(G.wide?5:3.8)+3*pulse;cx.stroke();cx.restore();
  // light runs from the front into the DAC
  const cur=D.gear.reduce((m,g,i)=>t>=g.t?i:m,0),aim=D.gear[cur].aim,ax=G.g.x+G.g.w*aim[0],ay=G.g.y+G.g.w*aim[1];
  if(s&&!calm.matches){const M=G.wide?84:44;for(let i=0;i<M;i++){const u0=(i+.5)/M*.97;let a=s0,b=s1;for(let j=0;j<16;j++){const m=(a+b)/2;wrote(m)<u0?a=m:b=m}const u=(t-a)/(.95+.5*((i*7)%10)/10);if(u<=0||u>=1)continue;const n=Math.round(u0*N),x=G.x0+(G.x1-G.x0)*u0,y=G.y-nw[n]*G.db,e=u*u*(3-2*u),mx=x+(ax-x)*.35+((i*13)%17-8)*3,my=y+(ay-y)*.12+40*k,X=(1-e)**2*x+2*e*(1-e)*mx+e*e*ax,Y=(1-e)**2*y+2*e*(1-e)*my+e*e*ay;cx.globalAlpha=Math.sin(Math.PI*u)**.6*.9;cx.fillStyle=i%3?'#f07a3a':'#ffb27f';cx.beginPath();cx.arc(X,Y,(1.5+(i%4)*.55)*k,0,7);cx.fill()}cx.globalAlpha=1}
  if(s>0&&s<.985){const n=Math.min(N,Math.max(0,fr*N)),i=Math.floor(n),x=G.x0+(G.x1-G.x0)*n/N,y=G.y-(dac[i]??0)*G.db,r=(G.wide?30:20)*(1+.12*Math.sin(idle*11)),g=cx.createRadialGradient(x,y,0,x,y,r);g.addColorStop(0,'rgba(255,244,234,1)');g.addColorStop(.18,'rgba(255,170,110,.95)');g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(x,y,r,0,7);cx.fill()}
  // read back: a light returns along the new curve while the bar waits near its end
  const [r0,r1]=D.read;if(t>r0&&t<r1){const u=1-ease(t,r0,r1),n=Math.round(u*N),x=G.x0+(G.x1-G.x0)*u,y=G.y-nw[n]*G.db;cx.save();cx.beginPath();for(let i=Math.max(0,n-7);i<=Math.min(N,n+7);i++){const X=G.x0+(G.x1-G.x0)*i/N,Y=G.y-nw[i]*G.db;i===Math.max(0,n-7)?cx.moveTo(X,Y):cx.lineTo(X,Y)}cx.shadowColor='#f07a3a';cx.shadowBlur=G.wide?34:20;cx.strokeStyle='#f58b4e';cx.lineWidth=G.wide?19:12;cx.stroke();cx.shadowBlur=0;cx.strokeStyle='#fff7f0';cx.lineWidth=G.wide?7:4.5;cx.stroke();cx.restore()}
  // the DAC glows with what it holds
  const lit=done?1:s*.75;if(lit){const r=G.g.w*(.17+.05*pulse),a=lit*(.62+.08*Math.sin(idle*2.4)),g=cx.createRadialGradient(ax,ay,r*.12,ax,ay,r*1.7);g.addColorStop(0,`rgba(240,122,58,${a})`);g.addColorStop(.4,`rgba(240,122,58,${a*.42})`);g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(ax,ay,r*1.7,0,7);cx.fill()}
  // every app: music, film and game feed the same curve
  if(D.apps&&t>D.apps){const Q=[[.36,'M9 18V5l10-2v13M9 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0M19 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0'],[.56,'M4 4h16v16H4zM10 8.5v7l6-3.5z'],[.76,'M7 7h10a5 5 0 0 1 5 5v2.5a3 3 0 0 1-5.4 1.8L15.5 15h-7l-1.1 1.3A3 3 0 0 1 2 14.500V12a5 5 0 0 1 5-5M7 10v3M5.500 11.500h3M16 10.500v0M18 12.500v0']],rad=G.wide?27:17;
   Q.forEach(([u,d],i)=>{const a=settle(t,D.apps+i*.22,.5);if(a<=0)return;const n=Math.round(u*N),x=G.x0+(G.x1-G.x0)*u,yc=G.y-dac[n]*G.db,y=yc-(G.wide?78:34)-(1-a)*18;cx.globalAlpha=Math.min(1,a);cx.strokeStyle='#f07a3a';cx.lineWidth=2;cx.setLineDash([1,7]);cx.lineDashOffset=-idle*26;cx.beginPath();cx.moveTo(x,y+rad);cx.lineTo(x,yc-4);cx.stroke();cx.setLineDash([]);cx.save();cx.shadowColor='#2a160838';cx.shadowBlur=18;cx.shadowOffsetY=6;cx.fillStyle='#fff';cx.beginPath();cx.arc(x,y,rad*Math.max(.01,a),0,7);cx.fill();cx.restore();cx.save();cx.translate(x,y);const z=rad*.046*a;cx.scale(z,z);cx.translate(-12,-12);cx.strokeStyle='#1d1b19';cx.lineWidth=1.8;cx.stroke(new Path2D(d));cx.restore();cx.globalAlpha=1})}
  // names, only while the two curves differ
  let diff=0;for(let i=0;i<=N;i++)diff=Math.max(diff,Math.abs(ph[i]-dac[i]));const show=ease(diff,.6,2)*(s>0&&!done?1-ease(s,.5,.9):1);
  cx.font=`600 ${G.wide?15:12.5}px ${face}`;cx.textBaseline='middle';const lx=G.wide?G.x0+48:14,i0=G.wide?9:4;
  if(show>.02&&G.wide){cx.globalAlpha=show;const tag=(s,y,c)=>{const w=cx.measureText(s).width;cx.fillStyle='#ffffffe8';cx.beginPath();cx.roundRect(lx-8,y-13,w+30,26,9);cx.fill();cx.fillStyle=c;cx.beginPath();cx.arc(lx+3,y,4.5,0,7);cx.fill();cx.fillStyle='#1d1b19';cx.fillText(s,lx+14,y+1)};const own=(D.tags??[]).find(g=>t>=g.t0&&t<g.t1);tag(own?T[own.name]:T.onPhone,G.y-ph[i0]*G.db-26,'#1d1b19');tag(D.gear[cur].tag,G.y-dac[i0]*G.db+24,'#f07a3a');cx.globalAlpha=1}
  cx.fillStyle='#8d867e';cx.font=`600 ${G.wide?13:11.5}px ${face}`;const ty=G.wide?H*.045+14:G.y-46;if(G.wide||!(D.apps&&t>D.apps))[[T.bass,.13],[T.voice,.55],[T.treble,.86]].forEach(([s,u])=>{cx.textAlign='center';cx.fillText(s,G.x0+(G.x1-G.x0)*u,ty)});cx.textAlign='left';
  // page state
  const fo=(D.focus??[]).find(f=>t>=f.t0&&t<f.t1);lens.classList.toggle('in',!!fo);
  if(fo){const r=PART[fo.on],pv=box(v),w=(r[2]-r[0])*pv.w,h=(r[3]-r[1])*pv.h,x=pv.x+r[0]*pv.w,y=pv.y+r[1]*pv.h,z=Math.min(r[G.wide?4:5],(W-16)/w);
   if(zoomed!==fo){zoomed=fo;lens.style.cssText=`left:${r[0]*100}%;top:${r[1]*100}%;width:${(r[2]-r[0])*100}%;height:${(r[3]-r[1])*100}%`;zoom.style.transition='none';zoom.className='cf-zoom';zoom.style.transform='none';zoom.width=Math.round(w*z*dpr);zoom.height=Math.round(h*z*dpr);zoom.style.borderRadius=Math.min(h/2.2,pv.w*.05)+'px';void zoom.offsetWidth;zoom.style.transition=''}
   zoom.style.left=x+'px';zoom.style.top=y+'px';zoom.style.width=w+'px';zoom.style.height=h+'px';
   const left=Math.min(Math.max(8,x-(G.wide?6:(z-1)*w/2)),W-8-w*z);zoom.classList.add('in');zoom.style.transform=`translateX(${left-x}px) scale(${z})`;
   if(v.readyState>1)zx.drawImage(v,r[0]*v.videoWidth,r[1]*v.videoHeight,(r[2]-r[0])*v.videoWidth,(r[3]-r[1])*v.videoHeight,0,0,zoom.width,zoom.height)}
  else if(zoomed){zoomed=null;zoom.classList.remove('in');zoom.style.transform='none'}
  imgs.forEach((im,i)=>{im.className=i===cur?'in':i<cur?'gone':''});
  let c=0;D.chapters.forEach((x,i)=>{if(t>=x.t-.02)c=i});steps.forEach((b,i)=>{const on=i===c;if(on!==b.hasAttribute('aria-current')){on?b.setAttribute('aria-current','step'):b.removeAttribute('aria-current');if(on&&b.parentNode.parentNode.scrollWidth>b.parentNode.parentNode.clientWidth)b.parentNode.parentNode.scrollTo({left:b.parentNode.offsetLeft-b.parentNode.parentNode.offsetLeft-16,behavior:calm.matches?'auto':'smooth'})}b.classList.toggle('past',i<c);if(on){const e=D.chapters[i+1]?.t??D.length;b.style.setProperty('--f',Math.min(100,(t-D.chapters[i].t)/(e-D.chapters[i].t)*100)+'%')}});
 };
 const idle=()=>root.classList.toggle('waits',v.paused&&v.currentTime<.05);for(const e of ['play','pause','seeked','loadeddata'])v.addEventListener(e,idle);
 let raf=0;const loop=()=>{raf=0;if(root.hidden)return;draw();raf=requestAnimationFrame(loop)},wake=()=>{if(!raf&&!root.hidden)raf=requestAnimationFrame(loop)};
 const tr=v.textTracks[0];tr.mode='hidden';const cue=()=>{cap.textContent=[...(tr.activeCues??[])].map(c=>c.text).join(' ')};tr.addEventListener('cuechange',cue);
 const play=()=>{if(v.ended)v.currentTime=0;return v.play().catch(()=>{pp.textContent=T.play;idle()})};
 v.addEventListener('play',()=>{pp.textContent=T.pause;wake()});v.addEventListener('pause',()=>{pp.textContent=v.ended?T.again:T.play});v.addEventListener('seeked',draw);
 pp.onclick=phone.onclick=()=>v.paused?play():v.pause();
 q('.cf-snd').onclick=e=>{v.muted=!v.muted;e.currentTarget.setAttribute('aria-pressed',!v.muted)};q('.cf-cc').onclick=e=>{const off=root.classList.toggle('nocap');e.currentTarget.setAttribute('aria-pressed',!off)};
 steps.forEach((b,i)=>b.onclick=()=>{v.currentTime=D.chapters[i].t+.01;play()});
 new ResizeObserver(layout).observe(root);imgs.forEach(i=>i.decode?.().then(layout,()=>{}));document.fonts?.ready.then(draw);
 const api={video:v,open(){root.hidden=false;layout();wake();return play()},close(){v.pause();root.hidden=true},draw};q('.cf-x').onclick=()=>root.dispatchEvent(new Event('filmclose'));
 return api};
// page: two narrated recordings, each on its own white stage (film-stage.js), built at the first click. One plays at a time.
// It unfolds under the first screen; in Another DAC on the home page it widens from the photo over the whole story.
const $=s=>document.querySelector(s),filmData=JSON.parse($('#film-data')?.textContent||'null');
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
  reveal(el);if(story)el.querySelector('.cf-pp').focus({preventScroll:true});
 }
 const buttons=[...document.querySelectorAll('[data-film]')];buttons.forEach(b=>b.addEventListener('click',()=>b.getAttribute('aria-expanded')==='true'?close():open(b)));
 document.querySelectorAll('[data-show]').forEach(b=>b.addEventListener('click',()=>{if(now?.story)close()}));
 // Escape belongs to the film only while the focus is on it, its button or nowhere.
 document.addEventListener('keydown',e=>{const f=document.activeElement;if(now&&e.key==='Escape'&&!e.defaultPrevented&&(now.el.contains(f)||f===now.btn||f===document.body))close(true)});
 // A link to #video opens the film. The browser lets the narrator speak only after a click, so it may wait on Play.
 const linked=()=>{if(location.hash!=='#video'||buttons.length!==1||now)return;open(buttons[0]);const top=()=>now&&scrollTo({top:now.el.getBoundingClientRect().top+scrollY-20,behavior:'instant'});top();setTimeout(top,120)};
 document.readyState==='complete'?linked():addEventListener('load',linked);addEventListener('hashchange',linked);
}
}
