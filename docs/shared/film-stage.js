/* Contour films: a phone recording with a narrator, chapters, captions and one live picture beside it.
   Dark line = the profile on the phone. Orange line = the EQ the DAC is using. A send turns one into the other, at the pace of the real progress bar.
   ContourFilm(root, data): data comes from films.json plus { src, poster, vtt, gear:[{t,src,alt,aim,usb}], text }.
   Optional, per film: eq {name:[bands]} (its own curves beside flat and warm), sent (the curve the DAC ends up with, when it is not the one on the phone),
   plug {t0,t1} (the DAC slides in, its cable reaches the phone at t1), clock {t0,t1} (real seconds of the send), dots {t,from,to} (a point per band, moving from one curve to the other),
   pair {t0,t1,phone,dac,gap} (both curves named, their largest difference beside them), legend (names the two lines on a phone too), echo [[t0,t1]] (the light of the read-back once more), parts (its own places on the screen), next {id,label} (one button after the last frame; it sends contour-film-next from the stage, detail {id}, and the page opens that film). */
{
const CURVES={flat:[],warm:[{"k": "LOW_SHELF", "f": 105, "g": 4.5, "q": 0.71}, {"k": "PEAK", "f": 2050, "g": -3, "q": 1.3}, {"k": "HIGH_SHELF", "f": 6000, "g": 2, "q": 0.71}]};
const ease=(t,a,b)=>{const x=Math.min(1,Math.max(0,(t-a)/(b-a)));return x*x*(3-2*x)};
const settle=(t,a,d)=>{const x=(t-a)/d;return x<=0?0:x>=1.6?1:1-Math.exp(-5.2*x)*Math.cos(7*x)};
const gainAt=(b,f)=>{ // RBJ biquads at 48 kHz, the same math as the app; slope: the shelf form of the DACs that play Contour's coefficients (Micro)
 const w=2*Math.PI*f/48e3,w0=2*Math.PI*b.f/48e3,A=10**(b.g/40),c=Math.cos(w0),al=b.slope?Math.sin(w0)/2*Math.sqrt((A+1/A)*(1/b.q-1)+2):Math.sin(w0)/(2*b.q),s=2*Math.sqrt(A)*al;let n,d;
 if(b.k==='LOW_SHELF'){n=[A*(A+1-(A-1)*c+s),2*A*(A-1-(A+1)*c),A*(A+1-(A-1)*c-s)];d=[A+1+(A-1)*c+s,-2*(A-1+(A+1)*c),A+1+(A-1)*c-s]}
 else if(b.k==='HIGH_SHELF'){n=[A*(A+1+(A-1)*c+s),-2*A*(A-1+(A+1)*c),A*(A+1+(A-1)*c-s)];d=[A+1-(A-1)*c+s,2*(A-1-(A+1)*c),A+1-(A-1)*c-s]}
 else{n=[1+al*A,-2*c,1-al*A];d=[1+al/A,-2*c,1-al/A]}
 const m=p=>{const r=p[0]+p[1]*Math.cos(w)+p[2]*Math.cos(2*w),i=p[1]*Math.sin(w)+p[2]*Math.sin(2*w);return r*r+i*i};return 10*Math.log10(m(n)/m(d))};
const kept=new Map(),bandOf=(b,FQ)=>{const k=[b.k,b.f,b.g,b.q,b.slope,FQ.length].join();let r=kept.get(k);if(!r){if(kept.size>160)kept.clear();kept.set(k,r=Float64Array.from(FQ,f=>gainAt(b,f)))}return r};
const grid=n=>[...Array(n+1)].map((_,i)=>20*1000**(i/n)),N=150;
const clone=b=>b.map(x=>({...x}));
const ICON={play:'<svg viewBox="0 0 24 24" aria-hidden="true"><path class="on" d="M11 5 6 9H3v6h3l5 4zM15.5 9a4.2 4.2 0 0 1 0 6M18.4 6.4a8 8 0 0 1 0 11.2"/><path class="off" d="M11 5 6 9H3v6h3l5 4zM16 9.5l5 5M21 9.5l-5 5"/></svg>',cc:'<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="2.5" y="5" width="19" height="14" rx="3.5"/><path d="M10.4 10.4a2.3 2.3 0 1 0 0 3.2M17 10.4a2.3 2.3 0 1 0 0 3.2"/><path class="off" d="M3 21 21 3"/></svg>'};
// the phone's screen on a canvas, one canvas pixel per screen pixel, lined up with the screen's grid
const picture=(v,c)=>{const x=c.getContext('2d');let w=0,h=0;return(src,dpr,moved=true)=>{if(moved||!w){const p=c.parentNode.getBoundingClientRect();w=Math.round(p.width*dpr);h=Math.round(p.height*dpr);if(!w)return;if(c.width!==w||c.height!==h){c.width=w;c.height=h}
 const l=Math.round(p.left*dpr)/dpr-p.left,t=Math.round(p.top*dpr)/dpr-p.top;c.style.cssText=`left:${l}px;top:${t}px;width:${w/dpr}px;height:${h/dpr}px`}if(!src||src===v&&v.readyState<2)return;x.imageSmoothingQuality='high';x.drawImage(src,0,0,w,h)}};
// One loop per stage. While a video plays, the stage is drawn once per picture of that video: on a 120 or 175 Hz screen anything more only repeats it. `still` draws a second go to what moves while the film waits. Nothing is drawn out of sight.
const pulse=(root,source,draw,still=0)=>{let raf=0,last=0,fresh=true,seen=true,on=null;const frames='requestVideoFrameCallback' in HTMLVideoElement.prototype;
 const mark=v=>{if(v!==on)return;fresh=true;v.requestVideoFrameCallback(()=>mark(v))},loop=n=>{raf=0;if(root.hidden||!seen)return;const v=source(),run=!v.paused&&!v.ended;if(v!==on){on=v;if(frames)v.requestVideoFrameCallback(()=>mark(v));fresh=true}
  if(run?fresh||!frames||n-last>90:still&&n-last>=1000/still-3){fresh=false;last=n;draw()}if(run||still)raf=requestAnimationFrame(loop)},wake=()=>{fresh=true;if(!raf&&!root.hidden)raf=requestAnimationFrame(loop)};
 new IntersectionObserver(([e])=>{seen=e.isIntersecting;if(seen)wake()}).observe(root);return wake};
// the curves of a film as a function of its time: what the phone shows, what the DAC uses, how far the send is
const model=(D,N)=>{
 const FQ=grid(N);
 const EQ={...CURVES,...D.eq};
 const send=D.send,s0=send[0][0],s1=send.at(-1)[0],prog=t=>{if(t<=s0)return 0;for(let i=1;i<send.length;i++)if(t<send[i][0]){const[a,x]=send[i-1],[b,y]=send[i];return x+(y-x)*(t-a)/(b-a)}return 1},full=prog(D.read[0]),wrote=t=>Math.min(1,prog(t)/full);
 const eqAt=(name,t)=>{const c=clone(EQ[name]);for(const e of D.edit??[]){if((e.eq??'warm')!==name)continue;const b=[c[e.band??0]],x=e.undo?0:Math.min(1,Math.max(0,(t-e.t0)/(e.t1-e.t0)));if(t<e.t0)continue;if(e.undo){const y=settle(t,e.t0,.42);b[0].f=e.f0+(e.f1-e.f0)*y;b[0].g=e.g0+(e.g1-e.g0)*y}else{b[0].f=e.f0*(e.f1/e.f0)**x;b[0].g=e.g0+(e.g1-e.g0)*x}}return c};
 const resp=(name,t)=>{const a=new Float32Array(N+1);for(const b of eqAt(name,t)){const r=bandOf(b,FQ);for(let i=0;i<=N;i++)a[i]+=r[i]}return a};
 const lane=(key,t)=>{let k=0;D.wave.forEach((w,i)=>{if(w[key]!==undefined&&t>=w.t)k=i});const now=D.wave[k],pr=D.wave.slice(0,k).filter(w=>w[key]!==undefined).at(-1),y=pr?settle(t,now.t,.55):1,a=resp(now[key],t);if(y===1||!pr)return a;const b=resp(pr[key],t);return a.map((x,i)=>b[i]+(x-b[i])*y)};
 const memo=new Map(),phoneEq=t=>{const k=Math.round(t*120);let r=memo.get(k);if(!r){if(memo.size>900)memo.clear();r=lane('phone',k/120);memo.set(k,r)}return r};
 let sent=null;const final=()=>D.sent?sent??=resp(D.sent,s1):phoneEq(s1);
 return{EQ,send,s0,s1,prog,wrote,eqAt,resp,lane,phoneEq,final,N,FQ}};
const classic=(root,D)=>{
 const T=D.text,esc=s=>s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
 root.classList.add('cf');
 root.classList.toggle('plugs',!!D.plug);root.innerHTML=`<canvas aria-hidden="true"></canvas><canvas class="cf-zoom" aria-hidden="true"></canvas><div class="cf-side"><div><p class="cf-title" role="heading" aria-level="3">${esc(D.title)}</p><p class="cf-sub">${esc(D.subtitle)}</p>${D.note?`<p class="cf-sub cf-note">${esc(D.note)}</p>`:''}</div><ol class="cf-steps" aria-label="${esc(T.chapters)}">${D.chapters.map(c=>`<li><button type="button">${esc(c.label)}</button></li>`).join('')}</ol><div class="cf-ctl"><button type="button" class="cf-pp">${esc(T.pause)}</button><button type="button" class="cf-snd ic" aria-pressed="true" aria-label="${esc(T.sound)}">${ICON.play}</button><button type="button" class="cf-cc ic" aria-pressed="true" aria-label="${esc(T.captions)}">${ICON.cc}</button><button type="button" class="cf-x">${esc(T.close)}</button></div></div><div class="cf-phone"><div class="cf-glass"><div class="cf-bar" aria-hidden="true"><span>12:30</span><svg viewBox="0 0 60 14" fill="currentColor"><path d="M0 12h3V8.5H0zM4.5 12h3V6h-3zM9 12h3V3.5H9zM13.5 12h3V1h-3zM27 12.5 19.6 5.1a10.5 10.5 0 0 1 14.8 0z"/><rect x="39" y="2.5" width="18" height="9" rx="2.6" fill="none" stroke="currentColor" stroke-width="1.3"/><rect x="41" y="4.5" width="11.5" height="5" rx="1.2"/></svg></div><div class="cf-view"><video playsinline preload="none" poster="${D.poster}" src="${D.src}" aria-label="${esc(D.description)}"><track kind="captions" srclang="${D.lang??'en'}" label="${esc(T.captions)}" src="${D.vtt}"></video><canvas class="cf-pic" aria-hidden="true"></canvas><i class="cf-lens"></i></div></div></div><div class="cf-gear">${D.gear.map(g=>`<img src="${g.src}" alt="${esc(g.alt)}">`).join('')}</div><p class="cf-cap" aria-hidden="true"></p>${D.next?`<div class="cf-next" hidden><button type="button">${esc(D.next.label)}</button></div>`:''}`;
 const q=s=>root.querySelector(s),v=q('video'),cv=q('canvas'),cx=cv.getContext('2d'),phone=q('.cf-phone'),gear=q('.cf-gear'),imgs=[...gear.children],cap=q('.cf-cap'),pp=q('.cf-pp'),steps=[...root.querySelectorAll('.cf-steps button')];
 // parts of the app screen, as shares of the picture: left, top, right, bottom
 // and how far each one is lifted: scale on a wide stage, scale on a phone
 const PART={row:[.032,.1275,.968,.1995,1.42,1.2],device:[.036,.083,.565,.111,1.75,1.6],list:[.032,.1275,.968,.6455,1.05,1.04],undo:[.51,.013,.7,.066,2.1,1.9],preamp:[.032,.6975,.748,.76,1.75,1.5],middleSlot:[.347,.777,.653,.8335,1.9,1.8],lastSlot:[.758,.777,.964,.8335,1.9,1.8],send:[.032,.8455,.968,.911,1.3,1.18],graph:[.030,.085,.970,.3765,1.55,1.24,1],name:[.030,.008,.375,.0765,1.6,1.4],toast:[.030,.0745,.970,.131,1.08,1.06],hold:[.030,.8405,.970,.903,1.3,1.18],...D.parts},lens=q('.cf-lens'),zoom=q('.cf-zoom'),zx=zoom.getContext('2d'),pic=picture(v,q('.cf-pic'));let zoomed=null;
 const calm=matchMedia('(prefers-reduced-motion:reduce)');
 // D.read = [start, end] of the read-back: the write front finishes at its start, the light returns until its end
 // what the phone shows and what the DAC uses, as a function of film time
 const {EQ,send,s0,s1,prog,wrote,eqAt,resp,lane,phoneEq,final}=model(D,N);
 const dots=!D.dots?[]:(()=>{const pos=f=>Math.log(f/20)/Math.log(1000),B=EQ[D.dots.to],A=EQ[D.dots.from].map((b,i)=>({i,u:pos(b.f),c:B.reduce((m,x)=>Math.abs(Math.log(x.f/b.f))<Math.abs(Math.log(m.f/b.f))?x:m)}));
  for(const c of B){const g=A.filter(a=>a.c===c),mid=g.reduce((m,a)=>m+a.u,0)/g.length,to=pos(c.f);let a=s0,b=s1;for(let j=0;j<18;j++){const m=(a+b)/2;wrote(m)*1.08-.04<to?a=m:b=m}g.forEach((x,k)=>{x.to=to;x.at=a;x.off=g.length>1?k-(g.length-1)/2:0;x.lead=g.length>1;if(g.length>1)x.u=mid})}return A})();
 let W=0,H=0,dpr=1,G={},vt=0,vw=0;const face=getComputedStyle(root).fontFamily;
 const box=e=>{const a=e.getBoundingClientRect(),b=root.getBoundingClientRect();return{x:a.left-b.left,y:a.top-b.top,w:a.width,h:a.height}};
 const layout=()=>{W=root.clientWidth;H=root.clientHeight;if(!W)return;dpr=Math.min(3,devicePixelRatio||1);cv.width=W*dpr;cv.height=H*dpr;const p=box(phone),g=box(gear),wide=g.x>p.x+p.w;
  G=wide?{x0:p.x+p.w-26,x1:W+8,y:H*.35,db:H*.0215,wide,p,g}:{x0:-4,x1:W+4,y:p.y+p.h+66,db:4.6,wide,p,g};G.txt=Math.max(...[...root.querySelectorAll('.cf-sub')].map(e=>{const r=document.createRange();r.selectNodeContents(e);return r.getBoundingClientRect().right-root.getBoundingClientRect().left}));draw()};
 // a cable from the phone's port to the DAC, for a film that starts with plugging in
 const PL=D.plug,live=t=>PL?ease(t,PL.t1,PL.t1+.55):1;
 const cable=(t,k)=>{const g=D.gear[0],m=G.p.w/300,hit=settle(t,PL.t1-.42,.42),off=(1-hit)*(G.wide?46:74)*m,px=G.p.x+G.p.w/2,py=G.p.y+G.p.h+off,ux=G.g.x+G.g.w*g.usb[0],uy=G.g.y+G.g.w*g.usb[1],hw=36*m,hh=(G.wide?34:28)*m,a=ease(t,PL.t0,PL.t0+.35);if(!a)return;
  cx.globalAlpha=a;const path=()=>{cx.beginPath();cx.moveTo(px,py+hh-2);if(G.wide){cx.bezierCurveTo(px,py+hh+34*m,px+60*m,py+hh+20*m-off*.6,px+130*m,py+hh-34*m-off*.5);cx.bezierCurveTo(px+215*m,py+hh-100*m-off*.4,ux-120*m,uy+66*m,ux+6,uy)}else cx.bezierCurveTo(px,py+hh+34,ux-46,uy-36,ux+4,uy)};
  path();cx.strokeStyle='#24211e';cx.lineWidth=9*m;cx.stroke();cx.save();cx.translate(0,-1.6*m);path();cx.strokeStyle='#5d574f';cx.lineWidth=1.8*m;cx.stroke();cx.restore();
  const tip=cx.createLinearGradient(px-14*m,0,px+14*m,0);tip.addColorStop(0,'#8d8780');tip.addColorStop(.35,'#efece8');tip.addColorStop(1,'#9b958d');cx.fillStyle=tip;cx.beginPath();cx.roundRect(px-14*m,py-25*m,28*m,29*m,[6*m,6*m,0,0]);cx.fill();
  const hd=cx.createLinearGradient(px-hw/2,0,px+hw/2,0);hd.addColorStop(0,'#1a1816');hd.addColorStop(.3,'#4a453f');hd.addColorStop(1,'#1f1c1a');cx.fillStyle=hd;cx.beginPath();cx.roundRect(px-hw/2,py,hw,hh,[5*m,5*m,10*m,10*m]);cx.fill();
  // contact: a light leaves the port and runs down the cable into the DAC
  const q=t-PL.t1;if(q>0&&q<1.5&&!calm.matches){const f=Math.exp(-q*4),g=cx.createRadialGradient(px,py,0,px,py,90*m);g.addColorStop(0,`rgba(240,122,58,${.75*f})`);g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(px,py,90*m,0,7);cx.fill();
   const L=G.wide?560*m:220;path();cx.save();cx.shadowColor='#f07a3a';cx.shadowBlur=16;cx.strokeStyle='#ffb27f';cx.lineWidth=4*m;cx.setLineDash([46*m,4000]);cx.lineDashOffset=-L*ease(q,0,.85);cx.globalAlpha=a*(1-ease(q,.75,1));cx.stroke();cx.restore()}
  cx.setLineDash([]);cx.globalAlpha=1};
 const now=()=>{const c=v.currentTime;if(v.paused)return c;const n=performance.now();if(c!==vt){vt=c;vw=n}return c+Math.min(.05,(n-vw)/1000)};
 const line=(a,off=0,k=1)=>{cx.beginPath();for(let i=0;i<=N;i++){const x=G.x0+(G.x1-G.x0)*i/N,y=G.y+off-a[i]*G.db*k;i?cx.lineTo(x,y):cx.moveTo(x,y)}};
 const draw=()=>{
  if(!W)return;const t=now();if(PL){const u=settle(t,PL.t0,.95),n=t>PL.t1?Math.exp(-(t-PL.t1)*9)*Math.sin((t-PL.t1)*26):0;gear.style.transform=`translate(${(1-u)*150}px,${(1-u)*46}px)`;phone.style.transform=n?`translateY(${(-5*n).toFixed(2)}px)`:''}
  pic(v,dpr);G.p=box(phone);G.g=box(gear);const idle=calm.matches?0:performance.now()/1000,s=wrote(t),done=t>=s1-.01,ph=phoneEq(t),k=G.wide?1:.8;
  cx.setTransform(dpr,0,0,dpr,0,0);cx.clearRect(0,0,W,H);cx.lineJoin=cx.lineCap='round';
  // ribbons: older moments of the same curve, so an edit rolls through them like a wave
  const R=G.wide?20:8;for(let i=R;i>0;i--){const a=phoneEq(Math.max(0,t-i*.03)),b=calm.matches?0:Math.sin(idle*.7+i*.42)*1.6*k;line(a,(i*9.5+i*i*.42)*k+b,1-i*.022);cx.strokeStyle=`rgba(60,48,38,${(.17*(1-i/(R+1))**1.3).toFixed(3)})`;cx.lineWidth=1.1;cx.stroke()}
  // lift under the bass
  const base=G.y;let top=0;for(const x of ph)top=Math.max(top,x);
  cx.beginPath();cx.moveTo(G.x0,base);for(let i=0;i<=N*.55;i++)cx.lineTo(G.x0+(G.x1-G.x0)*i/N,base-Math.max(0,ph[i])*G.db);cx.lineTo(G.x0+(G.x1-G.x0)*.55,base);cx.closePath();const gr=cx.createLinearGradient(0,base-top*G.db,0,base);gr.addColorStop(0,'rgba(240,122,58,.26)');gr.addColorStop(1,'rgba(240,122,58,.03)');cx.fillStyle=gr;cx.fill();
  cx.strokeStyle='#d9d3cc';cx.lineWidth=1;cx.setLineDash([2,6]);cx.beginPath();cx.moveTo(G.x0,base);cx.lineTo(G.x1,base);cx.stroke();cx.setLineDash([]);
  const PR=D.pair,both=PR?ease(t,PR.t0,PR.t0+.5)*(1-ease(t,PR.t1-.4,PR.t1)):0;
  line(ph);cx.strokeStyle='#1d1b19';cx.lineWidth=(G.wide?3.4:2.6)+both*(G.wide?8.6:5);cx.stroke();
  // the DAC's curve: old EQ, then the new one behind the moving front
  const old=lane('dac',t),nw=final(),fr=s*1.08-.04,dac=done?nw:s?old.map((x,i)=>{const m=ease(fr-i/N,-.035,.035);return x+(nw[i]-x)*m}):old;
  const pulse=done?Math.exp(-(t-s1)*2.2):0;cx.save();cx.shadowColor='rgba(240,122,58,.75)';cx.shadowBlur=(G.wide?14:9)+22*pulse;cx.globalAlpha=live(t);line(dac);cx.strokeStyle='#f07a3a';cx.lineWidth=(G.wide?5:3.8)+3*pulse;cx.stroke();cx.restore();
  if(PL)cable(t,k);
  // light runs from the front into the DAC
  const cur=D.gear.reduce((m,g,i)=>t>=g.t?i:m,0),aim=D.gear[cur].aim,ax=G.g.x+G.g.w*aim[0],ay=G.g.y+G.g.w*aim[1];
  if(s&&!calm.matches){const M=G.wide?84:44;for(let i=0;i<M;i++){const u0=(i+.5)/M*.97;let a=s0,b=s1;for(let j=0;j<16;j++){const m=(a+b)/2;wrote(m)<u0?a=m:b=m}const u=(t-a)/(.95+.5*((i*7)%10)/10);if(u<=0||u>=1)continue;const n=Math.round(u0*N),x=G.x0+(G.x1-G.x0)*u0,y=G.y-nw[n]*G.db,e=u*u*(3-2*u),mx=x+(ax-x)*.35+((i*13)%17-8)*3,my=y+(ay-y)*.12+40*k,X=(1-e)**2*x+2*e*(1-e)*mx+e*e*ax,Y=(1-e)**2*y+2*e*(1-e)*my+e*e*ay;cx.globalAlpha=Math.sin(Math.PI*u)**.6*.9;cx.fillStyle=i%3?'#f07a3a':'#ffb27f';cx.beginPath();cx.arc(X,Y,(1.5+(i%4)*.55)*k,0,7);cx.fill()}cx.globalAlpha=1}
  if(s>0&&s<.985){const n=Math.min(N,Math.max(0,fr*N)),i=Math.floor(n),x=G.x0+(G.x1-G.x0)*n/N,y=G.y-(dac[i]??0)*G.db,r=(G.wide?30:20)*(1+.12*Math.sin(idle*11)),g=cx.createRadialGradient(x,y,0,x,y,r);g.addColorStop(0,'rgba(255,244,234,1)');g.addColorStop(.18,'rgba(255,170,110,.95)');g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(x,y,r,0,7);cx.fill()}
  // read back: a light returns along the new curve while the bar waits near its end
  for(const [r0,r1] of [D.read,...(D.echo??[])])if(t>r0&&t<r1){const u=1-ease(t,r0,r1),n=Math.round(u*N),x=G.x0+(G.x1-G.x0)*u,y=G.y-nw[n]*G.db;cx.save();cx.beginPath();for(let i=Math.max(0,n-7);i<=Math.min(N,n+7);i++){const X=G.x0+(G.x1-G.x0)*i/N,Y=G.y-nw[i]*G.db;i===Math.max(0,n-7)?cx.moveTo(X,Y):cx.lineTo(X,Y)}cx.shadowColor='#f07a3a';cx.shadowBlur=G.wide?34:20;cx.strokeStyle='#f58b4e';cx.lineWidth=G.wide?19:12;cx.stroke();cx.shadowBlur=0;cx.strokeStyle='#fff7f0';cx.lineWidth=G.wide?7:4.5;cx.stroke();cx.restore()}
  // the DAC glows with what it holds
  const lit=done?1:Math.max(s*.75,PL&&t>PL.t1?Math.exp(-Math.max(0,t-PL.t1-.8)*1.6)*ease(t,PL.t1+.55,PL.t1+.85)*.7:0);if(lit){const r=G.g.w*(.17+.05*pulse),a=lit*(.62+.08*Math.sin(idle*2.4)),g=cx.createRadialGradient(ax,ay,r*.12,ax,ay,r*1.7);g.addColorStop(0,`rgba(240,122,58,${a})`);g.addColorStop(.4,`rgba(240,122,58,${a*.42})`);g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(ax,ay,r*1.7,0,7);cx.fill()}
  // every device it is plugged into: a phone, a laptop and a tablet over the same curve
  if(D.apps&&t>D.apps){const Q=[[.36,'M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3M11 18h2'],[.56,'M5.5 5.5h13v9.5h-13zM2.5 18.5h19'],[.76,'M4.5 5h15A1.5 1.5 0 0 1 21 6.5v11a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5v-11A1.5 1.5 0 0 1 4.5 5M18 11v2']],small=H<520,rad=G.wide&&!small?27:17;
   Q.forEach(([u,d],i)=>{const a=settle(t,D.apps+i*.22,.5);if(a<=0)return;const n=Math.round(u*N),x=G.x0+(G.x1-G.x0)*u,yc=G.y-dac[n]*G.db,y=yc-(G.wide?small?50:78:34)-(1-a)*18;cx.globalAlpha=Math.min(1,a);cx.strokeStyle='#f07a3a';cx.lineWidth=2;cx.setLineDash([1,7]);cx.lineDashOffset=-idle*26;cx.beginPath();cx.moveTo(x,y+rad);cx.lineTo(x,yc-4);cx.stroke();cx.setLineDash([]);cx.save();cx.shadowColor='#2a160838';cx.shadowBlur=18;cx.shadowOffsetY=6;cx.fillStyle='#fff';cx.beginPath();cx.arc(x,y,rad*Math.max(.01,a),0,7);cx.fill();cx.restore();cx.save();cx.translate(x,y);const z=rad*.046*a;cx.scale(z,z);cx.translate(-12,-12);cx.strokeStyle='#1d1b19';cx.lineWidth=1.8;cx.stroke(new Path2D(d));cx.restore();cx.globalAlpha=1})}
  // a point per band: the profile's own bands, then the ones the DAC got. Bands that end as one stand apart first and join within .7 s of the front reaching them
  if(D.dots&&t>D.dots.t&&t<(D.dots.t1??1e9))for(const q of dots){const z=settle(t,D.dots.t+q.i*.05,.45);if(z<=0)continue;const m=ease(t,q.at,q.at+.7),gap=(G.wide?19:11)/(G.x1-G.x0),u0=q.u+q.off*gap,u=u0+(q.to-u0)*m,n=Math.min(N,Math.max(0,Math.round(u*N))),y=G.y-(ph[n]+(dac[n]-ph[n])*m)*G.db,R=(G.wide?7.5:4.6)*Math.max(.01,z)*(1+.6*Math.sin(Math.PI*m)*(q.off||q.lead?1:.5)),hot=t>q.at+.12;
    cx.beginPath();cx.arc(G.x0+(G.x1-G.x0)*u,y,R,0,7);cx.fillStyle=hot?'#f07a3a':'#fff';cx.fill();cx.lineWidth=G.wide?3:2;cx.strokeStyle=hot?'#fff':'#1d1b19';cx.stroke()}
  // the seconds of the send, at real speed
  if(D.clock&&t>D.clock.t0-.3){const C=D.clock,a=ease(t,C.t0-.3,C.t0),q=(Math.min(C.t1,Math.max(C.t0,t))-C.t0).toFixed(1),end=t>=C.t1?Math.exp(-(t-C.t1)*2.6):0,z=G.wide?W<1000?42:58:30,wd=[...q].reduce((m,c)=>m+(c==='.'?z*.26:z*.6),0)+z*.36,x=G.wide?G.x0+48:W-14-wd,y=G.wide?Math.min(G.y+118*H/820,PL?G.g.y+G.g.w*D.gear[0].usb[1]-48:1e9):G.g.y+G.g.h*.62;cx.globalAlpha=a;cx.textBaseline='alphabetic';cx.textAlign='center';cx.font=`500 ${z}px ${face}`;cx.fillStyle=end>.02?`rgb(${29+211*end|0},${27+95*end|0},${25+33*end|0})`:'#1d1b19';let X=x;for(const c of q){const w=c==='.'?z*.26:z*.6;cx.fillText(c,X+w/2,y);X+=w}cx.textAlign='left';cx.font=`500 ${z*.5}px ${face}`;cx.fillText('s',X+z*.1,y);cx.fillStyle='#6b655e';T.clock.split('|').forEach((q,i)=>{let f=G.wide?13:11.5;cx.font=`600 ${f}px ${face}`;if(G.wide)cx.fillText(q,x+2,y+24+i*18);else{const w=cx.measureText(q).width;if(w>122)cx.font=`600 ${f*122/w}px ${face}`;cx.textAlign='right';cx.fillText(q,W-14,y+17+i*15);cx.textAlign='left'}});cx.globalAlpha=1}
  // names, only while the two curves differ
  let diff=0;for(let i=0;i<=N;i++)diff=Math.max(diff,Math.abs(ph[i]-dac[i]));const show=ease(diff,.6,2)*(s>0&&!done?1-ease(s,.5,.9):1);
  cx.font=`600 ${G.wide&&H>=520?15:12.5}px ${face}`;cx.textBaseline='middle';const lx=G.wide?G.x0+48:14,i0=G.wide?9:4;
  if(show*live(t)>.02&&G.wide&&!both){cx.globalAlpha=show;const tag=(s,y,c)=>{const w=cx.measureText(s).width;cx.fillStyle='#ffffffe8';cx.beginPath();cx.roundRect(lx-8,y-13,w+30,26,9);cx.fill();cx.fillStyle=c;cx.beginPath();cx.arc(lx+3,y,4.5,0,7);cx.fill();cx.fillStyle='#1d1b19';cx.fillText(s,lx+14,y+1)};const own=(D.tags??[]).find(g=>t>=g.t0&&t<g.t1);tag(own?T[own.name]:T.onPhone,G.y-ph[i0]*G.db-26,'#1d1b19');tag(D.gear[cur].tag,G.y-dac[i0]*G.db+24,'#f07a3a');cx.globalAlpha=1}
  const named=D.legend&&!G.wide&&!both?show*live(t):0;if(named>.02){cx.globalAlpha=named;[[T.onPhone,14,'#1d1b19'],[D.gear[cur].tag,W-32-cx.measureText(D.gear[cur].tag).width,'#f07a3a']].forEach(([s,x,c])=>{cx.fillStyle=c;cx.beginPath();cx.arc(x+3,G.y-54,4.5,0,7);cx.fill();cx.fillStyle='#1d1b19';cx.fillText(s,x+14,G.y-53)});cx.globalAlpha=1}
  if(both>.02){cx.globalAlpha=both;const put=(s,x,y,c)=>{const w=cx.measureText(s).width;cx.fillStyle='#ffffffe8';cx.beginPath();cx.roundRect(x-8,y-13,w+30,26,9);cx.fill();cx.fillStyle=c;cx.beginPath();cx.arc(x+3,y,4.5,0,7);cx.fill();cx.fillStyle='#1d1b19';cx.fillText(s,x+14,y+1);return w+30};if(G.wide){const x=G.x0+(G.x1-G.x0)*.6;put(T[PR.phone],x,G.y+86,'#1d1b19');put(T[PR.dac],x,G.y+116,'#f07a3a');if(PR.gap){cx.fillStyle='#1d1b19';cx.font=`500 46px ${face}`;cx.textBaseline='alphabetic';cx.fillText(PR.gap,x-3,G.y+182);cx.font=`600 13px ${face}`;cx.fillStyle='#6b655e';cx.fillText(T.gap,x,G.y+204);cx.textBaseline='middle'}}else{const w=cx.measureText(T[PR.phone]).width+30;const x=Math.max(14,(W-w-cx.measureText(T[PR.dac]).width-40)/2);put(T[PR.phone],x,G.y-46,'#1d1b19');put(T[PR.dac],x+w+6,G.y-46,'#f07a3a');if(PR.gap){const X=W-14,y=G.g.y+G.g.h*.72;cx.textAlign='right';cx.fillStyle='#1d1b19';cx.font=`500 28px ${face}`;cx.textBaseline='alphabetic';cx.fillText(PR.gap,X,y);cx.font=`600 11.5px ${face}`;cx.fillStyle='#6b655e';cx.fillText(T.gap,X,y+17);cx.textBaseline='middle';cx.textAlign='left'}}cx.globalAlpha=1}
  cx.fillStyle='#6b655e';cx.font=`600 ${G.wide?13:11.5}px ${face}`;const ty=G.wide?H*.045+14:G.y-54;if(G.wide&&(H>=520||show*live(t)<.02&&!(D.apps&&t>D.apps))||!G.wide&&!(D.apps&&t>D.apps)&&!both&&!named)[[T.bass,H<520&&G.wide?.2:.13],[T.voice,PL&&!G.wide?.67:.55],[T.treble,.86]].forEach(([s,u])=>{cx.textAlign='center';cx.fillText(s,G.x0+(G.x1-G.x0)*u,ty)});cx.textAlign='left';
  // page state
  const fo=(D.focus??[]).find(f=>t>=f.t0&&t<f.t1);lens.classList.toggle('in',!!fo);
  if(fo){const small=G.wide&&H<520,r=small&&fo.on==='row'?[.032,.1275,.67,.1995,2.25]:PART[fo.on],pv=box(v),w=(r[2]-r[0])*pv.w,h=(r[3]-r[1])*pv.h,x=pv.x+r[0]*pv.w,y=pv.y+r[1]*pv.h,z=Math.min(r[G.wide?4:5]*(small?W<640?1.17:1.45:1),(W-16)/w);
   if(zoomed!==fo){zoomed=fo;lens.style.cssText=`left:${r[0]*100}%;top:${r[1]*100}%;width:${(r[2]-r[0])*100}%;height:${(r[3]-r[1])*100}%`;zoom.style.transition='none';zoom.className='cf-zoom';zoom.style.transform='none';zoom.width=Math.round(w*z*dpr);zoom.height=Math.round(h*z*dpr);zoom.style.borderRadius=Math.min(h/2.2,pv.w*.05)+'px';void zoom.offsetWidth;zoom.style.transition=''}
   zoom.style.left=x+'px';zoom.style.top=y+'px';zoom.style.width=w+'px';zoom.style.height=h+'px';
   const sd=r[6]&&G.wide?box(q('.cf-side')):null,left=Math.min(Math.max(8,sd?(sd.x+sd.w<x?Math.max(sd.x+sd.w-(W>1080?72:44),Math.min(G.txt+12,pv.x-6)):pv.x-16):x-(G.wide?6:(z-1)*w/2)),W-8-w*z);zoom.classList.add('in');zoom.style.transform=`translateX(${left-x}px) scale(${z})`;
   zx.imageSmoothingQuality='high';if(v.readyState>1)zx.drawImage(v,r[0]*v.videoWidth,r[1]*v.videoHeight,(r[2]-r[0])*v.videoWidth,(r[3]-r[1])*v.videoHeight,0,0,zoom.width,zoom.height)}
  else if(zoomed){zoomed=null;zoom.classList.remove('in');zoom.style.transform='none'}
  imgs.forEach((im,i)=>{im.className=PL&&t<PL.t0?'':i===cur?'in':i<cur?'gone':''});
  let c=0;D.chapters.forEach((x,i)=>{if(t>=x.t-.02)c=i});steps.forEach((b,i)=>{const on=i===c;if(on!==b.hasAttribute('aria-current')){on?b.setAttribute('aria-current','step'):b.removeAttribute('aria-current');if(on&&b.parentNode.parentNode.scrollWidth>b.parentNode.parentNode.clientWidth)b.parentNode.parentNode.scrollTo({left:b.parentNode.offsetLeft-b.parentNode.parentNode.offsetLeft-parseFloat(getComputedStyle(b.parentNode.parentNode).paddingLeft),behavior:calm.matches?'auto':'smooth'})}b.classList.toggle('past',i<c);if(on){const e=D.chapters[i+1]?.t??D.length;b.style.setProperty('--f',Math.min(100,(t-D.chapters[i].t)/(e-D.chapters[i].t)*100)+'%')}});
 };
 const idle=()=>root.classList.toggle('waits',v.paused&&v.currentTime<.05);for(const e of ['play','pause','seeked','loadeddata'])v.addEventListener(e,idle);
 const wake=pulse(root,()=>v,draw,calm.matches?0:30);
 const tr=v.textTracks[0];tr.mode='hidden';const cue=()=>{cap.textContent=[...(tr.activeCues??[])].map(c=>c.text).join(' ')};tr.addEventListener('cuechange',cue);
 const play=()=>{if(v.error)v.load();if(v.ended)v.currentTime=0;return v.play().catch(()=>{pp.textContent=T.play;pp.classList.remove('on');idle()})};
 v.addEventListener('play',()=>{pp.textContent=T.pause;pp.classList.add('on');wake()});v.addEventListener('pause',()=>{pp.textContent=v.ended?T.again:T.play;pp.classList.remove('on')});v.addEventListener('seeked',draw);
 pp.onclick=phone.onclick=()=>v.paused?play():v.pause();
 q('.cf-snd').onclick=e=>{v.muted=!v.muted;e.currentTarget.setAttribute('aria-pressed',!v.muted)};q('.cf-cc').onclick=e=>{const off=root.classList.toggle('nocap');e.currentTarget.setAttribute('aria-pressed',!off)};
 steps.forEach((b,i)=>b.onclick=()=>{v.currentTime=D.chapters[i].t+.01;play()});
 new ResizeObserver(layout).observe(root);imgs.forEach(i=>i.decode?.().then(layout,()=>{}));document.fonts?.ready.then(draw);
 // after the last frame: the way to the next film. Its click must not reach the page's own "click outside closes the film".
 const nx=q('.cf-next');if(nx){const at=()=>{const last=tr.cues?.length?tr.cues[tr.cues.length-1].endTime:1e9,on=v.ended||v.currentTime>=last;if(on===!nx.hidden)return;nx.hidden=!on;root.classList.toggle('over',on)};for(const e of ['ended','play','timeupdate','seeking','seeked','emptied'])v.addEventListener(e,at);nx.firstElementChild.onclick=e=>{e.stopPropagation();root.dispatchEvent(new CustomEvent('contour-film-next',{bubbles:true,detail:{id:D.next.id}}))}}
 const api={video:v,open(){root.hidden=false;layout();wake();return play()},close(){v.pause();root.hidden=true},draw};q('.cf-x').onclick=()=>root.dispatchEvent(new Event('filmclose'));
 return api};
/* The stage with a large phone, for films with `cam`. Phone on the left, curve and DAC beside it (under it on a narrow stage), words below.
   The picture is a pure function of the film's time: at(t, picture) draws any moment, so the same stage plays on the page and renders to a file.
   cam [{t,d,z,v}]: from second t, over d seconds, the phone goes to size z (0 whole phone, 1 its screen about 410 px wide) and shows its top (v 0) or bottom (v 1); p instead of v: the phone's lower edge stands at that share of the stage's height; o: that share of the phone is above the frame.
   rings [[kind,t,[x,y],end]]: a finger on the screen, in pixels of the recording. layers [names]: drawings from film-<name>.js, window.ContourLayers[name]={own,gear,place(S),under(S),over(S),top(S)}; place may move the DAC (S.gear) and its logo (S.ax, S.ay); own: it draws the two curves itself; gear: it draws the DAC itself; top draws above the phone, on S.top. */
const BASE=(document.currentScript?.src??'').replace(/[^/]*$/,''),CROP={x:10,y:176,w:1260,h:2590};
const layerFile=n=>new Promise(ok=>{if(window.ContourLayers?.[n])return ok();const s=document.createElement('script');s.src=`${BASE}film-${n}.js`;s.onload=s.onerror=ok;document.head.append(s)});
const big=(root,D)=>{
 const T=D.text,esc=s=>s.replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])),M=model(D,360),{EQ,s0,s1,prog,resp,phoneEq,lane,final,N,FQ}=M;
 root.classList.add('cf','cf-big');root.classList.toggle('cf-file',!!D.file);
 const icon=(c,label,svg)=>`<button type="button" class="${c}" aria-label="${esc(label)}">${svg}</button>`;
 root.innerHTML=`<div class="cf-phone"><div class="cf-glass"><div class="cf-bar" aria-hidden="true"><span>12:30</span><svg viewBox="0 0 60 14" fill="currentColor"><path d="M0 12h3V8.5H0zM4.5 12h3V6h-3zM9 12h3V3.5H9zM13.5 12h3V1h-3zM27 12.5 19.6 5.1a10.5 10.5 0 0 1 14.8 0z"/><rect x="39" y="2.5" width="18" height="9" rx="2.6" fill="none" stroke="currentColor" stroke-width="1.3"/><rect x="41" y="4.5" width="11.5" height="5" rx="1.2"/></svg></div><div class="cf-view">${D.file?'':`<video playsinline preload="none" poster="${D.poster}" src="${D.src}" aria-label="${esc(D.description)}"><track kind="captions" srclang="${D.lang??'en'}" label="${esc(T.captions)}" src="${D.vtt}"></video>`}<canvas class="cf-pic" aria-hidden="true"></canvas><i class="cf-tap"></i></div></div><img class="cf-body" src="${D.body??BASE+'../media/film-phone.webp'}" alt=""></div><div class="cf-sheet"></div><canvas class="cf-draw" aria-hidden="true"></canvas><canvas class="cf-top" aria-hidden="true"></canvas><div class="cf-head"><p class="cf-title" role="heading" aria-level="3">${esc(D.title)}</p><p class="cf-sub">${esc(D.subtitle)}</p></div><p class="cf-cap" aria-hidden="true"></p><div class="cf-foot"><div class="cf-ctl"><button type="button" class="cf-pp ic" aria-label="${esc(T.play)}"><svg viewBox="0 0 24 24" aria-hidden="true"><path class="go" d="M8 5.5v13l10.500-6.500z"/><path class="st" d="M8.500 6v12M15.500 6v12"/></svg></button><button type="button" class="cf-snd ic" aria-pressed="true" aria-label="${esc(T.sound)}">${ICON.play}</button><button type="button" class="cf-cc ic" aria-pressed="true" aria-label="${esc(T.captions)}">${ICON.cc}</button></div><ol class="cf-steps" aria-label="${esc(T.chapters)}">${D.chapters.map(c=>`<li><button type="button">${esc(c.label)}</button></li>`).join('')}</ol></div><button type="button" class="cf-x ic" aria-label="${esc(T.close)}"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"/></svg></button>${D.gear.map(g=>`<img class="cf-dac" src="${g.src}" alt="${esc(g.alt)}">`).join('')}${D.next?`<div class="cf-next" hidden><button type="button">${esc(D.next.label)}</button></div>`:''}`;
 const q=s=>root.querySelector(s),v=q('video'),cv=q('.cf-draw'),tv=q('.cf-top'),cx=cv.getContext('2d'),phone=q('.cf-phone'),pic=picture(v,q('.cf-pic')),tap=q('.cf-tap'),cap=q('.cf-cap'),pp=q('.cf-pp'),steps=[...root.querySelectorAll('.cf-steps button')],imgs=[...root.querySelectorAll('.cf-dac')];
 const calm=matchMedia('(prefers-reduced-motion:reduce)'),layers=()=>(D.layers??[]).map(n=>window.ContourLayers?.[n]).filter(Boolean);
 let clock=D.file?0:null,shot=null,dpr=1,vt=0,vw=0,B={},stood='',sized=true;
 const RATIO=2.1290,S={cx,D,T,M,N,FQ,EQ,resp,prog,s0,s1,ease,settle,gainAt,bandOf,CROP,imgs,G:{},ink:'#1d1b19',acc:'#f07a3a',dim:'#6b655e',soft:'#d9d3cc'};
 const mix=(a,b,x)=>a+(b-a)*x,soft=x=>{x=Math.min(1,Math.max(0,x));return x*x*x*(x*(6*x-15)+10)};
 // v names a height by the phone's own top and bottom, p puts its lower edge at a share of the stage's height, o cuts a share of its top; all end as a place in pixels, so one glides into the other
 const cam=t=>{const go=(first,step)=>{let a=first;for(const k of D.cam.slice(1)){if(t<k.t)break;a=mix(a,step(k),calm.matches?1:soft((t-k.t)/k.d))}return a},z=go(D.cam[0].z,k=>k.z),w=B.whole*(B.near/B.whole)**z,h=w*RATIO,top=k=>k.o!==undefined?-k.o*(B.side?.2:1)*h:k.p!==undefined?k.p*(B.wide?B.H:B.top)-h:B.y-Math.max(0,h-B.h)*k.v;return{w,h,y:go(top(D.cam[0]),top)}};
 // sizes: B.whole and B.near are the phone's width in the two framings, B.area the part of the stage the phone may use
 // a phone's address bar comes and goes while the page scrolls; that alone must not change the stage's height
 const touch=matchMedia('(pointer:coarse)');let tall=0;
 const layout=()=>{const W=Math.ceil(root.getBoundingClientRect().width);if(!W)return;dpr=D.file?devicePixelRatio:Math.min(3,devicePixelRatio||1);if(W!==B.W||!touch.matches)tall=innerHeight;// a phone on its side or a very low window: everything stands beside the phone and the stage is as high as the window
  const low=!D.file&&W>=540&&tall<520,wide=W>=900||low,vh=D.file?1e4:tall;root.classList.toggle('low',low);
  if(low){const H=Math.max(256,tall-12);root.style.height=H+'px';const whole=(H-20-(D.room??0)*.4)/RATIO,near=Math.max(whole*1.2,Math.min(300,W*.34,H*(D.plug?.61:.76)));root.classList.remove('snug');B={W,H,wide,side:true,whole,near,x:14,y:10,h:H-20,xr:14+near+22};S.k=.8;root.classList.toggle('bars',(W-B.xr-164)/D.chapters.length<76)}
  else if(wide){const H=D.file?root.clientHeight:Math.round(Math.max(600,Math.min(720,vh-56)));if(!D.file)root.style.height=H+'px';const whole=(H-48-(D.room??0))/RATIO,near=Math.max(whole*1.06,Math.min(Math.max(whole*1.36,Math.min(448,W*.36)),(W-36)*.384));root.classList.toggle('snug',W<1040);B={W,H,wide,whole,near,x:36,y:24,h:H-48,xr:36+near+44};S.k=1}
  else{const h=Math.round(Math.min(W*.9,vh*.44,420)),low=Math.min(W>600?270:232,Math.max(150,vh*.42));B={W,H:0,wide,whole:(h-22-(D.room??0)*.6)/RATIO,near:Math.min(W-36,430),x:0,y:16,h:h-22,top:h,low,xr:16};S.k=.8;root.classList.remove('snug');root.style.height='auto';root.style.setProperty('--top',h+low+'px');B.H=root.clientHeight;q('.cf-sheet').style.top=h+'px'}
  root.classList.toggle('stack',!wide);root.style.setProperty('--xr',B.xr+'px');cv.width=Math.round(W*dpr);cv.height=Math.round(B.H*dpr);cv.style.width=W+'px';cv.style.height=B.H+'px';sized=true;draw()};
 const place=t=>{const{w,h,y}=cam(t),x=B.wide?B.x:(B.W-w)/2;S.phone={x,y,w,h,port:{x:x+w/2,y:y+h}};
  S.G=B.side?{x0:x+w-12,x1:B.W+4,y:B.H*.45,db:B.H*.0185}:B.wide?{x0:x+w-24,x1:B.W+8,y:B.H*.385,db:B.H*.0195}:{x0:-4,x1:B.W+4,y:B.top+B.low*.39,db:B.low*.0295};
  const gw=B.side?Math.min(210,(B.W-B.xr)*.44):B.wide?Math.min(430,(B.W-B.xr)*.62):Math.min(250,B.W*.6);S.gear=B.side?{x:B.W-gw*.94-6,y:B.H*.61-gw*.375,w:gw}:B.wide?{x:B.W-gw*.94-6,y:B.H*(B.W<1040?.67:.735)-gw*.375,w:gw}:{x:B.W-gw*.93,y:B.top+B.low*.80-gw*.375,w:gw}};
 const line=(a,off=0,k=1,from=0,to=1)=>{const G=S.G;cx.beginPath();const i0=Math.max(0,Math.floor(from*N)),i1=Math.min(N,Math.ceil(to*N));for(let i=i0;i<=i1;i++){const u=Math.min(to,Math.max(from,i/N)),x=G.x0+(G.x1-G.x0)*u,y=G.y+off-a[i]*G.db*k;i>i0?cx.lineTo(x,y):cx.moveTo(x,y)}};
 const at=(a,u)=>{const p=Math.min(1,Math.max(0,u))*N,i=Math.min(N-1,Math.floor(p));return a[i]+(a[i+1]-a[i])*(p-i)};
 Object.assign(S,{line,at,mix,soft,U:f=>Math.log(f/20)/Math.log(1000),X:f=>S.G.x0+(S.G.x1-S.G.x0)*S.U(f),Xu:u=>S.G.x0+(S.G.x1-S.G.x0)*u,Y:d=>S.G.y-d*S.G.db,
  words(s,x,y,o={}){cx.save();cx.globalAlpha*=o.a??1;cx.font=`${o.weight??600} ${o.size??15}px ${S.face}`;cx.textAlign=o.align??'left';cx.textBaseline=o.base??'middle';if(o.halo){cx.lineWidth=o.halo;cx.strokeStyle='#fff';cx.lineJoin='round';cx.strokeText(s,x,y)}cx.fillStyle=o.color??S.ink;cx.fillText(s,x,y);const w=cx.measureText(s).width;cx.restore();return w},
  // the DAC's photo stands on white, so it multiplies into the stage
  dac(i=S.cur,a=1,dx=0,dy=0){const m=imgs[i],g=S.gear;if(!m?.naturalWidth||a<=0)return;cx.save();cx.globalAlpha=a;cx.globalCompositeOperation='multiply';cx.imageSmoothingQuality='high';cx.drawImage(m,g.x+dx,g.y+dy,g.w,g.w*m.naturalHeight/m.naturalWidth);cx.restore()},
  // the phone's curve with its echoes, older moments of the same line
  echoes(a=1){if(a<=0)return;const n=B.wide?14:7;for(let i=n;i>0;i--){line(phoneEq(Math.max(0,S.t-i*.03)),(i*10.500+i*i*.5)*S.k,1-i*.024);cx.strokeStyle=`rgba(60,48,38,${(a*.15*(1-i/(n+1))**1.4).toFixed(3)})`;cx.lineWidth=1;cx.stroke()}},
  zero(a=1){cx.save();cx.globalAlpha*=a;cx.strokeStyle=S.soft;cx.lineWidth=1;cx.setLineDash([2,6]);cx.beginPath();cx.moveTo(S.G.x0,S.G.y);cx.lineTo(S.G.x1,S.G.y);cx.stroke();cx.restore()}});
 const now=()=>{if(clock!==null)return clock;const c=v.currentTime;if(v.paused)return c;const n=performance.now();if(c!==vt){vt=c;vw=n}return c+Math.min(.05,(n-vw)/1000)};
 const cues=()=>D.cues?.filter(c=>S.t>=c[0]&&S.t<c[1]).map(c=>c[2]).join(' ')??[...(v?.textTracks[0]?.activeCues??[])].map(c=>c.text).join(' ');
 const draw=()=>{if(!B.W)return;const t=S.t=now();S.W=B.W;S.H=B.H;S.wide=B.wide;S.xr=B.xr;S.near=B.near;S.whole=B.whole;S.low=!!B.side;S.u=B.side?.66:1;S.x0=B.x;S.calm=calm.matches;S.face=getComputedStyle(root).fontFamily;S.cur=D.gear.reduce((m,g,i)=>t>=(g.t??0)?i:m,0);place(t);const L=layers();S.ax=S.ay=null;for(const l of L)l.place?.(S);const css=`left:${S.phone.x.toFixed(3)}px;top:${S.phone.y.toFixed(3)}px;--ph:${S.phone.w.toFixed(3)}px`,moved=css!==stood||sized;if(moved){phone.style.cssText=stood=css;sized=false}pic(shot??v,dpr,moved);const G=S.G,aim=D.gear[S.cur].aim,s=prog(t),done=t>=s1-.01;S.ax??=S.gear.x+S.gear.w*aim[0];S.ay??=S.gear.y+S.gear.w*aim[1];
  cx.setTransform(dpr,0,0,dpr,0,0);cx.clearRect(0,0,B.W,B.H);cx.lineJoin=cx.lineCap='round';cx.globalAlpha=1;
  S.ph=phoneEq(t);S.dacOld=lane('dac',t);S.dacNew=final();const own=L.some(l=>l.own);
  if(!L.some(l=>l.covers?.(S)))for(const l of L){cx.save();l.under?.(S);cx.restore()}
  if(!own){S.echoes();S.zero();line(S.ph);cx.strokeStyle=S.ink;cx.lineWidth=B.wide?3.6:2.8;cx.stroke();const f=s*1.08-.04,a=done?S.dacNew:s?S.dacOld.map((x,i)=>x+(S.dacNew[i]-x)*ease(f-i/N,-.035,.035)):S.dacOld;line(a);cx.strokeStyle=S.acc;cx.lineWidth=B.wide?5:3.8;cx.stroke()}
  if(L.some(l=>l.gear));else if(S.cur&&t<D.gear[S.cur].t+.8){const o=soft((t-D.gear[S.cur].t)/.34),n=soft((t-D.gear[S.cur].t-.28)/.5);S.dac(S.cur-1,1-o,-60*o*S.k);S.dac(S.cur,n,80*(1-n)*S.k)}else S.dac();for(const l of L){cx.save();l.over?.(S);cx.restore()}
  if(L.some(l=>l.top)){const x=S.top=tv.getContext('2d');if(tv.width!==cv.width||tv.height!==cv.height){tv.width=cv.width;tv.height=cv.height;tv.style.width=cv.style.width;tv.style.height=cv.style.height}x.setTransform(dpr,0,0,dpr,0,0);x.clearRect(0,0,B.W,B.H);for(const l of L){x.save();l.top?.(S);x.restore()}}
  // the finger
  const r=(D.rings??[]).find(r=>t>=r[1]&&t<(r[0]==='tap'?r[1]+.5:r[3]));if(r){const u=t-r[1],end=r[0]==='tap'?.5:r[3]-r[1],a=Math.min(1,u/.1)*Math.min(1,(end-u)/.2),k=r[0]==='tap'?1.18-.3*soft(u/.14)+.42*soft((u-.2)/.3):1.18-.2*soft(u/.16);let[x,y]=r[2];if(r[0]==='drag'){const[[ta,xa,ya],[tb,xb,yb]]=r[2],p=Math.min(1,Math.max(0,(t-ta)/(tb-ta)));x=mix(xa,xb,p);y=mix(ya,yb,p)}
   tap.style.cssText=`display:block;left:${((x-CROP.x)/CROP.w*100).toFixed(3)}%;top:${((y-CROP.y)/CROP.h*100).toFixed(3)}%;opacity:${a.toFixed(3)};transform:translate(-50%,-50%) scale(${k.toFixed(3)})`}else if(tap.style.display!=='none')tap.style.display='none';
  const said=cues();if(cap.textContent!==said)cap.textContent=said;
  let c=0;D.chapters.forEach((x,i)=>{if(t>=x.t-.02)c=i});steps.forEach((b,i)=>{const e=D.chapters[i+1]?.t??D.length,f=i<c?1:i>c?0:Math.min(1,(t-D.chapters[i].t)/(e-D.chapters[i].t));const p=(f*100).toFixed(2)+'%';if(b.was!==p)b.style.setProperty('--f',b.was=p);if((i===c)!==b.hasAttribute('aria-current'))i===c?b.setAttribute('aria-current','step'):b.removeAttribute('aria-current')});
 };
 const ready=Promise.all([...(D.layers??[]).map(layerFile),...[...imgs,q('.cf-body')].map(i=>i.decode().catch(()=>{})),document.fonts?.ready]);let loaded=false;ready.then(()=>{loaded=true;root.classList.remove('loads');layout()});root.classList.add('loads');new ResizeObserver(layout).observe(root);
 if(D.file)return{ready,length:D.length,at(t,p){clock=t;if(p)shot=p;draw()}};
 addEventListener('resize',layout);
 const rests=()=>v.paused&&!root.classList.contains('holds'),idle=()=>root.classList.toggle('waits',rests()&&v.currentTime<.05),label=()=>{pp.setAttribute('aria-label',rests()?(v.ended?T.again:T.play):T.pause);pp.classList.toggle('on',!rests())};for(const e of ['play','pause','seeked','loadeddata','ended'])v.addEventListener(e,()=>{idle();label();draw()});
 const wake=pulse(root,()=>layers().reduce((s,l)=>l.source?.(S)??s,v),draw);v.addEventListener('play',wake);
 const tr=v.textTracks[0];tr.mode='hidden';tr.addEventListener('cuechange',draw);
 let held=0;const play=()=>{if(v.error)v.load();if(v.ended)v.currentTime=0;const mine=++held,go=()=>mine===held&&!root.hidden?v.play().catch(()=>{idle();label()}):0,first=v.play();first.catch(()=>{});if(loaded&&!layers().some(l=>l.wait?.(S)))return first.catch(()=>{idle();label()});
  v.pause();root.classList.add('holds');return ready.then(()=>Promise.race([Promise.all(layers().map(l=>l.wait?.(S))),new Promise(r=>setTimeout(r,4000))])).then(()=>{root.classList.remove('holds');return go()})},stop=()=>{held++;root.classList.remove('holds');v.pause();idle();label()};
 pp.onclick=phone.onclick=()=>v.paused&&!root.classList.contains('holds')?play():stop();
 q('.cf-snd').onclick=e=>{v.muted=!v.muted;e.currentTarget.setAttribute('aria-pressed',!v.muted)};q('.cf-cc').onclick=e=>{const off=root.classList.toggle('nocap');e.currentTarget.setAttribute('aria-pressed',!off)};
 steps.forEach((b,i)=>b.onclick=()=>{v.currentTime=D.chapters[i].t+.01;play()});
 const nx=q('.cf-next');if(nx){const at=()=>{const last=tr.cues?.length?tr.cues[tr.cues.length-1].endTime:1e9,on=v.ended||v.currentTime>=last;if(on===!nx.hidden)return;nx.hidden=!on;root.classList.toggle('over',on)};for(const e of ['ended','play','timeupdate','seeking','seeked','emptied'])v.addEventListener(e,at);nx.firstElementChild.onclick=e=>{e.stopPropagation();root.dispatchEvent(new CustomEvent('contour-film-next',{bubbles:true,detail:{id:D.next.id}}))}}
 const api={video:v,ready,open(){root.hidden=false;layout();wake();return play()},close(){stop();root.hidden=true},draw};q('.cf-x').onclick=()=>root.dispatchEvent(new Event('filmclose'));
 return api};
window.ContourFilm=(root,D)=>(D.cam?big:classic)(root,D);
// page: two narrated recordings, each on its own white stage (film-stage.js), built at the first click. One plays at a time.
// It unfolds under the first screen; in Another DAC on the home page it widens from the photo over the whole story.
const $=s=>document.querySelector(s),filmData=JSON.parse($('#film-data')?.textContent||'null');
if(filmData){
 const still=matchMedia('(prefers-reduced-motion: reduce)'),stages={};let now=null;
 const reveal=el=>{ours=true;still_();const r=el.getBoundingClientRect(),low=r.bottom-innerHeight+20,gap=Math.min(20,Math.max(4,(innerHeight-r.height)/2));if(low>0||r.top<0)scrollBy({top:r.height>innerHeight-40?r.top-gap:r.top<0?r.top-20:low,behavior:still.matches?'auto':'smooth'})};
 // a phone turned while a film is open: bring the stage back into the window
 let across=innerWidth;const handheld=matchMedia('(pointer:coarse)');addEventListener('resize',()=>{if(innerWidth===across)return;across=innerWidth;ours=true;still_();if(handheld.matches)setTimeout(()=>{if(now)reveal(now.el)},80)});
 // Closing. The white surface of the stage draws in to the photo it was opened from, the recording dissolves into the photo, and the page around it glides to its new place.
 // back: return to where the film was started. pass: the reader scrolls on; the page keeps its place under their finger (see hold).
 const box=e=>{const q=e.getBoundingClientRect();return{x:q.left,y:q.top,w:q.width,h:q.height}},EDGE='cubic-bezier(.32,.08,.18,1)',PASS='cubic-bezier(.22,.64,.26,1)';
 // the aperture R, written as an inset of the box B
 const inset=(R,B,rad,only)=>{const m=only?x=>Math.max(0,x):x=>x;return`inset(${m(R.y-B.y).toFixed(2)}px ${m(B.x+B.w-R.x-R.w).toFixed(2)}px ${m(B.y+B.h-R.y-R.h).toFixed(2)}px ${m(R.x-B.x).toFixed(2)}px round ${rad}px)`};
 // The page around the stage, level by level from the top: at each level the box that holds the stage first, then the boxes beside it, each with the place it stands in now.
 const around=host=>{const chain=[];for(let e=host;e&&e!==document.body;e=e.parentElement)chain.unshift(e);return chain.flatMap((c,i)=>[c,...[...c.parentElement.children].filter(k=>k!==c&&!/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/.test(k.tagName)&&!k.classList.contains('cf')&&!k.classList.contains('film-paper'))].map(e=>{const b=box(e);return{e,i,holds:e===c,y:b.y,h:b.h}}))};
 const near=(y,h)=>y<innerHeight+80&&y+h>-80;
 // Everything glides from where it stood to where it stands. A box carries what is inside it, so only the difference to its parent is left to move.
 const glide=(rest,o)=>{
  const by=[0],is=rest.map(({e,h})=>h||e.offsetHeight?box(e).y:null),out=[],deep=Math.max(...rest.map(r=>r.i));
  if(!rest.some(({e,i,holds,y,h},n)=>(!holds||i===deep&&!e.classList.contains('film-place'))&&is[n]!==null&&Math.abs(y-is[n])>.5&&(near(y,h)||near(is[n],h))))return out; // nothing in view has moved
  rest.forEach(({e,i,holds,y,h},n)=>{if(is[n]===null)return;let d=y-is[n]-(by[i]??0);if(Math.abs(d)<.5)d=0;if(holds)by[i+1]=(by[i]??0)+d;if(d&&(holds||near(y,h)||near(is[n],h)))out.push(e.animate({translate:[`0 ${d.toFixed(2)}px`,'0 0']},o))});return out;
 };
 let folding=null,carry=null;
 const root=document.documentElement,steady=()=>{root.style.overflowAnchor='none';clearTimeout(steady.t);steady.t=setTimeout(()=>root.style.overflowAnchor='',400)};
 function close({focus=false,back=false,pass=0,instant=false}={}){
  if(!now)return;folding?.finish();
  const {btn,film,el,story,label,y}=now,v=film.video,host=story??el.parentElement,scene=story&&btn.closest('.scene');now=null;steady();settle(true);
  const F=box(el),radius=parseFloat(getComputedStyle(el).borderTopLeftRadius)||26,rest=around(host),anims=[],loud=v.volume,tall=document.documentElement.scrollHeight;let paper=null,fading=0;
  el.getAnimations().forEach(a=>a.cancel());
  story?.classList.remove('filming');document.documentElement.classList.remove('film-open');btn.setAttribute('aria-expanded','false');if(label)btn.innerHTML=label;
  el.classList.add('leaving');story?.classList.add('folding');
  if(pass)hold(host,tall,pass);
  if(back){
   ours=true;still_();
   // The stage is much taller than the photo on a phone. Return to the place the film was started from.
   scrollTo({top:y,behavior:'instant'});const q=btn.getBoundingClientRect();if(q.top<0||q.bottom>innerHeight)btn.scrollIntoView({block:'center',behavior:'instant'});
  }
  const finish=()=>{if(folding!==me)return;folding=null;cancelAnimationFrame(fading);anims.forEach(a=>a.cancel());paper?.remove();film.close();v.volume=loud;el.classList.remove('leaving');el.style.top=el.style.transformOrigin='';story?.classList.remove('folding');if(focus)btn.focus({preventScroll:true})},me={finish};folding=me;
  if(instant||still.matches||!near(F.y,F.h)||scene&&!box(scene).h)return finish();
  const S=box(host),at={x:F.x-S.x,y:pass?F.y-S.y:0,w:F.w,h:F.h},upright=F.w<540,sideways=!upright&&innerHeight<520,k=pass?(upright?200:sideways?190:220)/220:(upright?320:sideways?300:360)/360;
  const run=(node,frames,start,time,easing)=>{const a=node.animate(frames,{delay:start*k,duration:time*k,easing,fill:'both'});anims.push(a);return a};
  el.style.top=at.y+'px';
  if(scene){
   const c=box(scene),C={x:c.x-S.x,y:c.y-S.y,w:c.w,h:c.h},turn=parseFloat(getComputedStyle(scene).borderTopLeftRadius)||0,U={x:Math.min(at.x,C.x),y:Math.min(at.y,C.y)};U.w=Math.max(at.x+at.w,C.x+C.w)-U.x;U.h=Math.max(at.y+at.h,C.y+C.h)-U.y;
   const time=pass?220:360,edge=pass?PASS:EDGE;
   paper=document.createElement('div');paper.className='film-paper';paper.style.cssText=`left:${U.x}px;top:${U.y}px;width:${U.w}px;height:${U.h}px`;host.append(paper);
   run(paper,{clipPath:[inset(at,U,radius),inset(C,U,turn)]},0,time,edge);
   run(el,{clipPath:[inset(at,at,radius),inset(C,at,turn)]},0,time,edge);
   if(!upright){el.style.transformOrigin=`${C.x+C.w/2-at.x}px ${C.y+C.h/2-at.y}px`;run(el,{scale:['1',pass||sideways?'.985':'.972']},0,pass?180:300,edge)}
   run(el,{opacity:[1,0]},pass?12:72,pass?130:174,pass?'cubic-bezier(.32,0,.36,1)':'cubic-bezier(.38,0,.42,1)');
   // the words of the film go first, so they never print across the words of the page
   el.querySelectorAll('.cf-cap,.cf-head,.cf-next,.cf-foot,.cf-side').forEach(e=>run(e,[{offset:1,opacity:0}],pass?12:72,pass?56:74,'cubic-bezier(.38,0,.42,1)'));
   run(scene,{clipPath:[inset(at,C,0,true),inset(C,C,0,true)]},0,time,edge);
   run(scene,{opacity:[0,1]},pass?68:146,pass?152:214,pass?'cubic-bezier(.2,.66,.25,1)':'cubic-bezier(.22,.68,.26,1)');
   if(!pass&&!upright)scene.querySelectorAll('.gear').forEach(g=>run(g,{scale:['1.018','1']},146,214,'cubic-bezier(.22,.68,.26,1)'));
   const words=[...story.querySelectorAll('h2,h3,.panel>p')].filter(e=>e.checkVisibility?.({visibilityProperty:true})??true);
   words.forEach(e=>run(e,pass?{opacity:[0,1]}:{opacity:[0,1],translate:['0 7px','0 0']},pass?12:44,pass?150:236,pass?'cubic-bezier(.2,.66,.25,1)':'cubic-bezier(.2,.7,.25,1)'));
  }else{
   const shut=F.h.toFixed(2)+'px';run(el,{clipPath:[inset(at,at,radius),`inset(${pass>0?shut:'0px'} 0px ${pass>0?'0px':shut} 0px round ${radius}px)`]},0,pass?220:360,pass?PASS:EDGE);run(el,{opacity:[1,0]},pass?60:150,pass?150:200,'linear');
  }
  if(pass&&spare&&Math.abs(spare.extra)>.5)spare.glides=rest.filter(({holds,y,h})=>!holds&&h&&(pass>0?y+h/2<F.y:y+h/2>F.y+F.h)&&y<innerHeight*2&&y+h>-innerHeight).map(({e})=>e.animate({translate:['0 0',`0 ${pass>0?spare.extra:-spare.extra}px`]},{duration:220*k,easing:PASS,fill:'both'}));
  if(!pass){
   if(!story){// the section the film unfolded in keeps its colour down to the film's lower edge while it folds
    let a=host;while(a!==document.body&&/, 0\)$/.test(getComputedStyle(a).backgroundColor))a=a.parentElement;
    if(a!==document.body){paper=document.createElement('div');paper.className='film-paper';paper.style.cssText=`left:${-S.x}px;top:0;width:${root.clientWidth}px;height:${tall-root.scrollHeight}px;z-index:0;background:${getComputedStyle(a).backgroundColor}`;host.append(paper);run(paper,{clipPath:['inset(0)','inset(0 0 100% 0)']},0,360,EDGE)}
   }
   anims.push(...glide(rest,{duration:360*k,easing:EDGE,fill:'both'}));
  }
  if(!v.paused){// the voice fades while the picture stands still; where a page may not set the volume, it stops at once
   const t0=performance.now();v.volume=loud*.98;if(loud&&v.volume===loud)v.pause();else{const step=n=>{const x=Math.min(1,Math.max(0,n-t0)/150);v.volume=loud*(1-x);x<1?fading=requestAnimationFrame(step):v.pause()};fading=requestAnimationFrame(step)}
  }
  Promise.all(anims.map(a=>a.finished)).then(finish,()=>{});
 }
 // While the reader scrolls on, the closed story keeps the height the film had, on the side they are leaving, so nothing under their eyes moves. What stands on that side slides up to the story as the film folds. Once the page stands still, the spare height and the slide go together, unseen.
 let spare=null;
 function hold(host,was,way){
  const side=host.classList.contains('film-place')?'paddingTop':way>0?'marginTop':'marginBottom',m=parseFloat(getComputedStyle(host)[side])||0;spare={host,side,way,extra:was-root.scrollHeight};
  host.style[side]=m+spare.extra+'px';
 }
 function settle(at_once){
  if(!spare)return;if(folding&&!at_once)return still_();steady();const{host,side,way,glides}=spare,rest=at_once||still.matches?[]:around(host),end=()=>{const b=box(host);return b.y+b.h},was=end();spare=null;glides?.forEach(a=>a.cancel());host.style[side]='';
  if(way>0){const d=end()-was;if(Math.abs(d)>.5){ours=true;scrollBy({top:d,behavior:'instant'})}}
  glide(rest,{duration:260,easing:EDGE});
 }
 // Is the reader leaving the film? Any scrolling that is not ours counts: wheel, finger, keys, scrollbar.
 let ours=false,idle=0,finger=null,path=[];
 const share=(F,move=0)=>{const top=F.y-move,h=Math.min(innerHeight,top+F.h)-Math.max(0,top);return Math.max(0,h)/Math.min(F.h,innerHeight)};
 const armed=()=>now&&performance.now()-now.at>600;
 // 1: they go down and its lower edge is well inside the window, -1: up. 0: a tall stage still fills the window, they only move about in it.
 const way=F=>F.y+F.h<innerHeight-24&&F.y<0?1:F.y>24&&F.y+F.h>innerHeight?-1:0;
 const leaving=()=>{if(!armed()||ours||Math.abs(scrollY-now.from)<64)return;const F=box(now.el),w=way(F);if(w&&share(F)<.72)close({pass:w})};
 const still_=()=>{clearTimeout(idle);idle=setTimeout(()=>{if(finger)return still_();leaving();ours=false;settle();now?.wait?.()},150)};
 addEventListener('scroll',()=>{if(now){if(ours)now.from=scrollY;else{now.pause?.();leaving()}}still_()},{passive:true});
 addEventListener('wheel',e=>{if(!e.ctrlKey&&Math.abs(e.deltaY)>Math.abs(e.deltaX)){ours=false;now?.pause?.();still_()}},{passive:true});
 addEventListener('touchstart',e=>{if(e.touches.length>1){finger=null;return}const t=e.touches[0];finger={x:t.clientX,y:t.clientY};path=[[e.timeStamp,t.clientY]];ours=false;now?.pause?.()},{passive:true});
 addEventListener('touchmove',e=>{if(!finger||e.touches.length>1)return;path.push([e.timeStamp,e.touches[0].clientY]);while(path.length>2&&e.timeStamp-path[1][0]>80)path.shift()},{passive:true});
 // A decisive swipe: where would the page come to rest? If that leaves less than 60% of the film, it closes as the finger lifts.
 const lift=e=>{
  const f=finger;finger=null;still_();if(!f||!armed())return;
  const t=e.changedTouches[0],dx=t.clientX-f.x,dy=t.clientY-f.y,[t0,y0]=path.find(p=>e.timeStamp-p[0]<=80)??path.at(-1),v=(y0-t.clientY)/Math.max(8,e.timeStamp-t0);
  if(Math.abs(dy)<40||Math.abs(dy)<Math.abs(dx)*1.3||Math.abs(v)<.8||dy*v>0)return;
  const F=box(now.el),w=Math.sign(v),go=w*Math.min(Math.abs(v)*280,innerHeight*.9),inside=F.h>innerHeight&&(w>0?F.y+F.h>innerHeight-24:F.y<24);
  if(!inside&&share(F,go)<.6)close({pass:w});
 };
 addEventListener('touchend',lift,{passive:true});addEventListener('touchcancel',lift,{passive:true});
 // After the last frame the stage closes by itself. A mouse on its way to a button, a finger on the glass or the keyboard on the next film hold it.
 function closeAfter(film,el){
  const v=film.video,over=()=>now?.film===film&&v.ended,at=film.hold??={timer:0,moved:-1e4,down:false}; // one state for every viewing, the listeners below are bound once
  const chosen=()=>el.querySelector('.cf-next')?.contains(document.activeElement)&&document.activeElement.matches(':focus-visible');
  const pause=()=>clearTimeout(at.timer),wait=()=>{pause();if(!over()||at.down)return;const F=box(el);if(!near(F.y+80,F.h-160))return close({pass:F.y<0?1:-1,instant:true});at.timer=setTimeout(()=>{if(!over())return;chosen()||at.down||finger?wait():close({focus:true,back:true})},Math.max(420,at.moved+1400-performance.now()))};
  now.wait=wait;now.pause=pause;
  if(el.dataset.bound)return;el.dataset.bound='1';
  // the second click of a double click belongs to the button that opened the film
  el.addEventListener('click',e=>{if(now&&performance.now()-now.at<400){e.stopPropagation();e.preventDefault()}},true);
  // detail.next: the next film takes this place in the same moment (home-interactive.js), so the page glides from one height to the other
  el.addEventListener('filmclose',e=>{const next=e.detail?.next&&now;if(next)carry={rest:around(now.story),top:scrollY};close({focus:!next,back:true,instant:next})});
  v.addEventListener('ended',()=>now?.film===film&&now.wait());
  el.addEventListener('pointermove',e=>{if(e.pointerType==='mouse'){at.moved=performance.now();if(over())now.wait()}});
  el.addEventListener('pointerdown',()=>{at.down=true;now?.pause?.()});for(const e of ['pointerup','pointercancel'])addEventListener(e,()=>{if(at.down){at.down=false;now?.wait?.()}});
  for(const e of ['keydown','focusin','focusout'])el.addEventListener(e,()=>{if(over()){at.moved=performance.now();now.wait()}});
  for(const e of ['play','seeking','emptied'])v.addEventListener(e,()=>now?.film===film&&now.pause());
 }
 // the first picture of a film comes out of plain white
 const appear=(el,delay)=>{const veil=document.createElement('div'),gone=()=>veil.remove();veil.className='film-veil';el.append(veil);veil.animate({opacity:[1,0]},{delay,duration:180,fill:'both',easing:'cubic-bezier(.2,.66,.25,1)'}).finished.then(gone,gone)};
 function open(btn){
  const id=btn.dataset.film,el=$('#film-'+id),story=btn.closest('.story');steady();close({instant:true});folding?.finish();settle(true);
  const y=scrollY,from=story&&btn.closest('.scene').getBoundingClientRect(),host=story??el.parentElement,next=carry,rest=next?.rest??around(host);carry=null;
  const film=stages[id]??=ContourFilm(el,filmData[id]);
  now={btn,film,el,story,y,label:story?'':btn.innerHTML,at:performance.now(),from:y};
  const lively=story&&!next&&!still.matches,photo=lively&&btn.closest('.scene').cloneNode(true);
  if(lively){// the title and the reasons stay a moment behind the widening stage
   const words=story.cloneNode(false),c=getComputedStyle(story);words.append(...[...story.children].filter(e=>!e.matches('.cf,.film-paper')).map(e=>e.cloneNode(true)));
   words.querySelectorAll('[id],[data-film]').forEach(e=>['id','data-film'].forEach(a=>e.removeAttribute(a)));words.removeAttribute('id');words.inert=true;words.classList.add('film-words');
   words.style.cssText+=`;position:absolute;left:0;top:0;width:${story.offsetWidth}px;height:${story.offsetHeight}px;margin:0;z-index:0;pointer-events:none`;words.style.setProperty('display',c.display,'important');
   story.prepend(words);const gone=()=>words.remove();words.animate({opacity:[1,0]},{duration:140,fill:'forwards',easing:'cubic-bezier(.38,0,.42,1)'}).finished.then(gone,gone);
  }
  btn.setAttribute('aria-expanded','true');story?.classList.add('filming');document.documentElement.classList.add('film-open');
  if(!story)btn.innerHTML=btn.innerHTML.replace(/<path[^>]*>/,'<path d="M1 1h3.6v12H1zM7.4 1H11v12H7.4z"/>').replace(/<\/i>[\s\S]*$/,'</i>'+btn.dataset.hide);
  el.classList.add('opening');setTimeout(()=>el.classList.remove('opening'),160); // the first picture stands at once, nothing fades in from the last visit
  film.video.currentTime=0;film.open(); // inside the click, so the narrator may speak
  closeAfter(film,el);
  if(next)scrollTo({top:next.top,behavior:'instant'});
  const to=el.getBoundingClientRect(),to_=e=>e.offsetWidth<540?420:innerHeight<520?400:480,o={duration:to_(el),easing:'cubic-bezier(.2,.75,.25,1)'};
  if(!still.matches&&!next)el.animate(story
   ?[{clipPath:`inset(${Math.max(0,from.top-to.top)}px ${Math.max(0,to.right-from.right)}px ${Math.max(0,to.bottom-from.bottom)}px ${Math.max(0,from.left-to.left)}px round 26px)`},{clipPath:'inset(0 round 26px)'}]
   :[{clipPath:'inset(0 0 100% round 26px)',opacity:.3},{clipPath:'inset(0 round 26px)',opacity:1}],o);
  if(next&&!still.matches)appear(el,0);
  if(photo){// the picture the reader clicked dissolves into the recording on the same white surface
   photo.querySelectorAll('[data-film],a').forEach(e=>{e.removeAttribute('data-film');e.removeAttribute('href');e.removeAttribute('aria-controls')});photo.querySelectorAll('img').forEach(e=>{e.loading='eager';e.decoding='sync'});photo.inert=true;photo.classList.add('film-photo');
   photo.style.cssText=`left:${from.left-to.left}px;top:${from.top-to.top}px;width:${from.width}px;height:${from.height}px`;
   appear(el,60);el.append(photo);const gone=()=>photo.remove();photo.animate({opacity:[1,0]},{duration:140,fill:'forwards',easing:'cubic-bezier(.38,0,.42,1)'}).finished.then(gone,gone)}
  if(!still.matches)glide(rest,o);
  reveal(el);if(story)el.querySelector('.cf-pp').focus({preventScroll:true});
 }
 const buttons=[...document.querySelectorAll('[data-film]')];buttons.forEach(b=>b.addEventListener('click',()=>b.getAttribute('aria-expanded')==='true'?close():open(b)));
 document.querySelectorAll('[data-show]').forEach(b=>b.addEventListener('click',()=>{if(now?.story)close()}));
 // A click anywhere outside the stage closes the film. composedPath, because the button may have redrawn its label by now.
 document.addEventListener('click',e=>{const path=e.composedPath();if(now&&performance.now()-now.at>400&&!path.includes(now.el)&&!path.includes(now.btn))close()});
 // Escape belongs to the film only while the focus is on it, its button or nowhere.
 document.addEventListener('keydown',e=>{const f=document.activeElement;if(now&&e.key==='Escape'&&!e.defaultPrevented&&(now.el.contains(f)||f===now.btn||f===document.body))close({focus:true,back:true})});
 // A link to #video opens the film. The browser lets the narrator speak only after a click, so it may wait on Play.
 const linked=()=>{if(location.hash!=='#video'||buttons.length!==1||now)return;open(buttons[0]);const top=()=>now&&scrollTo({top:now.el.getBoundingClientRect().top+scrollY-20,behavior:'instant'});top();setTimeout(top,120)};
 document.readyState==='complete'?linked():addEventListener('load',linked);addEventListener('hashchange',linked);
}
}
