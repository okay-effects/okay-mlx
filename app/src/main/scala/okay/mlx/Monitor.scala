package okay.mlx

/** THE PHONE'S VIEW of the gateway: one self-contained page (no build, no library) served at `/admin/monitor`. Live
 * charts (CPU, GPU, memory, swap, the LLM's tokens a second and its running requests) from `/admin/history` — the
 * gateway's own `Sampler`, three seconds a point — and a table of the same numbers (now, min, average, max over the
 * window), beside what runs now from `/admin/status`; Cancel and Unload post to the admin routes. The next step: the
 * page as an okay-ui program, reached through okay-remote's relay. */
object Monitor:
  val page: String =
    """<!doctype html><html lang="en"><head><meta charset="utf-8"><title>okay-mlx</title>
      |<meta name="viewport" content="width=device-width,initial-scale=1">
      |<style>
      |body{font:14px -apple-system,system-ui,sans-serif;margin:0;background:#101114;color:#e8e8ea}
      |main{max-width:720px;margin:0 auto;padding:10px}
      |h1{font-size:17px;margin:4px 0 10px;display:flex;justify-content:space-between;align-items:center}
      |section{background:#1b1c21;border-radius:12px;padding:10px 12px;margin:0 0 10px}
      |h2{font-size:11px;letter-spacing:.06em;text-transform:uppercase;color:#8b8d98;margin:0 0 6px}
      |.row{display:flex;justify-content:space-between;gap:8px;padding:2px 0}.k{color:#8b8d98}
      |.bar{height:6px;background:#2c2e36;border-radius:3px;margin:3px 0 6px}.bar i{display:block;height:6px;
      |background:#4c8dff;border-radius:3px}.ok{color:#5ad17a}.warn{color:#f2b84b}.bad{color:#ff6b6b}
      |button,select{font:inherit;background:#2c2e36;color:#e8e8ea;border:0;border-radius:8px;padding:7px 12px;
      |margin-right:6px}
      |canvas{width:100%;height:110px;display:block}.lg{font-size:12px;margin-bottom:4px}
      |.lg b{display:inline-block;width:10px;height:10px;border-radius:2px;margin:0 4px 0 8px;vertical-align:-1px}
      |table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
      |td,th{padding:3px 4px;text-align:right;border-bottom:1px solid #2c2e36}th{color:#8b8d98;font-weight:400}
      |td:first-child,th:first-child{text-align:left}
      |footer{color:#8b8d98;font-size:12px;text-align:center;padding:8px 0 24px}a{color:#8b8d98}
      |</style></head><body><main>
      |<h1><span>okay-mlx <span id="age" class="k"></span></span><select id="win"><option value="100">5 min</option>
      |<option value="300" selected>15 min</option><option value="1200">1 hour</option></select></h1>
      |<section><h2>Model and requests</h2><div id="model"></div><div id="running"></div>
      |<button id="cancel">Cancel all</button><button id="unload">Unload</button></section>
      |<section><h2>CPU and GPU, %</h2><div class="lg" id="l1"></div><canvas id="c1"></canvas></section>
      |<section><h2>Memory, GB</h2><div class="lg" id="l2"></div><canvas id="c2"></canvas></section>
      |<section><h2>Swap, GB, and page-outs a second</h2><div class="lg" id="l3"></div><canvas id="c3"></canvas></section>
      |<section><h2>LLM: tokens a second, requests</h2><div class="lg" id="l4"></div><canvas id="c4"></canvas></section>
      |<section><h2>LLM: prompt tokens read a second</h2><div class="lg" id="l5"></div><canvas id="c5"></canvas></section>
      |<section><h2>Numbers</h2><table id="tab"></table></section>
      |<section><h2>Prefix cache and recent</h2><div id="cache"></div><div id="recent"></div></section>
      |<footer>Built on <a href="https://okay-effects.github.io/">okay-effects</a> · Need more?
      |<a href="https://okay-effects.github.io/#author">okay-effects.github.io/#author</a></footer></main>
      |<script>
      |const $=id=>document.getElementById(id),gb=b=>(b/1e9).toFixed(1)+' GB',mb=b=>(b/1e6).toFixed(0)+' MB';
      |const row=(k,v,c)=>{const d=document.createElement('div');d.className='row';
      |const a=document.createElement('span');a.className='k';a.textContent=k;const b=document.createElement('span');
      |b.textContent=v;if(c)b.className=c;d.append(a,b);return d};
      |const fill=(el,rows)=>el.replaceChildren(...rows);
      |let H=[],last=0;
      |const used=s=>(s.mem_active_gb||0)+(s.mem_wired_gb||0)+(s.mem_compressed_gb||0);
      |const S=[{k:'cpu',c:'#4c8dff',f:s=>(s.cpu_user||0)+(s.cpu_sys||0),u:'%'},
      |{k:'gpu',c:'#e86bd0',f:s=>s.gpu_pct||0,u:'%'},
      |{k:'mem used',c:'#f2b84b',f:used,u:' GB',d:1},{k:'wired',c:'#ff8a5b',f:s=>s.mem_wired_gb||0,u:' GB',d:1},
      |{k:'free',c:'#5ad17a',f:s=>s.mem_free_gb||0,u:' GB',d:1},{k:'MLX',c:'#4c8dff',f:s=>s.mlx_active_gb||0,u:' GB',d:1},
      |{k:'swap used',c:'#ff6b6b',f:s=>s.swap_used_gb||0,u:' GB',d:2},
      |{k:'page-outs/s',c:'#b98cff',f:s=>s.pageouts_s||0,u:'',d:0},
      |{k:'decode tok/s',c:'#5ad17a',f:s=>s.llm_decode_tps||0,u:'',d:1},
      |{k:'running',c:'#4c8dff',f:s=>s.llm_running||0,u:'',d:0},{k:'waiting',c:'#f2b84b',f:s=>s.llm_waiting||0,u:'',d:0},
      |{k:'read tok/s',c:'#5ad17a',f:s=>s.llm_prefill_tps||0,u:'',d:0},
      |{k:'prefill %',c:'#b98cff',f:s=>s.llm_prefill_pct||0,u:'%',d:0},
      |{k:'pressure',c:'#ff6b6b',f:s=>s.pressure||0,u:'',d:0},{k:'load',c:'#8b8d98',f:s=>s.load1||0,u:'',d:2}];
      |const by=Object.fromEntries(S.map(x=>[x.k,x]));
      |function chart(cv,lg,keys,win,max){const ss=keys.map(k=>by[k]);const W=cv.clientWidth,Ht=cv.clientHeight,r=devicePixelRatio||1;
      |cv.width=W*r;cv.height=Ht*r;const g=cv.getContext('2d');g.scale(r,r);const pts=H.slice(-win);
      |lg.replaceChildren(...ss.map(x=>{const e=document.createElement('span');const b=document.createElement('b');
      |b.style.background=x.c;e.append(b,x.k);return e}));
      |if(pts.length<2)return;let m=max||0;if(!max)pts.forEach(p=>ss.forEach(x=>m=Math.max(m,x.f(p))));m=m*1.1||1;
      |g.strokeStyle='#2c2e36';g.fillStyle='#8b8d98';g.font='10px sans-serif';g.lineWidth=1;
      |for(let i=0;i<=2;i++){const y=Ht-4-(Ht-12)*i/2;g.beginPath();g.moveTo(0,y);g.lineTo(W,y);g.stroke();
      |g.fillText((m*i/2).toFixed(m<10?1:0),2,y-2)}
      |ss.forEach(x=>{g.strokeStyle=x.c;g.lineWidth=1.5;g.beginPath();pts.forEach((p,i)=>{
      |const px=W*i/(pts.length-1),py=Ht-4-(Ht-12)*x.f(p)/m;i?g.lineTo(px,py):g.moveTo(px,py)});g.stroke()})}
      |function table(win){const pts=H.slice(-win);if(!pts.length)return;const t=$('tab');
      |const head='<tr><th></th><th>now</th><th>min</th><th>avg</th><th>max</th></tr>';
      |const rows=S.map(x=>{const v=pts.map(x.f),n=v[v.length-1],f=a=>a.toFixed(x.d===undefined?1:x.d)+x.u;
      |return [x.k,f(n),f(Math.min(...v)),f(v.reduce((a,b)=>a+b,0)/v.length),f(Math.max(...v))]});
      |t.replaceChildren();const tr=(c,tag)=>{const e=document.createElement('tr');
      |c.forEach(z=>{const d=document.createElement(tag);d.textContent=z;e.append(d)});t.append(e)};
      |tr(['','now','min','avg','max'],'th');rows.forEach(c=>tr(c,'td'))}
      |function draw(){const w=+$('win').value;
      |chart($('c1'),$('l1'),['cpu','gpu'],w,100);chart($('c2'),$('l2'),['mem used','wired','free','MLX'],w);
      |chart($('c3'),$('l3'),['swap used','page-outs/s'],w);chart($('c4'),$('l4'),['decode tok/s','running','waiting'],w);
      |chart($('c5'),$('l5'),['read tok/s'],w);
      |table(w)}
      |async function history(){const r=await fetch('/admin/history?since='+last);const j=await r.json();
      |if(j.samples.length){H=H.concat(j.samples);last=j.samples[j.samples.length-1].at;if(H.length>1300)H=H.slice(-1200)}draw()}
      |async function status(){const r=await fetch('/admin/status');const s=await r.json();
      |const l=s.loaded;fill($('model'),l?[row('model',l.model.split('/').pop()),row('size',gb(l.bytes)),
      |row('hot experts',l.mixture?(l.expert_slots||'all'):'-')]:[row('model','nothing loaded')]);
      |const run=(s.generations||[]).map(x=>{const w=document.createElement('div');
      |const p=x.prefill_total>0&&x.prefill_done<x.prefill_total;const pct=p?100*x.prefill_done/x.prefill_total:100;
      |w.append(row(x.client,(p?'prefill '+x.prefill_done+'/'+x.prefill_total:x.tokens+' tok · '+x.per_second+'/s')
      |+' · '+Math.round(x.millis/1000)+' s'));const b=document.createElement('div');b.className='bar';
      |const i=document.createElement('i');i.style.width=pct+'%';b.append(i);w.append(b);return w});
      |fill($('running'),run.length?run:[row('requests','idle')]);
      |if(s.waiting)$('running').append(row('waiting',s.waiting,'warn'));
      |const c=s.prefix_cache;fill($('cache'),c?[row('prefix cache memory',c.memory_entries+' · '+mb(c.memory_bytes)),
      |row('prefix cache disk',c.disk_entries+' · '+mb(c.disk_bytes))]:[]);
      |fill($('recent'),(s.recent||[]).slice(0,6).map(d=>row(new Date(d.at).toLocaleTimeString()+' '+d.client,
      |d.prompt_tokens+' in ('+d.cached_tokens+' cached) · '+(d.tokens<8
      |?d.tokens+' out in '+((d.decode_ms||0)/1000).toFixed(1)+' s'
      |:d.tokens+' out · '+d.decode_per_second+'/s'))))}
      |async function tick(){try{await Promise.all([history(),status()]);$('age').textContent='';$('age').className='k'}
      |catch(e){$('age').textContent='no answer';$('age').className='bad'}}
      |const post=(p,b)=>fetch(p,{method:'POST',body:JSON.stringify(b||{})}).then(r=>{if(!r.ok)alert('Read-only here: Cancel and Unload work on the machine itself');tick()});
      |$('cancel').onclick=()=>confirm('Cancel all running generations?')&&post('/admin/cancel');
      |$('unload').onclick=()=>confirm('Unload the model?')&&post('/admin/unload',{force:false});
      |$('win').onchange=draw;addEventListener('resize',draw);tick();setInterval(tick,3000);
      |</script></body></html>""".stripMargin
