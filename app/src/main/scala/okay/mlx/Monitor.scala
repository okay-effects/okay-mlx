package okay.mlx

/** THE PHONE'S VIEW of the gateway: one self-contained page (no build, no library) served at `/admin/monitor`. It reads
 * `/admin/status` every two seconds and shows what is loaded, what runs (prefill progress, tokens a second), the
 * memory, the prefix cache and the last generations; Cancel and Unload post to the same admin routes. The first
 * step: the page as an okay-ui program (reached through okay-remote's relay) replaces it. */
object Monitor:
  val page: String =
    """<!doctype html><html lang="en"><head><meta charset="utf-8"><title>okay-mlx</title>
      |<meta name="viewport" content="width=device-width,initial-scale=1">
      |<style>
      |body{font:15px -apple-system,system-ui,sans-serif;margin:0;background:#101114;color:#e8e8ea}
      |main{max-width:640px;margin:0 auto;padding:12px}
      |h1{font-size:17px;margin:4px 0 12px}
      |section{background:#1b1c21;border-radius:12px;padding:12px;margin:0 0 12px}
      |h2{font-size:12px;letter-spacing:.06em;text-transform:uppercase;color:#8b8d98;margin:0 0 8px}
      |.row{display:flex;justify-content:space-between;gap:8px;padding:2px 0}.k{color:#8b8d98}
      |.bar{height:6px;background:#2c2e36;border-radius:3px;margin:4px 0 8px}.bar i{display:block;height:6px;
      |background:#4c8dff;border-radius:3px}.ok{color:#5ad17a}.warn{color:#f2b84b}.bad{color:#ff6b6b}
      |button{font:inherit;background:#2c2e36;color:#e8e8ea;border:0;border-radius:8px;padding:8px 14px;margin-right:8px}
      |footer{color:#8b8d98;font-size:12px;text-align:center;padding:8px 0 24px}a{color:#8b8d98}
      |</style></head><body><main><h1>okay-mlx <span id="age" class="k"></span></h1>
      |<section><h2>Model</h2><div id="model"></div></section>
      |<section><h2>Running</h2><div id="running"></div>
      |<button id="cancel">Cancel all</button><button id="unload">Unload</button></section>
      |<section><h2>Memory</h2><div id="memory"></div></section>
      |<section><h2>Prefix cache</h2><div id="cache"></div></section>
      |<section><h2>Recent</h2><div id="recent"></div></section>
      |<footer>Built on <a href="https://okay-effects.github.io/">okay-effects</a> · Need more?
      |<a href="https://okay-effects.github.io/#author">okay-effects.github.io/#author</a></footer></main>
      |<script>
      |const $=id=>document.getElementById(id),gb=b=>(b/1e9).toFixed(1)+' GB',mb=b=>(b/1e6).toFixed(0)+' MB';
      |const row=(k,v,c)=>{const d=document.createElement('div');d.className='row';
      |const a=document.createElement('span');a.className='k';a.textContent=k;const b=document.createElement('span');
      |b.textContent=v;if(c)b.className=c;d.append(a,b);return d};
      |const fill=(el,rows)=>el.replaceChildren(...rows);
      |let seen=0;
      |async function tick(){
      |try{const r=await fetch('/admin/status');const s=await r.json();seen=Date.now();$('age').textContent='';
      |const l=s.loaded;fill($('model'),l?[row('loaded',l.model.split('/').pop()),row('size',gb(l.bytes)),
      |row('experts hot',l.mixture?(l.expert_slots||'all'):'—'),row('since',new Date(l.since).toLocaleTimeString())]:
      |[row('loaded','nothing'),row('last',(s.last_model||'—').split('/').pop())]);
      |const g=s.generations||[];const run=g.map(x=>{const w=document.createElement('div');
      |const p=x.prefill_total>0&&x.prefill_done<x.prefill_total;const pct=p?100*x.prefill_done/x.prefill_total:100;
      |w.append(row(x.client,(p?'prefill '+x.prefill_done+'/'+x.prefill_total:x.tokens+' tok · '+x.per_second+'/s')
      |+' · '+Math.round(x.millis/1000)+' s'));const b=document.createElement('div');b.className='bar';
      |const i=document.createElement('i');i.style.width=pct+'%';b.append(i);w.append(b);return w});
      |fill($('running'),run.length?run:[row('idle','',null)]);
      |if(s.waiting)$('running').append(row('waiting',s.waiting,'warn'));
      |const pr=s.memory_pressure,pc=pr==1?'ok':pr==2?'warn':'bad';
      |fill($('memory'),[row('pressure',pr==1?'normal':pr==2?'warning':'critical',pc),
      |row('MLX active',gb(s.mlx_active_bytes)),row('room for mapped files',gb(s.memory_room_bytes)),
      |row('wired limit',gb(s.wired_limit_bytes)),row('unload after',s.unload_after_minutes+' min idle')]);
      |const c=s.prefix_cache;fill($('cache'),c?[row('memory',c.memory_entries+' · '+mb(c.memory_bytes)),
      |row('disk',c.disk_entries+' · '+mb(c.disk_bytes))]:[row('—','')]);
      |fill($('recent'),(s.recent||[]).slice(0,8).map(d=>row(new Date(d.at).toLocaleTimeString()+' '+d.client,
      |d.prompt_tokens+' in ('+d.cached_tokens+' cached) · '+d.tokens+' out · '+d.decode_per_second+'/s')));
      |}catch(e){$('age').textContent='no answer';$('age').className='bad'}}
      |const post=(p,b)=>fetch(p,{method:'POST',body:JSON.stringify(b||{})}).then(tick);
      |$('cancel').onclick=()=>confirm('Cancel all running generations?')&&post('/admin/cancel');
      |$('unload').onclick=()=>confirm('Unload the model?')&&post('/admin/unload',{force:false});
      |tick();setInterval(tick,2000);
      |</script></body></html>""".stripMargin
