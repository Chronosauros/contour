/* Layer "slots" of the film stage: one DAC, several stored profiles, a tap switches between them.
   D.slots {names [[t,name]]: the profile the DAC uses from second t; on [t]: the app says ON DAC, the DAC lights up; apps: second when a phone, a laptop and a tablet appear over the curve}. Everything is a function of S.t. */
{
const SIGN=[[.36,'M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3M11 18h2'],[.56,'M5.5 5.5h13v9.5h-13zM2.5 18.5h19'],[.76,'M4.5 5h15A1.5 1.5 0 0 1 21 6.5v11a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5v-11A1.5 1.500 0 0 1 4.500 5M18 11v2']];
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
