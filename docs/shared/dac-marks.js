/* The chrome DAC badges (community, sent, backed): flat drawings, live light. Look approved by the owner on 02.12.2026.
   <span class="dmk" data-k="community|sent|backed"><img ...></span>: one WebGL2 context draws every mark on a canvas over the picture;
   without WebGL2 or JavaScript the picture (docs/images/marks/) stays. The marks lean to the mouse, to the tilt of the phone and to the
   scroll, and turn like a coin when their card opens or when they are pressed. With reduced motion they stand still. */
(function(){
"use strict";
var ART={"community":{"shape":"<circle cx=\"12\" cy=\"12\" r=\"9.900\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.2\" stroke-linejoin=\"round\"><circle cx=\"12\" cy=\"12\" r=\"9.900\"/></g>","glyph":"<circle cx=\"12\" cy=\"9.100\" r=\"2.600\"/><path d=\"M7.300 17.200c0-2.800 1.900-4.500 4.700-4.500s4.700 1.700 4.700 4.500c0 .5-.4.800-.8.800H8.100c-.4 0-.8-.3-.8-.8z\"/><circle cx=\"6.500\" cy=\"10.500\" r=\"1.650\"/><circle cx=\"17.500\" cy=\"10.500\" r=\"1.650\"/><path d=\"M6.900 12.900c-2-.2-3.500.9-3.600 2.800 0 .4.300.7.600.7h2.100c.1-1.400.4-2.500.9-3.500zM17.100 12.900c2-.2 3.500.9 3.600 2.800 0 .4-.3.700-.6.700H18c-.1-1.400-.4-2.500-.9-3.500z\"/>"},"sent":{"shape":"<path d=\"M12.00 10.22C11.44 10.22 7.30 7.12 7.30 4.30C7.30 2.70 8.47 1.58 9.84 1.58C10.78 1.58 11.58 2.09 12.00 2.89C12.42 2.09 13.22 1.58 14.16 1.58C15.53 1.58 16.70 2.70 16.70 4.30C16.70 7.12 12.56 10.22 12.00 10.22Z\"/><rect x=\"2.500\" y=\"8.600\" width=\"19\" height=\"5\" rx=\"1.500\"/><path d=\"M4.100 12.600h15.800v7.200a2 2 0 0 1-2 2H6.100a2 2 0 0 1-2-2z\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.2\" stroke-linejoin=\"round\"><path d=\"M12.00 10.22C11.44 10.22 7.30 7.12 7.30 4.30C7.30 2.70 8.47 1.58 9.84 1.58C10.78 1.58 11.58 2.09 12.00 2.89C12.42 2.09 13.22 1.58 14.16 1.58C15.53 1.58 16.70 2.70 16.70 4.30C16.70 7.12 12.56 10.22 12.00 10.22Z\"/><rect x=\"2.500\" y=\"8.600\" width=\"19\" height=\"5\" rx=\"1.500\"/><path d=\"M4.100 12.600h15.800v7.200a2 2 0 0 1-2 2H6.100a2 2 0 0 1-2-2z\"/></g>","glyph":"<path d=\"M12.00 8.46C11.64 8.46 9.00 6.48 9.00 4.68C9.00 3.66 9.75 2.94 10.62 2.94C11.22 2.94 11.73 3.27 12.00 3.78C12.27 3.27 12.78 2.94 13.38 2.94C14.25 2.94 15.00 3.66 15.00 4.68C15.00 6.48 12.36 8.46 12.00 8.46Z\"/><path d=\"M10.600 9.700h2.800v3h-2.800zM10.600 14.300h2.800v6.900h-2.800z\"/><rect x=\"4.100\" y=\"13.100\" width=\"15.800\" height=\"1\"/>"},"backed":{"shape":"<path fill-rule=\"evenodd\" d=\"M3.700 4.500h11.900c.9 0 1.500.6 1.500 1.500v.900h1.100a4.500 4.500 0 0 1 0 9h-1.800c-1.100 2.400-3.400 4-6.300 4H9.200c-4.200 0-7-2.900-7-7.100V6c0-.9.600-1.500 1.500-1.500zM17.100 8.900v5h1a2.500 2.500 0 0 0 0-5z\"/>","out":"<g stroke=\"#000\" stroke-width=\"2.2\" stroke-linejoin=\"round\"><path fill-rule=\"evenodd\" d=\"M3.700 4.500h11.900c.9 0 1.500.6 1.500 1.500v.900h1.100a4.500 4.500 0 0 1 0 9h-1.800c-1.100 2.400-3.400 4-6.300 4H9.200c-4.200 0-7-2.900-7-7.100V6c0-.9.600-1.500 1.500-1.500zM17.100 8.900v5h1a2.500 2.500 0 0 0 0-5z\"/></g>","glyph":"<path d=\"M9.60 15.66C9.08 15.66 5.30 12.82 5.30 10.24C5.30 8.78 6.38 7.74 7.62 7.74C8.48 7.74 9.21 8.22 9.60 8.95C9.99 8.22 10.72 7.74 11.58 7.74C12.82 7.74 13.90 8.78 13.90 10.24C13.90 12.82 10.12 15.66 9.60 15.66Z\"/>"}};
var VS="#version 300 es\nin vec2 a;out vec2 q;void main(){q=a;gl_Position=vec4(a,0.,1.);}";
var FS=`#version 300 es
precision highp float;
precision highp int;  // a phone reads a plain int as 16 bits, and 0xRRGGBB below would lose its red
in vec2 q;out vec4 o;
uniform sampler2D M;   // r face, g face with rim, b drawing
uniform float LOD;uniform int K;uniform float PX;uniform float SPAN;uniform vec2 T;
#define PI 3.14159265
vec3 m(vec2 p){vec2 u=vec2(p.x,-p.y)/24.+.5;if(u.x<0.||u.y<0.||u.x>1.||u.y>1.)return vec3(0.);return textureLod(M,u,LOD).rgb;}
vec3 h(int c){return pow(vec3(float((c>>16)&255),float((c>>8)&255),float(c&255))/255.,vec3(2.2));}
vec3 ramp(float t,vec3 a,vec3 b,vec3 c,vec3 d){t=clamp(t,0.,1.)*3.;return t<1.?mix(a,b,smoothstep(0.,1.,t)):t<2.?mix(b,c,smoothstep(0.,1.,t-1.)):mix(c,d,smoothstep(0.,1.,t-2.));}
float gs(float x,float w){return exp(-x*x/(w*w));}
vec3 rim,face,ink;float hi; /* rim, face, drawing, light on the lower edge of the drawing */
void chrome(vec2 p){
  float y=p.y*.088+.012*p.x-.05*cos(p.x*.17+T.y*3.)-T.x*1.7+T.y*.35;
  float t=.50-.42*gs(y+.04,.20)+.46*gs(y-.36,.24)+.40*gs(y+.40,.17)-.20*smoothstep(-.55,-1.,y)-.10*smoothstep(.6,1.,y);
  t+=.30*gs(length(p-vec2(-4.8,5.4)-vec2(T.y,-T.x)*15.),4.6);
  face=ramp(t,h(0x5a6672),h(0x9aa6b3),h(0xdde5ec),vec3(1.));
  rim=vec3(.0035);
  ink=K!=2?vec3(.0045):mix(h(0xc01a10),h(0xff5a3a),smoothstep(-7.,8.,p.y+T.x*9.));hi=.8;
}
vec4 shade(vec2 p){
  vec3 a=m(p);if(a.g<.002)return vec4(0.);
  chrome(p);
  vec3 c=face;
  /* cut into the metal: light on the lower lip, shade under the upper one */
  c=mix(c,vec3(1.),hi*clamp(m(p+vec2(0.,.42)).b-a.b,0.,1.));
  ink*=1.-.45*clamp(1.-m(p+vec2(0.,.55)).b,0.,1.);
  c=mix(c,ink,a.b);
  c=mix(rim,c,a.r);
  return vec4(c,a.g);
}
void main(){
  float u=SPAN*2./PX;int n=PX<160.?4:2;vec4 s=vec4(0.);
  for(int y=0;y<n;y++)for(int x=0;x<n;x++){vec2 p=q*SPAN+(vec2(float(x),float(y))+.5-float(n)*.5)/float(n)*u;vec4 v=shade(p);s+=vec4(pow(clamp(v.rgb,0.,1.),vec3(1./2.2))*v.a,v.a);}
  o=s/float(n*n);
}`;
var GL=null,glc=null,U={},TX=[],KI={community:0,sent:1,backed:2},OVER=1.12,bad=false,ready=false,onready=[];
function init(){
  if(GL||bad)return !!GL;
  glc=document.createElement("canvas");
  GL=glc.getContext("webgl2",{alpha:true,premultipliedAlpha:true,antialias:false,preserveDrawingBuffer:true,powerPreference:"low-power"});
  if(!GL){bad=true;return false;}
  function sh(t,s){var x=GL.createShader(t);GL.shaderSource(x,s);GL.compileShader(x);if(!GL.getShaderParameter(x,GL.COMPILE_STATUS))throw new Error(GL.getShaderInfoLog(x));return x;}
  try{
    var p=GL.createProgram();GL.attachShader(p,sh(GL.VERTEX_SHADER,VS));GL.attachShader(p,sh(GL.FRAGMENT_SHADER,FS));GL.linkProgram(p);
    if(!GL.getProgramParameter(p,GL.LINK_STATUS))throw new Error(GL.getProgramInfoLog(p));
    GL.useProgram(p);var b=GL.createBuffer();GL.bindBuffer(GL.ARRAY_BUFFER,b);GL.bufferData(GL.ARRAY_BUFFER,new Float32Array([-1,-1,3,-1,-1,3]),GL.STATIC_DRAW);
    var l=GL.getAttribLocation(p,"a");GL.enableVertexAttribArray(l);GL.vertexAttribPointer(l,2,GL.FLOAT,false,0,0);
    ["LOD","M","K","PX","SPAN","T"].forEach(function(n){U[n]=GL.getUniformLocation(p,n);});
  }catch(e){console.error("marks:",e.message);GL=null;bad=true;return false;}
  load();return true;
}
/* the drawings (SVG, the same ones as the picture under the canvas) become masks */
function load(){
  var ks=["community","sent","backed"],left=9,N=512,im=[];
  ks.forEach(function(k,i){im[i]=[];["shape","out","glyph"].forEach(function(n,j){var x=new Image();x.onload=function(){im[i][j]=x;if(!--left)up();};
    x.src="data:image/svg+xml,"+encodeURIComponent("<svg xmlns='http://www.w3.org/2000/svg' width='"+N+"' height='"+N+"' viewBox='0 0 24 24'>"+ART[k][n]+"</svg>");});});
  function up(){
    ks.forEach(function(k,i){
      var d=new Uint8Array(N*N*4);
      for(var j=0;j<3;j++){var c=document.createElement("canvas");c.width=c.height=N;var x=c.getContext("2d",{willReadFrequently:true});x.drawImage(im[i][j],0,0,N,N);var s=x.getImageData(0,0,N,N).data;for(var t=0;t<N*N;t++)d[t*4+j]=s[t*4+3];}
      TX[i]=GL.createTexture();GL.bindTexture(GL.TEXTURE_2D,TX[i]);GL.texImage2D(GL.TEXTURE_2D,0,GL.RGBA8,N,N,0,GL.RGBA,GL.UNSIGNED_BYTE,d);GL.generateMipmap(GL.TEXTURE_2D);
      GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_MIN_FILTER,GL.LINEAR_MIPMAP_LINEAR);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_MAG_FILTER,GL.LINEAR);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_WRAP_S,GL.CLAMP_TO_EDGE);GL.texParameteri(GL.TEXTURE_2D,GL.TEXTURE_WRAP_T,GL.CLAMP_TO_EDGE);});
    ready=true;onready.forEach(function(f){f();});onready=[];
  }
}
function draw(cv,kind,px,tx,ty){
  if(!init()||!ready)return false;
  if(glc.width<px||glc.height<px){glc.width=Math.max(glc.width,px);glc.height=Math.max(glc.height,px);}
  GL.viewport(0,0,px,px);GL.scissor(0,0,px,px);GL.enable(GL.SCISSOR_TEST);GL.clearColor(0,0,0,0);GL.clear(GL.COLOR_BUFFER_BIT);
  GL.bindTexture(GL.TEXTURE_2D,TX[KI[kind]]);
  GL.uniform1i(U.M,0);GL.uniform1f(U.LOD,Math.max(0,Math.log2(512*OVER/px)-.9-(px<160?1:0)));GL.uniform1i(U.K,KI[kind]);GL.uniform1f(U.PX,px);GL.uniform1f(U.SPAN,12*OVER);GL.uniform2f(U.T,tx,ty);
  GL.drawArrays(GL.TRIANGLES,0,3);
  if(cv.width!==px){cv.width=cv.height=px;}
  var c=cv.getContext("2d");c.clearRect(0,0,px,px);c.drawImage(glc,0,glc.height-px,px,px,0,0,px,px);
  return true;
}

/* ---- life: every .dmk leans to the pointer, the tilt of the phone and the scroll; it spins like a coin when its card opens or when it is pressed ---- */
var motion=window.matchMedia&&matchMedia("(prefers-reduced-motion: reduce)");
var L=[],raf=0,last=0,still=motion&&motion.matches;
var P={x:0,y:0,on:false},O={x:0,y:0,bx:null,by:null,on:false},io=null;
function clamp(v,a){return v<-a?-a:v>a?a:v;}
function kick(){if(!still&&!raf)raf=requestAnimationFrame(tick);}
function paint(m,tx,ty){
  var s=m.el.offsetWidth;if(!s)return false;
  var px=Math.min(900,Math.ceil(s*OVER*Math.min(3,window.devicePixelRatio||1)));
  var f=ty%(2*Math.PI);if(f>Math.PI)f-=2*Math.PI;if(f<-Math.PI)f+=2*Math.PI;if(f>Math.PI/2)f-=Math.PI;if(f<-Math.PI/2)f+=Math.PI;
  if(!draw(m.cv,m.kind,px,tx,clamp(f,1.15)))return false;
  m.cv.style.transform="perspective("+(s*5)+"px) rotateX("+(-tx).toFixed(4)+"rad) rotateY("+ty.toFixed(4)+"rad)";
  if(!m.on){m.on=1;m.el.classList.add("live");}
  return true;
}
function tick(t){
  if(still)return;
  raf=0;var dt=Math.min(.034,(t-last)/1000||.016);last=t;var busy=false;
  for(var i=0;i<L.length;i++){var m=L[i];if(!m.vis)continue;
    var tx=0,ty=0,r=null;
    if(P.on){r=m.el.getBoundingClientRect();var dx=P.x-(r.left+r.width/2),dy=P.y-(r.top+r.height/2),R=Math.max(150,r.width*2.2),k=Math.exp(-(dx*dx+dy*dy)/(R*R*9));
      ty+=clamp(dx/R,1)*.42*k;tx-=clamp(dy/R,1)*.42*k;}
    if(O.on){ty+=O.x;tx+=O.y;}
    /* now and then a slow lean, so a light runs over it */
    var ph=(t/1000+m.seed*6.4)%6.4;if(ph<2.6){var w=Math.sin(ph/2.6*Math.PI);ty+=Math.sin(ph/2.6*2*Math.PI)*.30*w;tx-=w*w*.17;busy=true;}
    else m.wake=Math.min(m.wake||1e9,t+(6.4-ph)*1000);
    ty+=m.turn;
    m.vx+=((tx-m.x)*110-m.vx*13)*dt;m.vy+=((ty-m.y)*(Math.abs(ty-m.y)>.7?34:110)-m.vy*(Math.abs(ty-m.y)>.7?7:13))*dt;
    m.x+=m.vx*dt;m.y+=m.vy*dt;
    if(Math.abs(m.y-m.turn)<.02&&Math.abs(m.turn)>6){m.turn=0;m.y=m.y%(2*Math.PI);if(m.y>Math.PI)m.y-=2*Math.PI;if(m.y<-Math.PI)m.y+=2*Math.PI;}
    if(Math.abs(m.x-m.px)+Math.abs(m.y-m.py)>.0012||!m.on||m.dirty){if(paint(m,m.x,m.y)){m.px=m.x;m.py=m.y;m.dirty=0;}}
    if(Math.abs(m.vx)+Math.abs(m.vy)+Math.abs(tx-m.x)+Math.abs(ty-m.y)>.004)busy=true;}
  if(busy)kick();else nap();
}
var napT=0;
function nap(){clearTimeout(napT);if(still)return;var d=6400,t=performance.now();L.forEach(function(m){if(m.vis){var ph=(t/1000+m.seed*6.4)%6.4;d=Math.min(d,(6.4-ph)*1000);}});napT=setTimeout(kick,Math.max(30,d));}
function add(el){
  if(el._dm)return;el._dm=1;
  var cv=document.createElement("canvas");cv.className="dmk-c";cv.setAttribute("aria-hidden","true");el.appendChild(cv);
  var m={el:el,cv:cv,kind:el.getAttribute("data-k"),x:0,y:0,vx:0,vy:0,px:9,py:9,turn:0,seed:(L.length*.371)%1,vis:false,on:0};
  el._m=m;L.push(m);
  if(io)io.observe(el);else m.vis=true;
  if(window.ResizeObserver)new ResizeObserver(function(){m.dirty=1;if(still)paint(m,-.04,.05);else kick();}).observe(el);
}
function scan(root){[].forEach.call((root||document).querySelectorAll(".dmk"),add);}
function spin(el,n){var m=el._m;if(!m||still)return;m.turn+=(n||1)*2*Math.PI;kick();}
/* a coin landing: starts turned away and settles */
function land(el,i){var m=el._m;if(!m||still)return;m.y=-2*Math.PI+.2;m.x=.25;m.vy=0;m.turn=0;m.px=9;m.vis=true;kick();}
function start(){
  if(!init())return;
  if(!ready){onready.push(start);return;}
  if("IntersectionObserver" in window)io=new IntersectionObserver(function(es){es.forEach(function(e){var m=e.target._m;if(!m)return;m.vis=e.isIntersecting;if(m.vis){if(still)paint(m,-.04,.05);else kick();}});},{rootMargin:"40px"});
  scan();
  function applyMotion(){
    still=motion.matches;
    if(raf)cancelAnimationFrame(raf);
    clearTimeout(napT);raf=last=0;
    P.on=O.on=false;O.bx=O.by=null;
    L.forEach(function(m){
      m.x=m.y=m.vx=m.vy=m.turn=0;m.dirty=1;
      if(still&&m.vis)paint(m,-.04,.05);
    });
    if(!still)kick();
  }
  if(motion){
    if(motion.addEventListener)motion.addEventListener("change",applyMotion);
    else if(motion.addListener)motion.addListener(applyMotion);
    if(still||motion.matches)applyMotion();
  }
  addEventListener("pointermove",function(e){if(!still&&e.pointerType==="mouse"){P.x=e.clientX;P.y=e.clientY;P.on=true;kick();}},{passive:true});
  document.addEventListener("pointerleave",function(){P.on=false;kick();});
  var sy=window.scrollY;
  addEventListener("scroll",function(){var d=window.scrollY-sy;sy=window.scrollY;if(still||!matchMedia("(hover:none)").matches)return;L.forEach(function(m){if(m.vis){m.vx+=clamp(d*.035,1.6);m.vy+=clamp(d*.022,1.1);}});kick();},{passive:true});
  addEventListener("deviceorientation",function(e){
    if(still||e.gamma==null||e.beta==null)return;
    if(O.bx==null){O.bx=e.gamma;O.by=e.beta;}
    /* the way the phone is held is the rest position, and it follows slowly */
    O.bx+=(e.gamma-O.bx)*.006;O.by+=(e.beta-O.by)*.006;
    var x=clamp((e.gamma-O.bx)/26,.62),y=clamp((e.beta-O.by)/30,.46);
    if(!O.on||Math.abs(x-O.x)+Math.abs(y-O.y)>.004){O.x=x;O.y=y;O.on=true;kick();}
  },{passive:true});
  addEventListener("click",function(e){var el=e.target.closest&&e.target.closest(".dmk");if(el&&(el.closest(".mcard")||el.hasAttribute("data-spin")))spin(el,1);},true);
  document.addEventListener("visibilitychange",function(){if(!document.hidden){last=0;kick();}});
}
window.__dacMarks={scan:scan,spin:spin,land:land,list:L};
if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",start);else start();
})();
