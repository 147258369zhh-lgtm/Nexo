package io.github.mangi.nexo.ui.components

private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun escapeJsString(text: String): String = text
    .replace("\\", "\\\\").replace("`", "\\`").replace("\$", "\\\$").replace("</script", "<\\/script", ignoreCase = true)

internal fun buildRichPreviewHtml(
    kind: ChatRichBlockKind,
    code: String,
    dark: Boolean,
    primaryHex: String,
    onSurfaceHex: String,
    bgHex: String,
    language: String? = null,
): String = when (kind) {
    ChatRichBlockKind.HTML -> code
    ChatRichBlockKind.SVG -> """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;padding:8px;background:$bgHex;color:$onSurfaceHex;display:flex;align-items:center;justify-content:center;min-height:100vh;box-sizing:border-box}svg{max-width:100%;height:auto}</style></head><body>$code</body></html>"""
    ChatRichBlockKind.CHART -> buildOfflineChartHtml(code, dark, primaryHex, onSurfaceHex, bgHex)
    ChatRichBlockKind.MERMAID -> buildOfflineMermaidHtml(code, dark, primaryHex, onSurfaceHex, bgHex)
    ChatRichBlockKind.THREE_D -> buildOfflineThreeDHtml(code, language, dark, primaryHex, onSurfaceHex, bgHex)
}

/**
 * Self-contained offline SVG Chart renderer supporting bar, horizontalBar, stacked bar,
 * line, area, pie, doughnut, radar, and scatter specs (Chart.js, ECharts, and simplified JSON).
 */
private fun buildOfflineChartHtml(code: String, dark: Boolean, primaryHex: String, ink: String, bg: String): String {
    val grid = if (dark) "rgba(255,255,255,0.12)" else "rgba(0,0,0,0.09)"
    val muted = if (dark) "#9AA4B2" else "#64748B"
    return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;padding:10px;background:$bg;color:$ink;font-family:system-ui,-apple-system,sans-serif;box-sizing:border-box}
#wrap{width:100%;display:flex;flex-direction:column;align-items:center}svg{width:100%;height:auto;max-height:300px}
.legend{display:flex;flex-wrap:wrap;gap:8px 14px;justify-content:center;margin-top:6px;font-size:11px;color:$muted}
.lg{display:flex;align-items:center;gap:5px}.dot{width:8px;height:8px;border-radius:2px;display:inline-block}
.err{font-size:12px;color:$muted;white-space:pre-wrap;font-family:monospace;padding:8px}</style></head><body><div id="wrap"></div><script>
const raw=`${escapeJsString(code)}`;const P=['$primaryHex','#10B981','#F59E0B','#EF4444','#8B5CF6','#06B6D4','#EC4899','#84CC16'];
const wrap=document.getElementById('wrap');
function esc(s){return String(s??'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));}
function parseLenient(txt){
  const cleaned=txt.replace(/\/\*[\s\S]*?\*\//g,'').replace(/(^|[^:])\/\/.*$/gm,'$1').replace(/,\s*([}\]])/g,'$1').trim();
  return JSON.parse(cleaned);
}
function fmtNum(v){return Math.abs(v)>=1e6?(v/1e6).toFixed(1)+'M':Math.abs(v)>=1e3?(v/1e3).toFixed(1)+'k':String(Math.round(v*10)/10);}
try{
const spec=parseLenient(raw);
const title=typeof spec.title==='string'?spec.title:(spec.title&&spec.title.text)||'';
const xAxisObj=Array.isArray(spec.xAxis)?spec.xAxis[0]:spec.xAxis;
const yAxisObj=Array.isArray(spec.yAxis)?spec.yAxis[0]:spec.yAxis;
const isHoriz=(spec.type||'').toLowerCase()==='horizontalbar'||(yAxisObj&&Array.isArray(yAxisObj.data)&&!(xAxisObj&&Array.isArray(xAxisObj.data)));
const labels=(isHoriz?(yAxisObj&&yAxisObj.data):(xAxisObj&&xAxisObj.data))||(spec.data&&spec.data.labels)||(spec.radar&&spec.radar.indicator&&spec.radar.indicator.map(x=>x.name||x))||spec.labels||[];
let series=[];
if(Array.isArray(spec.series)) series=spec.series.map((s,i)=>({name:s.name||('S'+(i+1)),type:(s.type||spec.type||'bar').toLowerCase(),area:!!s.areaStyle||s.type==='area',stack:!!s.stack,data:s.data||[]}));
else if(spec.data&&Array.isArray(spec.data.datasets)) series=spec.data.datasets.map((d,i)=>({name:d.label||('S'+(i+1)),type:(d.type||spec.type||'bar').toLowerCase(),area:!!d.fill||spec.type==='area',stack:!!d.stack,data:d.data||[]}));
else if(Array.isArray(spec.values)) series=[{name:'',type:(spec.type||'bar').toLowerCase(),area:spec.type==='area',stack:false,data:spec.values}];
const firstType=(series[0]&&series[0].type)||'bar';
if(!series.length) throw new Error('empty');
const W=540,H=244;let out='<svg viewBox="0 0 '+W+' '+H+'">';
if(title) out+='<text x="'+(W/2)+'" y="18" text-anchor="middle" fill="$ink" font-size="13" font-weight="600">'+esc(title)+'</text>';
if(firstType==='pie'||firstType==='doughnut'||firstType==='donut'){
  const items=series[0].data.map((d,i)=>typeof d==='object'?{name:d.name||labels[i]||('#'+(i+1)),val:+d.value||0}:{name:labels[i]||('#'+(i+1)),val:+d||0}).filter(x=>x.val>0);
  const sum=items.reduce((a,b)=>a+b.val,0)||1;let ang=-Math.PI/2;const cx=150,cy=130,r=80;
  items.forEach((it,i)=>{const a=it.val/sum*Math.PI*2;const x1=cx+r*Math.cos(ang),y1=cy+r*Math.sin(ang);ang+=a;const x2=cx+r*Math.cos(ang),y2=cy+r*Math.sin(ang);
  out+='<path d="M'+cx+','+cy+' L'+x1.toFixed(1)+','+y1.toFixed(1)+' A'+r+','+r+' 0 '+(a>Math.PI?1:0)+',1 '+x2.toFixed(1)+','+y2.toFixed(1)+' Z" fill="'+P[i%P.length]+'" stroke="$bg" stroke-width="1.2"/>';
  const ly=46+i*21;if(ly<H-8) out+='<rect x="262" y="'+(ly-9)+'" width="10" height="10" rx="2.5" fill="'+P[i%P.length]+'"/><text x="278" y="'+ly+'" fill="$ink" font-size="11">'+esc(it.name.slice(0,18))+' ('+Math.round(it.val/sum*100)+'%)</text>';});
  if(firstType!=='pie') out+='<circle cx="'+cx+'" cy="'+cy+'" r="42" fill="$bg"/>';
}else if(firstType==='radar'){
  const axes=labels.length?labels:(series[0].data||[]).map((_,i)=>'#'+(i+1));
  const m=Math.max(3,axes.length),cx=W/2,cy=132,R=78;
  const flat=series.flatMap(s=>s.data.flatMap(d=>typeof d==='object'&&Array.isArray(d.value)?d.value:[+d||0]));
  const maxV=Math.max(1,...flat)*1.1;
  for(let lv=1;lv<=4;lv++){const rr=R*lv/4;let pts=[];for(let i=0;i<m;i++){const a=-Math.PI/2+i*Math.PI*2/m;pts.push((cx+rr*Math.cos(a)).toFixed(1)+','+(cy+rr*Math.sin(a)).toFixed(1));}
    out+='<polygon points="'+pts.join(' ')+'" fill="none" stroke="$grid"/>';}
  for(let i=0;i<m;i++){const a=-Math.PI/2+i*Math.PI*2/m;const x=cx+R*Math.cos(a),y=cy+R*Math.sin(a);
    out+='<line x1="'+cx+'" y1="'+cy+'" x2="'+x.toFixed(1)+'" y2="'+y.toFixed(1)+'" stroke="$grid"/>';
    out+='<text x="'+(cx+(R+16)*Math.cos(a)).toFixed(1)+'" y="'+(cy+(R+14)*Math.sin(a)+4).toFixed(1)+'" text-anchor="middle" fill="$muted" font-size="10">'+esc(String(axes[i]||'').slice(0,10))+'</text>';}
  series.forEach((s,si)=>{const arr=typeof s.data[0]==='object'&&Array.isArray(s.data[0].value)?s.data[0].value:s.data;
    const pts=[];for(let i=0;i<m;i++){const v=(+arr[i]||0)/maxV*R;const a=-Math.PI/2+i*Math.PI*2/m;pts.push((cx+v*Math.cos(a)).toFixed(1)+','+(cy+v*Math.sin(a)).toFixed(1));}
    out+='<polygon points="'+pts.join(' ')+'" fill="'+P[si%P.length]+'" fill-opacity="0.22" stroke="'+P[si%P.length]+'" stroke-width="2"/>';});
}else if(firstType==='scatter'){
  const pts=series.flatMap(s=>s.data.map(d=>Array.isArray(d)?{x:+d[0]||0,y:+d[1]||0}:{x:+d.x||0,y:+d.y||0}));
  const xs=pts.map(p=>p.x),ys=pts.map(p=>p.y);
  const minX=Math.min(0,...xs),maxX=Math.max(1,...xs)*1.08,minY=Math.min(0,...ys),maxY=Math.max(1,...ys)*1.1;
  const L=48,R=W-20,T=title?34:18,B=H-30,pw=R-L,ph=B-T;
  for(let i=0;i<=4;i++){const y=T+ph*i/4,v=maxY-(maxY-minY)*i/4;out+='<line x1="'+L+'" y1="'+y+'" x2="'+R+'" y2="'+y+'" stroke="$grid"/><text x="'+(L-6)+'" y="'+(y+4)+'" text-anchor="end" fill="$muted" font-size="10">'+fmtNum(v)+'</text>';}
  series.forEach((s,si)=>{s.data.forEach(d=>{const px=Array.isArray(d)?+d[0]||0:+d.x||0,py=Array.isArray(d)?+d[1]||0:+d.y||0;
    const x=L+pw*(px-minX)/((maxX-minX)||1),y=T+ph*(maxY-py)/((maxY-minY)||1);
    out+='<circle cx="'+x.toFixed(1)+'" cy="'+y.toFixed(1)+'" r="4.2" fill="'+P[si%P.length]+'" fill-opacity="0.82"/>';});});
}else if(isHoriz){
  const vals=series.flatMap(s=>s.data.map(v=>typeof v==='object'?(+v.value||0):(+v||0)));
  const maxV=Math.max(1,...vals)*1.12,L=92,R=W-24,T=title?34:16,B=H-22,pw=R-L,ph=B-T;
  const n=Math.max(labels.length,...series.map(s=>s.data.length),1),rh=ph/n,bh=Math.max(6,Math.min(22,(rh*0.72)/series.length));
  for(let i=0;i<n;i++){const lb=labels[i]!=null?labels[i]:(i+1);const yc=T+i*rh+rh/2;
    out+='<text x="'+(L-8)+'" y="'+(yc+4)+'" text-anchor="end" fill="$muted" font-size="10.5">'+esc(String(lb).slice(0,14))+'</text>';
    series.forEach((s,si)=>{const d=s.data[i];const v=typeof d==='object'?(+d.value||0):(+d||0);const bw=Math.max(2,pw*v/maxV);const y=T+i*rh+(rh-bh*series.length)/2+si*bh;
      out+='<rect x="'+L+'" y="'+y.toFixed(1)+'" width="'+bw.toFixed(1)+'" height="'+(bh-1.5).toFixed(1)+'" rx="3" fill="'+P[si%P.length]+'"/>';});}
}else{
  const stacked=series.length>1&&series.some(s=>s.stack);
  const n=Math.max(labels.length,...series.map(s=>s.data.length),1);
  const totals=stacked?Array.from({length:n},(_,i)=>series.reduce((a,s)=>a+(typeof s.data[i]==='object'?(+s.data[i].value||0):(+s.data[i]||0)),0)):series.flatMap(s=>s.data.map(v=>typeof v==='object'?(+v.value||0):(+v||0)));
  const maxV=Math.max(1,...totals)*1.14,minV=Math.min(0,...totals),span=maxV-minV||1;
  const L=48,R=W-18,T=title?34:18,B=H-32,pw=R-L,ph=B-T;
  for(let i=0;i<=4;i++){const y=T+ph*i/4,v=maxV-span*i/4;out+='<line x1="'+L+'" y1="'+y+'" x2="'+R+'" y2="'+y+'" stroke="$grid"/><text x="'+(L-6)+'" y="'+(y+4)+'" text-anchor="end" fill="$muted" font-size="10">'+fmtNum(v)+'</text>';}
  if(firstType==='line'||firstType==='area'){
    series.forEach((s,si)=>{const pts=s.data.map((d,i)=>{const v=typeof d==='object'?(+d.value||0):(+d||0);const x=L+(n>1?pw*i/(n-1):pw/2);const y=T+ph*(maxV-v)/span;return [x,y];});
      if(s.area&&pts.length>1){const poly=pts.map(p=>p[0].toFixed(1)+','+p[1].toFixed(1)).join(' ')+' '+pts[pts.length-1][0].toFixed(1)+','+B+' '+pts[0][0].toFixed(1)+','+B;
        out+='<polygon points="'+poly+'" fill="'+P[si%P.length]+'" fill-opacity="0.18"/>';}
      out+='<polyline fill="none" stroke="'+P[si%P.length]+'" stroke-width="2.4" stroke-linejoin="round" stroke-linecap="round" points="'+pts.map(p=>p[0].toFixed(1)+','+p[1].toFixed(1)).join(' ')+'"/>';
      pts.forEach(p=>{out+='<circle cx="'+p[0].toFixed(1)+'" cy="'+p[1].toFixed(1)+'" r="3.2" fill="'+P[si%P.length]+'"/>';});});
  }else if(stacked){
    const gw=pw/n,bw=Math.max(8,Math.min(38,gw*0.62));const acc=new Array(n).fill(0);
    series.forEach((s,si)=>{s.data.forEach((d,i)=>{const v=typeof d==='object'?(+d.value||0):(+d||0);const x=L+i*gw+(gw-bw)/2;
      const y0=T+ph*(maxV-acc[i])/span,y1=T+ph*(maxV-(acc[i]+v))/span;acc[i]+=v;
      out+='<rect x="'+x.toFixed(1)+'" y="'+Math.min(y0,y1).toFixed(1)+'" width="'+bw.toFixed(1)+'" height="'+Math.max(1.5,Math.abs(y1-y0)).toFixed(1)+'" rx="2" fill="'+P[si%P.length]+'"/>';});});
  }else{
    const gw=pw/n,bw=Math.max(6,Math.min(34,(gw*0.72)/series.length));
    series.forEach((s,si)=>{s.data.forEach((d,i)=>{const v=typeof d==='object'?(+d.value||0):(+d||0);const x=L+i*gw+(gw-bw*series.length)/2+si*bw;const y0=T+ph*(maxV-0)/span,y1=T+ph*(maxV-v)/span;
      out+='<rect x="'+x.toFixed(1)+'" y="'+Math.min(y0,y1).toFixed(1)+'" width="'+(bw-1.5).toFixed(1)+'" height="'+Math.max(2,Math.abs(y1-y0)).toFixed(1)+'" rx="3" fill="'+P[si%P.length]+'"/>';});});
  }
  for(let i=0;i<n;i++){const lb=labels[i]!=null?labels[i]:(i+1);const x=(firstType==='line'||firstType==='area')?(L+(n>1?pw*i/(n-1):pw/2)):(L+i*(pw/n)+pw/n/2);
    if(n<=10||i%Math.ceil(n/8)===0) out+='<text x="'+x.toFixed(1)+'" y="'+(B+16)+'" text-anchor="middle" fill="$muted" font-size="10">'+esc(String(lb).slice(0,10))+'</text>';}
}
out+='</svg>';
if(series.length>1&&firstType!=='pie'&&firstType!=='doughnut'&&firstType!=='donut'){
  out+='<div class="legend">'+series.map((s,i)=>'<span class="lg"><i class="dot" style="background:'+P[i%P.length]+'"></i>'+esc(s.name)+'</span>').join('')+'</div>';
}
wrap.innerHTML=out;
}catch(e){wrap.innerHTML='<div class="err">图表数据暂不支持渲染，可点击右上角「源码」查看完整配置。\n\n'+esc(raw.slice(0,400))+'</div>';}
</script></body></html>"""
}

internal const val MERMAID_ORIGIN = "https://nexo-mermaid.invalid"
internal const val MERMAID_DOCUMENT_URL = "$MERMAID_ORIGIN/index.html"
internal const val MERMAID_LIBRARY = "mermaid/mermaid-11.17.2.min.js"
internal const val MERMAID_BOOTSTRAP = "mermaid/render.js"

internal fun isMermaidDocumentUrl(url: String): Boolean =
    url.substringBefore('?').substringBefore('#') == MERMAID_DOCUMENT_URL

internal fun mermaidAsset(url: String): String? = when (url.substringBefore('?').substringBefore('#')) {
    "$MERMAID_ORIGIN/$MERMAID_LIBRARY" -> MERMAID_LIBRARY
    "$MERMAID_ORIGIN/$MERMAID_BOOTSTRAP" -> MERMAID_BOOTSTRAP
    else -> null
}

private fun buildOfflineMermaidHtml(code: String, dark: Boolean, primaryHex: String, ink: String, bg: String): String {
    val theme = if (dark) "dark" else "default"
    return """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none'">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;padding:0;background:$bg;color:$ink;font:14px system-ui,-apple-system,sans-serif}main{box-sizing:border-box;padding:12px;width:100%;min-height:100vh;display:flex;flex-direction:column;justify-content:center}main svg{display:block;max-width:100%;height:auto;margin:auto}pre{margin:0;font:12px/1.55 monospace;white-space:pre-wrap;overflow-wrap:anywhere}</style>
</head><body data-theme="$theme" data-accent="$primaryHex"><pre hidden id="source">${escapeHtml(code)}</pre><main id="diagram"></main>
<script src="/$MERMAID_LIBRARY"></script><script src="/$MERMAID_BOOTSTRAP"></script></body></html>"""
}

private fun buildOfflineThreeDHtml(
    code: String,
    language: String?,
    dark: Boolean,
    primaryHex: String,
    ink: String,
    bg: String,
): String {
    val trimmed = code.trimStart()
    val head = trimmed.take(256).lowercase()
    if (head.startsWith("<!doctype html") || head.startsWith("<html")) {
        return code
    }
    val lang = language?.trim()?.lowercase()?.substringBefore(' ').orEmpty()
    if (lang in setOf("glsl", "frag", "shader")) {
        return buildOfflineGlslShaderHtml(code, bg, ink)
    }
    val canvasBg = if (dark) "#0E1117" else "#F4F6FA"
    val usesModule = Regex("""^\s*import\s+""", setOf(RegexOption.MULTILINE)).containsMatchIn(code)
    val safeCode = code.replace("</script", "<\\/script", ignoreCase = true)
    return if (usesModule) {
        """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>html,body,#app{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:$canvasBg;color:$ink;font-family:system-ui,-apple-system,sans-serif;touch-action:none}canvas{display:block;width:100%;height:100%}#err{display:none;position:fixed;inset:10px;background:rgba(15,23,42,.92);color:#fca5a5;padding:12px;border-radius:10px;font:12px/1.5 monospace;white-space:pre-wrap;overflow:auto;z-index:99}</style>
<script type="importmap">{"imports":{"three":"${OfflineWebLibInterceptor.LOCAL_ORIGIN}/three.module.min.js","three/addons/controls/OrbitControls.js":"${OfflineWebLibInterceptor.LOCAL_ORIGIN}/OrbitControls.module.js","three/examples/jsm/controls/OrbitControls.js":"${OfflineWebLibInterceptor.LOCAL_ORIGIN}/OrbitControls.module.js"}}</script>
</head><body><div id="app"></div><pre id="err"></pre>
<script>window.addEventListener('error',e=>{const el=document.getElementById('err');el.style.display='block';el.textContent='WebGL/Three.js 运行异常:\n'+(e.message||e.error);});window.addEventListener('unhandledrejection',e=>{const el=document.getElementById('err');el.style.display='block';el.textContent='WebGL/Three.js 异步异常:\n'+(e.reason&&e.reason.message||e.reason);});</script>
<script type="module">$safeCode</script></body></html>"""
    } else {
        """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>html,body,#app{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:$canvasBg;color:$ink;font-family:system-ui,-apple-system,sans-serif;touch-action:none}canvas{display:block;width:100%;height:100%}#err{display:none;position:fixed;inset:10px;background:rgba(15,23,42,.92);color:#fca5a5;padding:12px;border-radius:10px;font:12px/1.5 monospace;white-space:pre-wrap;overflow:auto;z-index:99}</style>
<script src="${OfflineWebLibInterceptor.LOCAL_ORIGIN}/three.min.js"></script>
<script src="${OfflineWebLibInterceptor.LOCAL_ORIGIN}/OrbitControls.js"></script>
</head><body><div id="app"></div><pre id="err"></pre>
<script>
const container = document.getElementById('app');
const NEXO_THEME = { dark: $dark, primary: '$primaryHex', bg: '$canvasBg', ink: '$ink' };
window.addEventListener('error',e=>{const el=document.getElementById('err');el.style.display='block';el.textContent='WebGL/Three.js 运行异常:\n'+(e.message||e.error);});
try {
$safeCode
} catch (err) {
  const el=document.getElementById('err');el.style.display='block';el.textContent='Three.js 执行异常:\n'+(err&&err.stack||err);
}
</script></body></html>"""
    }
}

private fun buildOfflineGlslShaderHtml(code: String, bg: String, ink: String): String {
    val isShadertoy = code.contains("mainImage")
    val fragmentSrc = if (isShadertoy) {
        """precision highp float;
uniform vec2 iResolution;
uniform float iTime;
uniform vec4 iMouse;
uniform vec2 u_resolution;
uniform float u_time;
uniform vec2 u_mouse;
$code
void main() { mainImage(gl_FragColor, gl_FragCoord.xy); }"""
    } else {
        val hasPrecision = code.contains("precision ")
        (if (hasPrecision) "" else "precision highp float;\n") +
            (if (code.contains("u_resolution")) "" else "uniform vec2 u_resolution;\n") +
            (if (code.contains("u_time")) "" else "uniform float u_time;\n") +
            (if (code.contains("u_mouse")) "" else "uniform vec2 u_mouse;\n") +
            code
    }
    return """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>html,body,canvas{margin:0;padding:0;width:100%;height:100%;display:block;overflow:hidden;background:$bg;color:$ink;touch-action:none}#err{display:none;position:fixed;inset:10px;background:rgba(15,23,42,.92);color:#fca5a5;padding:12px;border-radius:10px;font:12px/1.5 monospace;white-space:pre-wrap;overflow:auto}</style>
</head><body><canvas id="c"></canvas><pre id="err"></pre><script>
const canvas=document.getElementById('c');
const errEl=document.getElementById('err');
const gl=canvas.getContext('webgl',{preserveDrawingBuffer:true})||canvas.getContext('experimental-webgl');
function showErr(m){errEl.style.display='block';errEl.textContent=m;}
if(!gl){showErr('当前设备 WebView 未开启 WebGL 上下文');}else{
const vs='attribute vec2 p;void main(){gl_Position=vec4(p,0.0,1.0);}';
const fs=`${escapeJsString(fragmentSrc)}`;
function compile(type,src){const s=gl.createShader(type);gl.shaderSource(s,src);gl.compileShader(s);if(!gl.getShaderParameter(s,gl.COMPILE_STATUS)){throw new Error(gl.getShaderInfoLog(s)||'Shader compile error');}return s;}
try{
const prog=gl.createProgram();gl.attachShader(prog,compile(gl.VERTEX_SHADER,vs));gl.attachShader(prog,compile(gl.FRAGMENT_SHADER,fs));gl.linkProgram(prog);
if(!gl.getProgramParameter(prog,gl.LINK_STATUS))throw new Error(gl.getProgramInfoLog(prog)||'Program link error');
gl.useProgram(prog);
const buf=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,buf);gl.bufferData(gl.ARRAY_BUFFER,new Float32Array([-1,-1,1,-1,-1,1,-1,1,1,-1,1,1]),gl.STATIC_DRAW);
const loc=gl.getAttribLocation(prog,'p');gl.enableVertexAttribArray(loc);gl.vertexAttribPointer(loc,2,gl.FLOAT,false,0,0);
const uRes=gl.getUniformLocation(prog,'u_resolution')||gl.getUniformLocation(prog,'iResolution');
const uTime=gl.getUniformLocation(prog,'u_time')||gl.getUniformLocation(prog,'iTime');
const uMouse=gl.getUniformLocation(prog,'u_mouse');
const iMouse=gl.getUniformLocation(prog,'iMouse');
let mx=0,my=0;
canvas.addEventListener('pointermove',e=>{const r=canvas.getBoundingClientRect();mx=(e.clientX-r.left)*devicePixelRatio;my=(r.height-(e.clientY-r.top))*devicePixelRatio;});
function resize(){const dpr=Math.min(devicePixelRatio||1,2);const w=Math.max(1,Math.floor(innerWidth*dpr)),h=Math.max(1,Math.floor(innerHeight*dpr));if(canvas.width!==w||canvas.height!==h){canvas.width=w;canvas.height=h;gl.viewport(0,0,w,h);}}
resize();window.addEventListener('resize',resize);
const t0=performance.now();
function loop(now){resize();const t=(now-t0)*0.001;if(uRes)gl.uniform2f(uRes,canvas.width,canvas.height);if(uTime)gl.uniform1f(uTime,t);if(uMouse)gl.uniform2f(uMouse,mx,my);if(iMouse)gl.uniform4f(iMouse,mx,my,0,0);gl.drawArrays(gl.TRIANGLES,0,6);requestAnimationFrame(loop);}
requestAnimationFrame(loop);
}catch(e){showErr('GLSL 编译失败:\n'+e.message);}
}
</script></body></html>"""
}
