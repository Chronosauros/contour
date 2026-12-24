/* Layer "fit" of the film stage: a profile with more bands than the DAC has room for becomes a smaller set, and the set goes into the DAC.
   Every band is a hill or a valley with its number on top; together they make the dark curve. Neighbours stack into one, then the finished set, numbers and all, goes into the DAC's USB port while the real progress bar runs.
   D.fit {from,to: names in eq (the same name: nothing to merge); in: the curve appears; hills: the bands rise; out [[a,b,[i,j]]]: what the curve loses without two of them; back; merge [a,b]; home [a,b]: the DAC's curve is drawn over the phone's;
   lens [a,b]: the largest difference between the two, magnified; words [keys of text]: the names of the two curves, start: the name of what the DAC holds at first;
   next {show,from,to,home:[a,b],tag}: later the whole first set goes into another DAC, the next one in gear}. gear {usb:[x,y],turn}: the port on the photo and the angle of the way in. A film with edit has its bands move with the phone's. Everything is a function of S.t. */
{
const C=(x,a,b)=>Math.min(b,Math.max(a,x)),INK='29,27,25',ACC='240,122,58',made=new WeakMap(),board=document.createElement('canvas');
const plan=S=>{const moving=S.D.edit?.length;let P=made.get(S.D);if(P&&!moving)return P;const A=moving?S.M.eqAt(S.D.fit.from,S.t):S.EQ[S.D.fit.from],B=S.D.fit.to===S.D.fit.from?A:S.EQ[S.D.fit.to],near=f=>B.reduce((m,b,i)=>Math.abs(Math.log(b.f/f))<Math.abs(Math.log(B[m].f/f))?i:m,0),to=B===A?A.map((_,i)=>i):A.map(a=>near(a.f)),one=b=>Float32Array.from(S.FQ,f=>S.gainAt(b,f));
 made.set(S.D,P={A,B,groups:B.map((_,i)=>A.map((_,k)=>k).filter(k=>to[k]===i)),ra:A.map(one),rb:B.map(one)});P.all=P.ra.reduce((s,r)=>s.map((x,i)=>x+r[i]),new Float32Array(S.N+1));return P};
const chip=(S,cx,x,y,n,o={})=>{const r=(S.low?10:S.wide?14:11)*(o.z??1);if(r<=.5||o.a<=0)return;cx.save();cx.globalAlpha*=o.a??1;cx.shadowColor='#2a160850';cx.shadowBlur=7*S.k;cx.shadowOffsetY=2*S.k;cx.fillStyle=o.hot?S.acc:'#fff';cx.beginPath();cx.arc(x,y,r,0,7);cx.fill();cx.shadowColor='transparent';cx.lineWidth=S.wide?2:1.7;cx.strokeStyle=o.hot?'#fff':o.warm?S.acc:o.out?'#a39b92':S.ink;cx.stroke();
 cx.font=`700 ${r*(S.low?1.1:1.02)}px ${S.face}`;cx.textAlign='center';cx.textBaseline='middle';cx.fillStyle=o.hot?'#fff':o.warm?'#b4501a':o.out?'#8d867e':S.ink;cx.fillText(String(n),x,y+.5);if(o.out){cx.globalAlpha*=o.out;cx.strokeStyle='#8d867e';cx.lineWidth=S.wide?2:1.6;cx.beginPath();cx.moveTo(x-r*.72,y+r*.72);cx.lineTo(x+r*.72,y-r*.72);cx.stroke()}cx.restore()};
const trace=(S,cx,a,from=0,to=1)=>{cx.beginPath();const i0=Math.max(0,Math.floor(from*S.N)),i1=Math.min(S.N,Math.ceil(to*S.N));for(let i=i0;i<=i1;i++){const u=C(i/S.N,from,to),x=S.Xu(u),y=S.Y(a[i]);i>i0?cx.lineTo(x,y):cx.moveTo(x,y)}};
const area=(S,cx,top,bot,fill,edge,a,dash)=>{if(a<=.004)return;cx.save();cx.globalAlpha*=a;cx.beginPath();for(let i=0;i<=S.N;i++){const x=S.Xu(i/S.N),y=S.Y(top[i]);i?cx.lineTo(x,y):cx.moveTo(x,y)}for(let i=S.N;i>=0;i--)cx.lineTo(S.Xu(i/S.N),S.Y(bot?bot[i]:0));cx.closePath();cx.fillStyle=fill;cx.fill();if(edge){trace(S,cx,top);cx.strokeStyle=edge;cx.lineWidth=1.6;if(dash)cx.setLineDash([4,5]);cx.stroke()}cx.restore()};
const curve=(S,cx,a,c,w,alpha=1,from=0,to=1)=>{if(alpha<=0||to<=from)return;cx.save();cx.globalAlpha*=alpha;trace(S,cx,a,from,to);cx.strokeStyle=c;cx.lineWidth=w;cx.stroke();cx.restore()};
const times=(r,k)=>k===1?r:r.map(x=>x*k),peak=(S,b,k=1)=>({x:S.X(b.f),y:S.Y((b.k==='PEAK'?b.g:b.g/2)*k)});
const legend=(S,L)=>{const{cx}=S,z=S.low?12:S.wide?15:12.5,y=S.low?64:S.wide?122:S.G.y-S.G.db*9.9;let x=S.wide?S.xr:16;for(const[s,c,a]of L){if(a<=0)continue;cx.save();cx.globalAlpha*=C(a,0,1);cx.strokeStyle=c;cx.lineWidth=c===S.ink?3.4:5;cx.beginPath();cx.moveTo(x,y);cx.lineTo(x+18,y);cx.stroke();const w=S.words(s,x+26,y+.5,{size:z});cx.restore();x+=w+26+(S.wide?26:14)}};
// the logo lights up when the DAC has the set and stays warm after it
const logo=(S,a)=>{if(a<=0)return;const{cx,ax,ay}=S,r=S.gear.w*.085,g=cx.createRadialGradient(ax,ay,0,ax,ay,r);g.addColorStop(0,`rgba(255,134,66,${.95*a})`);g.addColorStop(.42,`rgba(${ACC},${.55*a})`);g.addColorStop(1,`rgba(${ACC},0)`);cx.fillStyle=g;cx.beginPath();cx.arc(ax,ay,r,0,7);cx.fill()};
// the set in one piece: e 0 in place, 1 inside the port. It turns into the port's direction, and its ends are soft, so it never looks like a cut-out
const parcel=(S,bands,sum,e,a,marks)=>{if(a<=0||e>=1)return;const cx=board.getContext('2d'),m=S.cx.getTransform().a,g=S.gear,G=S.D.gear[S.cur],W=S.cx.canvas.width,H=S.cx.canvas.height;if(board.width!==W||board.height!==H){board.width=W;board.height=H}cx.setTransform(m,0,0,m,0,0);cx.globalCompositeOperation='source-over';cx.clearRect(0,0,S.W,S.H);cx.lineJoin=cx.lineCap='round';
 const usb=G.usb??[.5,.4],turn=G.turn??0,px=S.port?.x??g.x+g.w*usb[0],py=S.port?.y??g.y+g.w*usb[1],q=S.soft(e),L=(S.low?90:S.wide?190:86),mx=S.Xu(.5),my=S.G.y,bx=px-Math.cos(turn)*L,by=py-Math.sin(turn)*L,x=(1-q)**2*mx+2*q*(1-q)*bx+q*q*px,y=(1-q)**2*my+2*q*(1-q)*by+q*q*py,k=S.mix(1,.03,q**.72);
 cx.translate(x,y);cx.rotate(turn*q*q);cx.scale(k,k);cx.translate(-mx,-my);for(const r of bands)area(S,cx,r,null,`rgba(${ACC},.24)`,`rgba(${ACC},.9)`,1);curve(S,cx,sum,S.acc,(S.wide?5:3.8)/Math.max(.3,k)**.6);
 const f=S.ease(e,.02,.3);if(f>0){const A=S.G.x0,B=S.G.x1,h=cx.createLinearGradient(A,0,B,0);h.addColorStop(0,`rgba(0,0,0,${1-f})`);h.addColorStop(.16,'#000');h.addColorStop(.84,'#000');h.addColorStop(1,`rgba(0,0,0,${1-f})`);cx.globalCompositeOperation='destination-in';cx.fillStyle=h;cx.fillRect(A-9,my-4000,B-A+18,8000);cx.globalCompositeOperation='source-over'}
 marks?.(cx,1-S.ease(e,.62,.86));S.cx.save();S.cx.setTransform(1,0,0,1,0,0);S.cx.globalAlpha=a*(1-S.ease(e,.94,1));S.cx.drawImage(board,0,0);S.cx.restore()};
const after=(S,t1)=>S.ease(S.t,t1-.1,t1+.25)*(1-.5*S.ease(S.t,t1+.6,t1+1.9));
// where the two curves differ most, magnified
const lens=(S,a)=>{if(a<=0)return;const{cx}=S,d=S.dacNew.map((x,i)=>Math.abs(x-S.ph[i]));let i=0;for(let j=1;j<S.N;j++)if(d[j]>d[i])i=j;const u=i/S.N,x=S.Xu(u),y0=S.Y(S.ph[i]),y1=S.Y(S.dacNew[i]),y=(y0+y1)/2,r=(S.low?34:S.wide?60:40)*S.settle(a,0,1),X=S.low?x+58:S.wide?x+96:58,Y=S.wide?S.H*(S.low?.69:.672):S.G.y+S.G.db*15,z=S.wide?5.2:7,small=r/z,an=Math.atan2(Y-y,X-x),ca=C(a*2,0,1);
 cx.save();cx.globalAlpha*=ca;cx.strokeStyle='#8d867e';cx.lineWidth=1.6;cx.beginPath();cx.arc(x,y,small,0,7);cx.stroke();cx.beginPath();cx.moveTo(x+Math.cos(an)*small,y+Math.sin(an)*small);cx.lineTo(X-Math.cos(an)*r,Y-Math.sin(an)*r);cx.stroke();
 cx.save();cx.shadowColor='#2a160840';cx.shadowBlur=20*S.k;cx.shadowOffsetY=6*S.k;cx.fillStyle='#fff';cx.beginPath();cx.arc(X,Y,r,0,7);cx.fill();cx.restore();cx.save();cx.beginPath();cx.arc(X,Y,r,0,7);cx.clip();cx.translate(X,Y);cx.scale(z,z);cx.translate(-x,-y);curve(S,cx,S.ph,S.ink,(S.wide?4.6:3.6)/z);curve(S,cx,S.dacNew,S.acc,(S.wide?4.6:3.6)/z);cx.restore();cx.lineWidth=S.wide?2.4:2;cx.strokeStyle=S.ink;cx.beginPath();cx.arc(X,Y,r,0,7);cx.stroke();
 S.words(S.D.fit.gap,S.wide?X-r-(S.low?9:16):X+r+9,Y,{size:S.low?16:S.wide?25:17,weight:600,align:S.wide?'right':'left'});cx.restore()};
(window.ContourLayers??={}).fit={own:true,over(S){const P=plan(S),F=S.D.fit,{cx,t}=S,[m0,m1]=F.merge,X=F.next,soft=(a,b)=>S.soft((t-a)/(b-a)),w=S.wide&&!S.low?3.8:3,thick=S.wide&&!S.low?5:3.2,in_=soft(F.in,F.in+.95),[mine,dac]=F.words??['pairPhone','pairDac'];
 S.zero();const flat=1-soft(F.in+.5,F.in+1.1);curve(S,cx,S.dacOld,S.acc,S.wide?5:3.8,flat);
 const s0=S.s0,s1=S.s1,lo=S.D.send[0][1],go=S.D.send.find(x=>x[1]>lo+.002)?.[0]??s0,p=t>=s1?1:C((S.prog(t)-lo)/(1-lo),0,1),len=m1-m0,stack=S.soft((t-m0)/(len*.72)),one=S.soft((t-m0-len*.5)/(len*.4)),home=soft(...F.home),up=k=>S.settle(t,F.hills+k*.075,.5),many=P.groups.some(g=>g.length>1);
 if(in_<=0){legend(S,[[S.T[F.start??'micro'],S.acc,1]]);return}
 S.echoes(soft(F.in+.3,F.in+1)*(1-soft(F.hills,F.hills+.8)));
 const lost=k=>Math.max(0,...(F.out??[]).map(([a,b,g])=>g.includes(k)?S.soft((t-a)/.45)*(1-S.soft((t-b+.1)/.4)):0));
 const gone=soft(s0-.1,s0+.2),keep=X?soft(X.show,X.show+.6):0,hot2=X?soft(X.hot,X.hot+.35):0;
 // what the curve loses without two of the bands
 let now=S.ph;const L=P.A.map((_,k)=>lost(k)),any=Math.max(0,...L);if(any>0){now=S.ph.slice();L.forEach((l,k)=>{if(l>0)for(let i=0;i<=S.N;i++)now[i]-=P.ra[k][i]*l});area(S,cx,S.ph,now,`rgba(${ACC},.36)`,null,any);cx.save();cx.setLineDash([S.wide?7:5,S.wide?7:5]);curve(S,cx,S.ph,'#8d867e',S.wide?2.4:2,any);cx.restore()}
 // the bands; those that share a place stack up and become one
 const fly1=soft(go-.05,go+.35)*(1-soft(F.home[0]-.1,F.home[0]+.3)),fly2=X?soft(X.from-.05,X.from+.35)*(1-soft(X.home[0]-.1,X.home[0]+.3)):0,calm=t<s0?1:Math.max(0,1-.86*soft(s0,go+.3))*(1-home);
 P.B.forEach((b,i)=>{const G=P.groups[i];if(G.length===1){const k=G[0],u=up(k);area(S,cx,times(P.ra[k],u),null,`rgba(${INK},${.09*(1-L[k])})`,`rgba(${INK},.34)`,C(u*2,0,1)*calm,L[k]>.5);return}
  const tint=soft(F.back,F.back+.6);if(one<1){let sum=new Float32Array(S.N+1);G.forEach((k,j)=>{const u=up(k),v=times(P.ra[k],u),base=times(sum,stack),top=base.map((x,q)=>x+v[q]);area(S,cx,top,base,`rgba(${INK},.09)`,`rgba(${INK},.34)`,C(u*2,0,1)*(1-tint)*calm);area(S,cx,top,base,`rgba(${ACC},${.22+.12*j})`,S.acc,tint*(1-one)*calm);sum=sum.map((x,q)=>x+v[q])})}
  area(S,cx,P.rb[i],null,`rgba(${ACC},.42)`,S.acc,one*calm)});
 if(X&&keep>0)P.ra.forEach(r=>area(S,cx,r,null,`rgba(${INK},.09)`,`rgba(${INK},.34)`,keep*(1-.86*soft(X.from,X.from+.35))*(1-soft(...X.home))));
 const rest=X?home*(1-soft(X.show-.1,X.show+.5))+soft(...X.home):home;
 curve(S,cx,now,S.ink,w+any*1.4+(S.wide?5:3)*rest,1-.66*Math.max(fly1,fly2),0,in_);
 // numbers: ten, then eight; they stay on the set while it goes into the DAC
 const settled=m1+(many?.2:0),eight=(c,a)=>{c.save();c.globalAlpha*=a;P.B.forEach((b,i)=>{const e=peak(S,b);chip(S,c,e.x,e.y,i+1,{hot:1})});c.restore()};
 if(t<F.home[0])parcel(S,P.rb,S.dacNew,p,gone,t>=s0+.2?eight:null);
 if(t<s0+.2)P.B.forEach((b,i)=>{const G=P.groups[i],e=peak(S,b);
  if(G.length>1){const tint=t>F.back+.25,q=S.soft((t-m0)/(len*.62)),fade=1-S.soft((t-m0-len*.5)/(len*.16)),born=S.settle(t,m0+len*.6,len*.55);G.forEach((k,j)=>{const a=P.A[k],u=up(k),off=(j-(G.length-1)/2)*(S.low?25:S.wide?31:22);chip(S,cx,S.mix(e.x+off,e.x,q),S.mix(S.Y(a.g*u),e.y,q),k+1,{z:C(u,0,1.15),warm:tint,a:fade})});if(born>0)chip(S,cx,e.x,e.y,i+1,{hot:1,z:born*(1+.3*(1-S.ease(t,settled,settled+.35)))})}
  else{const k=G[0],u=up(k),q=peak(S,P.A[k],u),h=S.ease(t,settled+i*.03,settled+.24+i*.03);chip(S,cx,q.x,q.y,h>.5?i+1:k+1,{hot:h>.5,z:C(u,0,1.15)*(1-.35*Math.sin(Math.PI*h)),out:L[k]})}});
 if(X&&keep>0){const ten=(c,a,hot)=>{c.save();c.globalAlpha*=a;P.A.forEach((b,k)=>{const G=P.groups.find(g=>g.includes(k)),q=G.length>1?(G.indexOf(k)-(G.length-1)/2)*(S.low?25:S.wide?31:22):0,e=peak(S,b),h=S.ease(t,X.hot+k*.03,X.hot+.24+k*.03);chip(S,c,e.x+q,e.y,k+1,{z:C(S.settle(t,X.show+k*.05,.45),0,1.15)*(hot?1:1-.35*Math.sin(Math.PI*h)),hot:hot||h>.5})});c.restore()};
  if(t<X.home[0]&&hot2>0)parcel(S,P.ra,P.all,C((t-X.from)/(X.to-X.from),0,1),hot2,t>=X.from?(c,a)=>ten(c,a,true):null);if(t<X.from)ten(cx,keep,false)}
 // the DAC has it: its curve is drawn over the phone's, from left to right
 if(!X||t<X.show+.6)curve(S,cx,S.dacNew,S.acc,thick,X?1-soft(X.show-.1,X.show+.5):1,0,home);if(X)curve(S,cx,P.all,S.acc,thick,1,0,soft(...X.home));
 if(F.lens)lens(S,C((t-F.lens[0])/.55,0,1)*(1-S.ease(t,F.lens[1]-.3,F.lens[1])));
 logo(S,!X||t<X.show+1?after(S,s1)*(X?1-soft(X.show,X.show+.6):1):after(S,X.to));
 const swap=X?soft(X.show,X.show+.5):0;legend(S,[[S.T[F.start??'micro'],S.acc,1-soft(F.in,F.in+.35)],...(t>F.in+.35?[[S.T[mine],S.ink,soft(F.in+.4,F.in+1)],[S.T[dac],S.acc,soft(s0,s0+.5)*(1-swap)]]:[]),...(X&&t>X.hot?[[S.T[X.tag]??X.tag,S.acc,soft(X.from,X.from+.5)]]:[])])}};
}
