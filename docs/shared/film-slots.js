/* Layer "slots" of the film stage: one DAC, several stored profiles, a tap switches between them.
   D.slots {names [[t,name]]: the profile the DAC uses from second t; on [t]: the app says ON DAC, the DAC lights up; apps: second when music, film and game appear over the curve}. Everything is a function of S.t. */
{
const SIGN=[[.36,'M9 18V5l10-2v13M9 18a3 3 0 1 1-6 0 3 3 0 0 1 6 0M19 16a3 3 0 1 1-6 0 3 3 0 0 1 6 0'],[.56,'M4 4h16v16H4zM10 8.5v7l6-3.5z'],[.76,'M7 7h10a5 5 0 0 1 5 5v2.5a3 3 0 0 1-5.4 1.8L15.5 15h-7l-1.1 1.3A3 3 0 0 1 2 14.5V12a5 5 0 0 1 5-5M7 10v3M5.5 11.5h3M16 10.5v0M18 12.5v0']];
window.ContourLayers={...window.ContourLayers,slots:{
 under(S){// the DAC glows with the profile it uses, brighter each time the app confirms one
  const{cx,ax,ay}=S,C=S.D.slots,p=C.on.reduce((m,t)=>S.t>=t?Math.max(m,Math.exp(-(S.t-t)*2)):m,0),r=S.gear.w*(.26+.07*p),a=.5+.4*p,g=cx.createRadialGradient(ax,ay,r*.1,ax,ay,r);g.addColorStop(0,`rgba(240,122,58,${a})`);g.addColorStop(.45,`rgba(240,122,58,${a*.4})`);g.addColorStop(1,'rgba(240,122,58,0)');cx.fillStyle=g;cx.beginPath();cx.arc(ax,ay,r,0,7);cx.fill()},
 over(S){
  const{cx}=S,C=S.D.slots,size=S.low?12:S.wide?15:12.5,y=S.low?64:S.wide?122:S.G.y-S.G.db*9.9,x=S.wide?S.xr:16,i=C.names.reduce((m,n,k)=>S.t>=n[0]?k:m,0);
  cx.strokeStyle=S.acc;cx.lineWidth=5;cx.beginPath();cx.moveTo(x,y);cx.lineTo(x+18,y);cx.stroke();const w=S.words(S.T.melody,x+26,y+.5,{size});
  const u=i?S.soft((S.t-C.names[i][0])/.3):1,put=(n,a,d)=>a>0&&S.words(n,x+26+w+(S.wide?14:10),y+.5+d,{size,weight:700,color:'#b4501a',a});if(i)put(C.names[i-1][1],1-u*2,-7*u);put(C.names[i][1],i?u*2-1:1,7*(1-u));
  if(S.t>C.apps)SIGN.forEach(([u,d],k)=>{const a=S.calm?1:S.settle(S.t,C.apps+k*.22,.5);if(a<=0)return;const R=S.low?16:S.wide?27:17,X=S.Xu(u),Y0=S.Y(S.at(S.ph,u)),Y=Y0-(S.low?44:S.wide?76:36)-(1-a)*18;cx.save();cx.globalAlpha=Math.min(1,a);cx.strokeStyle=S.acc;cx.lineWidth=2;cx.setLineDash([1,7]);cx.beginPath();cx.moveTo(X,Y+R);cx.lineTo(X,Y0-4);cx.stroke();cx.setLineDash([]);
   cx.shadowColor='#2a160838';cx.shadowBlur=18;cx.shadowOffsetY=6;cx.fillStyle='#fff';cx.beginPath();cx.arc(X,Y,R*Math.max(.01,a),0,7);cx.fill();cx.shadowColor='transparent';const z=R*.046*a;cx.translate(X,Y);cx.scale(z,z);cx.translate(-12,-12);cx.strokeStyle=S.ink;cx.lineWidth=1.8;cx.stroke(new Path2D(d));cx.restore()})}}};
}
