/* Plugging in the TRN Black Pearl: a layer of the film stage (film-stage.js, layers: ['plug']). Pictures from Blender; the cable and its plugs are measured on photos of the real ones.
   Places are in mm from the USB port of the phone, x to the right, y down; the phone is 72 x 152.8 mm.
   D.plug.wide, D.plug.tall: the two ways the things lie, below the phone and, on a narrow page, beside it. Each has
     rest, box: cable and DAC lying plugged in, on white, multiplied into the stage. path: the cable, port to socket. dac, turn: the middle of the DAC and its angle. glass {x,w,mid,db}: the curve on its glass, middle and width along the DAC, the level that lies in the middle, mm per dB.
     shot, area: the first seconds, a whole picture with a phone of its own; its last frame is the stage itself. shot2: the same in full size, for dense screens. shots: the same as single pictures, for the render to a file.
   D.plug.bands [t]: when each band's number appears. parts [[t0,t1]]: when each band slides into the phone; its light then runs down the cable, and when it is in the DAC the orange line takes its shape.
   read [t0,t1]: the long glow of the read-back, from the DAC up to the phone. match [t0,t1]: a glint along the two lines, with the narrator's words about it.
   D.plug.end: the second the shot ends. graph: when the graph comes in beside the arriving phone; until then the controls step aside while the film plays.
   talk [[t0,t1]]: sentences that stand beside the clock.
   D.plug.cam [{t,d,low}]: 1 = the lower edge of the phone with the cable and the DAC, 0 = the top of the phone. */
{
const load=src=>{const i=new Image();i.src=src;i.done=i.decode().catch(()=>{});return i};
const CSS=`.cf-plug:not(.stack) .cf-head{opacity:var(--head,1)}.cf-plug:not(.stack) .cf-foot{opacity:var(--foot,1);transition:opacity .15s}.cf-plug .cf-foot:is(:hover,:has(:focus-visible)){opacity:1}@media(hover:none){.cf-plug.aside:not(.stack) .cf-foot{pointer-events:none}}.cf-low{position:absolute;left:0;top:0;z-index:0;pointer-events:none}.cf-plug:not(.stack) .cf-low,.cf-plug.cf-file .cf-foot{display:none}`;
let P=null;
const open=S=>{const D=S.D.plug,root=S.cx.canvas.parentNode;if(P?.root===root)return P;
 const q=s=>root.querySelector(s),phone=q('.cf-phone'),under=document.createElement('canvas');under.className='cf-low';under.setAttribute('aria-hidden','true');phone.before(under);root.classList.add('cf-plug');
 if(!document.getElementById('cf-plug')){const c=document.createElement('style');c.id='cf-plug';c.textContent=CSS;document.head.append(c)}
 P={root,D,under,phone,cap:q('.cf-cap'),main:q('video'),pics:new Map()};return P};
// The shot on the page: a silent video beside the film. It starts with the film's first moving picture and keeps to its clock by running a little faster or slower.
// A jump shows as a hitch, so it is left for a real one: a chapter, a replay, a long stall. When the shot cannot load or play, the film goes on without it.
const REDRAW='loadeddata',follow=src=>{P.stop?.();const {main,D}=P,v=P.video=document.createElement('video'),over=new AbortController(),{signal}=over;P.stop=()=>{over.abort();v.pause();v.removeAttribute('src');v.load()};Object.assign(v,{muted:true,playsInline:true,preload:'auto',src});v.setAttribute('muted','');
 const mine=()=>P.video===v,off=()=>{if(mine()){P.video=null;main.dispatchEvent(new Event(REDRAW))}};
 P.sync=()=>{if(!mine()||main.seeking)return;const t=main.currentTime,run=!main.paused&&!main.ended&&main.readyState>2&&t<D.end;if(!run){if(!v.paused)v.pause();if(main.ended?v.currentTime>.02:main.paused&&t<D.end&&Math.abs(v.currentTime-t)>.012)if(!v.seeking)v.currentTime=main.ended?0:t;return}
  if(v.seeking||v.readyState<2)return;const lag=t-v.currentTime,far=Math.abs(lag);if(far>.3){v.currentTime=t;return}
  const rate=far>.03||v.playbackRate!==1&&far>.008?1+Math.max(-.2,Math.min(.2,lag*2.5)):1;if(Math.abs(rate-v.playbackRate)>.02||rate===1&&v.playbackRate!==1)v.playbackRate=rate;
  if(v.paused&&t>0)v.play().catch(e=>{if(e.name==='NotAllowedError')off()})};
 for(const e of ['play','playing','pause','seeked','timeupdate','ended','waiting'])main.addEventListener(e,P.sync,{signal});v.addEventListener('seeked',()=>{P.sync();if(main.paused)main.dispatchEvent(new Event(REDRAW))},{signal});v.addEventListener(REDRAW,()=>{P.sync();main.dispatchEvent(new Event(REDRAW))},{signal});v.addEventListener('error',off,{signal});
 // Some browsers fetch nothing before play(): iOS, a phone that saves data. A silent start makes them fetch; P.sync rests the shot again until the film moves.
 v.addEventListener('playing',P.sync,{signal});P.prime=()=>{if(mine()&&v.readyState<2)v.play().catch(e=>{if(e.name==='NotAllowedError')off()})}};
// ready when both can play without a stop; nothing to wait for later in the film
const gone=v=>new Promise(ok=>{const t=setInterval(()=>{if(P.video!==v){clearInterval(t);ok()}},100);setTimeout(()=>clearInterval(t),4500)});
const both=()=>{const {main,video:v,D}=P,can=(x,n)=>new Promise(ok=>{if(x.readyState>=n||x.error)return ok();for(const e of ['canplaythrough','error'])x.addEventListener(e,ok,{once:true});if(n<4)x.addEventListener('canplay',ok,{once:true})});if(!v||main.currentTime>=D.end||v.readyState>3&&main.readyState>2)return null;setTimeout(P.prime,200);return Promise.race([Promise.all([can(v,3),can(main,3)]),gone(v)])};
const single=n=>{let i=P.pics.get(n);if(!i){i=load(P.lay.shots.replace('#',String(n).padStart(4,'0')));P.pics.set(n,i);if(P.pics.size>24)P.pics.delete(P.pics.keys().next().value)}return i};
window.plugReady=t=>P&&Promise.all([P.rest.done,...(t<P.D.end?[single(Math.round(t*60)).done]:[])]);
// sizes: k px per mm and the port, where the lower edge of the phone is shown; the stage is told how large the phone is there
const fit=S=>{const {D,main}=P,key=S.W+'x'+S.H+S.wide;if(P.key===key)return;P.key=key;const W=S.W,band=W>600?270:232;let z=1,first=1,o;
 // on the page the controls stand at the bottom, so the things are a little smaller and end above them
 if(S.wide){const{whole,near}=S,k=S.D.file?near/72:S.low?Math.min(near/72,(S.H-64)/120):Math.min(near/72,(S.H-116)/126);z=Math.log(72*k/whole)/Math.log(near/whole);o={k,x:S.x0+36*k,y:S.D.file?S.H*.417:56*k,name:'wide'}}
 else{const edge=S.G.y-band*.39,slim=W<560,k=slim?Math.min(W/124,edge/107):Math.min(W/158,edge/100),{whole,near}=S,full=slim?near:Math.max(near,W*.76);z=Math.log(72*k/whole)/Math.log(near/whole);first=Math.log(full/whole)/Math.log(near/whole);   // on a tablet the phone starts larger, so the shot reaches both edges, and the shot stands higher until the camera moves, so the plug is in view
  o={k,lift:(full-near),x:slim?(W-124*k)/2+37*k:(W-150*k)/2+36*k,y:edge-(slim?48.5:70)*k,edge,band,name:slim?'tall':'wide'}}
 P.o=o;S.D.cam=D.cam.map(c=>({t:c.t,d:c.d,z:c.low?z:first,v:0}));const lay=D[o.name];if(P.lay!==lay){P.lay=lay;P.way=null;P.rest=load(lay.rest);if(!S.D.file){P.first=load(lay.still);P.first.done.then(()=>main.dispatchEvent(new Event(REDRAW)));follow(lay.shot)};P.rest.done.then(()=>main?.dispatchEvent(new Event(REDRAW)))}
 if(!S.D.file)requestAnimationFrame(()=>main?.dispatchEvent(new Event(REDRAW)))};
const set=(k,v)=>{const m=P.vars??={};if(m[k]===v)return;P.root.style.setProperty(k,m[k]=v);if(k==='--foot')P.root.classList.toggle('aside',v<.5)};
const put=(c,S,img,box)=>{const m=S.phone.w/72,p=S.phone.port;c.imageSmoothingQuality='high';c.drawImage(img,p.x+box[0]*m,p.y+box[1]*m,(box[2]-box[0])*m,(box[3]-box[1])*m)};
const RUN=.58,glide=x=>x<=0?0:x>=1?1:x*x*(3-2*x)*.35+x*.65;
// the EQ as light: down the cable while the phone writes, back up while Contour reads, and it stays in the DAC. Both ways of mixing leave white white: 'screen' gives the black things a little haze, 'color-dodge' lights what is not quite black, the strands and the print, so the light looks lit and not brown
const at=(L,u)=>{const d=Math.min(1,Math.max(0,u))*L.at(-1)[2];let i=1;while(i<L.length-1&&L[i][2]<d)i++;const a=L[i-1],b=L[i],x=(d-a[2])/(b[2]-a[2]||1);return[a[0]+(b[0]-a[0])*x,a[1]+(b[1]-a[1])*x]};
const light=(S,cx)=>{const {D,lay}=P,{t}=S,m=S.phone.w/72,p=S.phone.port;if(t<S.s0-.1)return;
 const L=P.way??=lay.path.reduce((a,q)=>{const l=a.at(-1);a.push([...q,l?l[2]+Math.hypot(q[0]-l[0],q[1]-l[1]):0]);return a},[]);
 cx.save();cx.globalCompositeOperation='screen';// the light is gathered once on a small canvas of its own, so it stays smooth, and then laid over the picture
 const box=P.lit??=document.createElement('canvas'),q=.36*cx.canvas.width/S.W,H=cx.canvas.height*S.W/cx.canvas.width,bw=Math.round(S.W*q),bh=Math.round(H*q);if(box.width!==bw||box.height!==bh){box.width=bw;box.height=bh}
 const lx=box.getContext('2d');lx.setTransform(q,0,0,q,0,0);lx.clearRect(0,0,S.W,H);let any=false;
 const blob=(x,y,r,a)=>{if(a<.004)return;any=true;const g=lx.createRadialGradient(x,y,0,x,y,r);g.addColorStop(0,`rgba(0,0,0,${a})`);g.addColorStop(.45,`rgba(0,0,0,${a*.55})`);g.addColorStop(1,'rgba(0,0,0,0)');lx.fillStyle=g;lx.beginPath();lx.arc(x,y,r,0,7);lx.fill()};
 const shine=()=>{if(!any)return;cx.save();cx.imageSmoothingQuality='high';for(const[mode,k,c]of[['screen',.5,'rgb(255,120,46)'],['color-dodge',1,'rgb(226,152,86)']]){lx.globalCompositeOperation='source-in';lx.fillStyle=c;lx.fillRect(0,0,S.W,H);lx.globalCompositeOperation='source-over';cx.globalCompositeOperation=mode;cx.globalAlpha=k;cx.drawImage(box,0,0,S.W,H)}cx.restore()};
 // one light at u with a tail behind it; dir 1: into the DAC
 const run=(u,dir,k=1)=>{for(let i=0;i<20;i++){const v=u-dir*i*.0155;if(v<-.02||v>1.02)continue;const[x,y]=at(L,v),e=Math.min(1,(v+.02)/.05)*Math.min(1,(1.02-v)/.05);blob(p.x+x*m,p.y+y*m,(5.4-i*.11)*m,k*e*.34*(1-i/20)**1.5)}};
 if(!S.calm){for(const[,b]of D.parts){const u=(t-b)/RUN;if(u>-.02&&u<1.35)run(glide(Math.min(1,u))+Math.max(0,u-1),1)}
  // the read-back looks different: one long even glow that grows from the DAC to the phone and lets go of the DAC behind it
  const[a,b]=D.read,h=S.soft((t-a)/((b-a)*.62)),g=S.soft((t-a-(b-a)*.38)/((b-a)*.62));if(t>a&&t<b)for(let i=0;i<=96;i++){const v=.985-i/96*1.005,on=S.ease(1.02-v,g*1.04-.06,g*1.04+.02)*(1-S.ease(1.02-v,h*1.04-.03,h*1.04+.05)),q=at(L,v);blob(p.x+q[0]*m,p.y+q[1]*m,3.7*m,on*.165)}}
 shine();
 // the glass is empty until the EQ arrives; then the same curve as on the right draws itself there, from the plug's side: the half of band 1, the half of band 2, and the end meets ON DAC
 const u1=D.parts[0][1]+RUN*.9,u2=D.parts[1][1]+RUN*.9,r=S.calm?+(t>=S.s1):.5*S.soft((t-u1)/.55)+.38*S.soft((t-u2)/.6)+.12*S.soft((t-S.s1+.62)/.62);if(r>.002){
  const G=lay.glass,N=Math.max(2,Math.round(r*S.N)),X=i=>(G.x+(i/S.N-.5)*G.w)*m,Y=i=>-(S.dacNew[i]-G.mid)*G.db*m,lit=.75+.5*(t>=S.s1?Math.exp(-(t-S.s1)*2.4):0),path=(a,b)=>{cx.beginPath();for(let i=a;i<=b;i++)i>a?cx.lineTo(X(i),Y(i)):cx.moveTo(X(i),Y(i))};
  cx.translate(p.x+lay.dac[0]*m,p.y+lay.dac[1]*m);cx.rotate(-lay.turn*Math.PI/180);cx.lineCap=cx.lineJoin='round';const w=Math.max(.40*m,1.5),px=cx.canvas.width/S.W;
  // a thin line of light with a soft halo; the halo is a shadow, which knows nothing of the transform, so its size is in the canvas's own pixels. The line that casts it is drawn far outside the picture: only the halo comes in, and the line itself is drawn once, with clean edges
  cx.strokeStyle='#ff7a32';cx.lineWidth=w;const M=cx.getTransform();cx.save();cx.globalCompositeOperation='screen';cx.setTransform(M.a,M.b,M.c,M.d,M.e-1e4,M.f);cx.shadowOffsetX=1e4;path(0,N);for(const[b,a]of[[4.4,.75],[1.5,.9]]){cx.shadowColor=`rgba(255,104,32,${Math.min(1,a*lit)})`;cx.shadowBlur=b*m*px;cx.stroke()}cx.restore();
  cx.globalCompositeOperation='source-over';path(0,N);cx.stroke();path(0,N);cx.strokeStyle=`rgba(255,190,140,${Math.min(1,.6*lit)})`;cx.lineWidth=w*.36;cx.stroke();
  // the point that draws
  const h=1-S.soft((r-.97)/.03);if(h>0){const x=X(N),y=Y(N),q=1.5*m,g=cx.createRadialGradient(x,y,0,x,y,q);for(const[k,a]of[[0,.95],[.18,.6],[.4,.22],[.7,.05],[1,0]])g.addColorStop(k,`rgba(255,${Math.round(205-90*k)},${Math.round(150-110*k)},${a*h})`);cx.globalCompositeOperation='screen';cx.fillStyle=g;cx.beginPath();cx.arc(x,y,q,0,7);cx.fill()}}
 cx.restore()};
// the bands as hills with their numbers, the same picture as in the Micro film (film-fit.js)
const INK='29,27,25',ACC='240,122,58',C=(x,a,b)=>Math.min(b,Math.max(a,x));
const chip=(S,x,y,n,z,hot)=>{const{cx}=S,r=(S.wide?14*S.u+(S.low?1:0):11)*z;if(r<=.5)return;cx.save();cx.shadowColor='#2a160850';cx.shadowBlur=7*S.k;cx.shadowOffsetY=2*S.k;cx.fillStyle=hot?S.acc:'#fff';cx.beginPath();cx.arc(x,y,r,0,7);cx.fill();cx.shadowColor='transparent';cx.lineWidth=S.wide?2:1.7;cx.strokeStyle=hot?'#fff':S.ink;cx.stroke();S.words(String(n),x,y+.5,{size:r*1.02,weight:700,align:'center',color:hot?'#fff':S.ink});cx.restore()};
const hill=(S,r,fill,edge,a)=>{if(a<=.004)return;const{cx}=S;cx.save();cx.globalAlpha*=a;cx.beginPath();for(let i=0;i<=S.N;i++){const x=S.Xu(i/S.N),y=S.Y(r[i]);i?cx.lineTo(x,y):cx.moveTo(x,y)}cx.lineTo(S.Xu(1),S.Y(0));cx.lineTo(S.Xu(0),S.Y(0));cx.closePath();cx.fillStyle=fill;cx.fill();S.line(r);cx.strokeStyle=edge;cx.lineWidth=1.6;cx.stroke();cx.restore()};
const curve=(S,a,c,w,alpha=1)=>{if(alpha<=0)return;S.cx.save();S.cx.globalAlpha*=alpha;S.line(a);S.cx.strokeStyle=c;S.cx.lineWidth=w;S.cx.stroke();S.cx.restore()};
// a band on its way from its place (e 0) into the phone (e 1): along the curve's own line, behind the edge of the phone; on a narrow page behind the edge of the sheet
const carry=(S,e,x,y,draw)=>{const{cx}=S,q=S.soft(e),k=S.mix(1,.42,q),p=S.phone,X=p.x+p.w*.5,Y=S.wide?S.G.y:P.o.edge-34;cx.save();cx.beginPath();S.wide?cx.rect(0,0,S.W,S.H):cx.rect(0,P.o.edge,S.W,S.H);cx.clip();cx.translate(S.mix(x,X,q),S.mix(y,Y,q));cx.scale(k,k);cx.translate(-x,-y);draw(k);cx.restore()};
const bands=(S,on)=>{const {D}=P,{cx,t}=S,w=S.wide&&!S.low?3.8:3,o=S.wide&&!S.low?5:3.8,B=S.M.eqAt('mine',t),R=B.map(b=>S.bandOf(b,S.FQ)),top=b=>({x:S.X(b.f),y:S.Y(b.g)}),sent=S.soft((t-S.s0)/.4),done=S.soft((t-S.s1+.12)/.3);
 cx.save();cx.globalAlpha=on;S.echoes(on*(1-.6*S.ease(t,D.bands[0],D.bands[0]+.6)));S.zero();
 // the orange line is what the DAC plays: flat, until a band has arrived there
 const in_=D.parts.map(([,b])=>S.settle(t,b+RUN*.96,.42)),dac=S.dacOld.map((x,i)=>x+R.reduce((n,r,k)=>n+r[i]*in_[k],0));
 B.forEach((b,i)=>hill(S,R[i],`rgba(${INK},.09)`,'transparent',1-.35*sent));
 curve(S,dac,S.acc,o);curve(S,S.ph,S.ink,w+o*done,1-.25*sent*(1-done));if(sent>0)curve(S,dac,S.acc,o,Math.max(done,sent));
 // each band leaves for the phone on its own
 B.forEach((b,i)=>{const[a,z]=D.parts[i],e=C((t-a)/(z-a),0,1),q=top(b),u=S.settle(t,D.bands[i],.45);if(e<1){if(t<a){if(u>0)chip(S,q.x,q.y,i+1,C(u,0,1.15),t>S.s0-.05)}else carry(S,e,q.x,S.G.y,k=>{hill(S,R[i],`rgba(${ACC},.42)`,S.acc,1);chip(S,q.x,q.y,i+1,Math.min(1.5,.4/k+.6),1)})}
  const v=S.settle(t,z+RUN*.96,.4);if(v>0)chip(S,q.x,q.y,i+1,C(v,0,1.15),1)});
 // the match: one glint along both lines
 const[a,b]=D.match,u=(t-a)/(b-a);if(u>0&&u<1&&!S.calm){const c=S.soft(u)*1.16-.08;for(let i=0;i<12;i++){const x0=c-.07+i*.0117,x1=x0+.0125;if(x1<0||x0>1)continue;S.line(S.ph,0,1,Math.max(0,x0),Math.min(1,x1));cx.lineCap='butt';cx.strokeStyle=`rgba(255,240,228,${(.95*Math.sin(Math.PI*(i+.5)/12)).toFixed(3)})`;cx.lineWidth=o;cx.stroke()}cx.lineCap='round'}
 // whose line is whose
 const z=S.low?12.5:S.wide?17:13,y=S.low?S.mix(66,24,S.ease(t,4.6,5.2)):S.wide?S.mix(122,46,S.ease(t,4.6,5.2)):S.G.y-S.G.db*9.9;let x=S.wide?S.xr:16;for(const[n,c]of[[S.T.onPhone,S.ink],[S.T[S.D.gear[0].tag]??S.D.gear[0].tag,S.acc]]){cx.save();cx.globalAlpha*=S.ease(t,D.graph+.3,D.graph+.8);cx.strokeStyle=c;cx.lineWidth=c===S.ink?3.6:5;cx.beginPath();cx.moveTo(x,y);cx.lineTo(x+20,y);cx.stroke();const l=S.words(n,x+29,y+.5,{size:z});cx.restore();x+=l+29+(S.wide?28:14)}cx.restore()};
const clock=S=>{const C=S.D.clock;if(!C||S.t<C.t0-.3)return;const {o}=P,{cx}=S,a=S.ease(S.t,C.t0-.3,C.t0),q=(Math.min(C.t1,Math.max(C.t0,S.t))-C.t0).toFixed(1),z=S.wide?S.H*.158:50,w=[...q].reduce((n,g)=>n+(g==='.'?.27:.6)*z,0)+z*.42,lines=S.T.clock.split('|');
 const x=S.wide?S.xr-4:S.W-18-w,y=S.wide?S.H*.565-(S.low?Math.max(0,(364-S.H)*.16):0):o.edge+o.band*.95;cx.font=`500 ${z}px ${S.face}`;let X=x;for(const g of q){const v=(g==='.'?.27:.6)*z;S.words(g,X+v/2,y,{size:z,weight:500,align:'center',base:'alphabetic',a});X+=v}S.words('s',X+z*.06,y,{size:z*.42,weight:500,base:'alphabetic',a});
 // the small words beside the clock make room for a sentence
 const free=P.D.talk.reduce((n,[u,v])=>n*(1-S.ease(S.t,u-.35,u-.05)*(1-S.ease(S.t,v,v+.3))),1);
 lines.forEach((l,i)=>S.wide?S.words(l,x+w+(S.low?10:16),y-z*.33+i*(S.low?15:21),{size:S.low?12:15.5,color:S.dim,a:a*free}):S.words(l,x-12,y-22+i*16,{size:12.5,color:S.dim,a,align:'right'}))};
(window.ContourLayers??={}).plug={own:true,gear:true,
 wait:()=>P&&both(),covers:S=>!S.D.file&&S.wide&&S.t<P.D.graph&&P.video?.readyState>1&&!P.video.seeking,source(S){const v=P?.video;return v&&S.t<P.D.end&&!v.paused&&!v.ended?v:null},
 place(S){const {D,phone,cap}=open(S);fit(S);const f=S.phone,{o}=P;let low=D.cam[0].low;for(const c of D.cam.slice(1)){if(S.t<c.t)break;low=S.mix(low,c.low,S.calm?1:S.soft((S.t-c.t)/c.d))}
  const m=f.w/72,tall=152.8*m,x0=o.x-f.w/2,y0=o.y-tall,rest=low===0||low===1?Math.round:q=>q,dx=rest(S.mix(f.x,x0,low)-f.x),dy=rest(S.mix(f.y,y0,low)-f.y),x=f.x+dx,y=f.y+dy;P.sync?.();S.phone={...f,x,y,port:{x:x+f.w/2,y:y+tall}};
  if(S.wide){S.G.y=S.mix(S.H*.46,S.H*.285,low);S.G.db=S.mix(S.H*.030,S.H*.0195,low);set('--head',(1-S.ease(S.t,4.3,4.8)).toFixed(3));set('--foot',S.calm||(P.main?.paused??true)?'1':(1-S.ease(S.t,.05,.4)*(1-S.ease(S.t,D.graph,D.graph+.5))).toFixed(3));const at=S.t<4?`top:${S.H*(S.low?.19:.155)}px;bottom:auto`:S.t<D.talk[0][0]-.4?`top:${(S.H*(.70-.175*low)).toFixed(2)}px;bottom:auto`:S.low?`top:${S.H*.44}px;bottom:auto;left:${S.xr+S.H*.158*1.75+12}px;right:12px`:S.W<1040?`top:${S.H*.445}px;bottom:auto;left:${S.xr+S.H*.158*1.75+14}px;right:20px;font-size:17px`:`top:${S.H*.452}px;bottom:auto;left:${S.xr+S.H*.158*2.05+34}px;max-width:400px`;if(P.at!==at)cap.style.cssText=P.at=at}else if(P.at){P.at='';cap.style.cssText=''}
  S.ax=S.phone.port.x+P.lay.dac[0]*m;S.ay=S.phone.port.y+P.lay.dac[1]*m},
 under(S){const {D,rest,lay,o}=P,{cx,t}=S,on=S.ease(t,D.graph,D.graph+.55);
  // on a narrow page the stage's canvas stands above the phone, so the things get one of their own below it
  let c=cx;if(!S.wide){const k=cx.canvas.width/S.W,w=cx.canvas.width,h=Math.round(o.edge*k),u=P.under;if(u.width!==w||u.height!==h){u.width=w;u.height=h;u.style.width=S.W+'px';u.style.height=h/k+'px'}c=u.getContext('2d');c.setTransform(k,0,0,k,0,0);c.fillStyle='#fff';c.fillRect(0,0,S.W,S.H)}
  c.save();if(rest.naturalWidth){c.save();c.globalCompositeOperation='multiply';put(c,S,rest,lay.box);c.restore()}light(S,c);c.restore();if(!on)return;bands(S,on)},
 over(S){clock(S)},
 // the shot stands above the phone of the stage until its last frame, which is the same picture; the canvas fades as a whole, or its white would lighten the black phone
 top(S){const {D,lay,o}=P,c=S.top;c.canvas.style.opacity=S.t<D.end?(1-S.ease(S.t,D.end-.05,D.end)).toFixed(3):'';if(S.t>=D.end)return;const v=P.video,img=S.D.file?single(Math.round(S.t*60)):v?.readyState>1&&(S.t>.4||v.currentTime<.6)?v:S.t<.4?P.first:null;if(!(img?.naturalWidth||img?.readyState>1))return;
  const low=S.wide?S.H:o.edge+o.band*(1-S.soft((S.t-D.end+.75)/.65));c.beginPath();c.rect(0,0,S.W,low);c.clip();c.fillStyle='#fff';c.fillRect(0,0,S.W,S.H);c.translate(0,-(o.lift??0)*(1-S.soft((S.t-1.9)/1.4)));put(c,S,img,lay.area);
  if(!S.wide){c.setTransform(c.canvas.width/S.W,0,0,c.canvas.width/S.W,0,0);const g=c.createLinearGradient(0,low-30,0,low);g.addColorStop(0,'#fff0');g.addColorStop(1,'#fff');c.fillStyle=g;c.globalAlpha=1-S.soft((S.t-2.6)/.4);c.fillRect(0,low-30,S.W,30);c.globalAlpha=1}
  // the graph lies on the stage below; its copy here is multiplied, so it starts at the phone's black edge wherever the phone is
  if(S.wide&&S.t>D.graph){const g=S.cx.canvas,k=g.width/S.W,x=S.phone.x+S.phone.w-S.phone.w*.04;c.globalCompositeOperation='multiply';c.drawImage(g,x*k,0,g.width-x*k,g.height,x,0,S.W-x,S.H);c.globalCompositeOperation='source-over'}}};
}
