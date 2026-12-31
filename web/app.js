/* NaviMusic 网页版 · 直连 PC Agent（URL + Token 存 localStorage） */
const LS_SET = 'nm_settings_v1', LS_STATE = 'nm_state_v1', LS_VIEW = 'nm_view_v1', LS_SLEEP = 'nm_sleep_v1', LS_DNS = 'nm_dns_v1';
const DOH_URL = 'https://dns.alidns.com/resolve';
const QUALITY_LEVELS = [['standard','标准 128k MP3'],['higher','较高 192k MP3'],['exhigh','极高 320k MP3'],['lossless','无损 FLAC']];
const audio = document.getElementById('audio');
const $ = id => document.getElementById(id);

let cfg = loadJson(LS_SET, {url:'', token:'', volume:0.9});
let st = loadJson(LS_STATE, {queue:[], qIndex:0, mode:'order', curTime:0});
let view = { key:'daily', title:'每日推荐', page:1, size:20, cat:'全部', order:'hot', group:'all', keywords:'', force:false, songs:[], playlists:[], total:0, pages:1, kind:'songs' };
let lyrics = [], lyricIdx = -1, likeMap = {}, watchdog = null, conFails = 0, stateSaveT = 0, sleepTimer = null;
const coverFail = new Set(), coverCache = {};
let dnsCache = loadJson(LS_DNS, {host:'', ip:'', at:0}), dnsRefreshing = null, audioDnsRetry = 0;

function loadJson(k, def){ try{ const v = JSON.parse(localStorage.getItem(k)||''); return v && typeof v==='object' ? Object.assign({}, def, v) : def; }catch(e){ return def; } }
function saveJson(k, v){ try{ localStorage.setItem(k, JSON.stringify(v)); }catch(e){} }
function esc(s){ return String(s==null?'':s).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
function toast(msg){ const t=document.createElement('div'); t.className='toast'; t.textContent=msg; $('toastWrap').appendChild(t); setTimeout(()=>t.remove(), 2600); }
function fmtTime(sec){ sec=Math.max(0, Math.floor(Number(sec)||0)); const m=Math.floor(sec/60), s=sec%60; return m+':'+String(s).padStart(2,'0'); }
function hostOfUrl(u){
  try{
    const x = new URL(String(u||'').trim().replace(/\/+$/,'') + '/');
    if(x.protocol !== 'http:') return '';
    const h = x.hostname;
    if(!h || h==='localhost' || /^\d+\.\d+\.\d+\.\d+$/.test(h) || h.includes(':')) return '';
    return h;
  }catch(e){ return ''; }
}
function applyDnsIp(base){
  const host = hostOfUrl(base);
  if(!host || dnsCache.host !== host || !dnsCache.ip) return base;
  return base.replace('://' + host, '://' + dnsCache.ip);
}
async function resolveDoH(host){
  try{
    const r = await fetch(DOH_URL + '?name=' + encodeURIComponent(host) + '&type=A', {cache:'no-store'});
    const d = await r.json();
    const a = (d.Answer||[]).find(x => x.type === 1 && /^\d+\.\d+\.\d+\.\d+$/.test(x.data||''));
    return a ? a.data : '';
  }catch(e){ return ''; }
}
async function ensureDnsIp(raw, force){
  const host = hostOfUrl(raw);
  if(!host) return;
  const fresh = !force && dnsCache.host===host && dnsCache.ip && Date.now()-dnsCache.at < 60000;
  if(fresh) return;
  if(dnsRefreshing) return dnsRefreshing;
  dnsRefreshing = (async()=>{
    const ip = await resolveDoH(host);
    if(ip){
      dnsCache = {host, ip, at:Date.now()};
      saveJson(LS_DNS, dnsCache);
    }else if(force && dnsCache.host===host){
      dnsCache = {host, ip:'', at:0};
      saveJson(LS_DNS, dnsCache);
    }
    dnsRefreshing = null;
  })();
  return dnsRefreshing;
}
function baseUrl(){ return applyDnsIp(String(cfg.url||'').trim().replace(/\/+$/,'')); }
function apiUrl(path, params){
  const base = baseUrl();
  const q = new URLSearchParams();
  Object.keys(params||{}).forEach(k=>{ if(params[k]!==undefined && params[k]!==null && params[k]!=='') q.set(k, String(params[k])); });
  if(cfg.token) q.set('token', cfg.token);
  const s = q.toString();
  return base + path + (s ? '?' + s : '');
}
async function api(path, params){
  if(!cfg.url || !cfg.token){ toast('请先设置 Agent URL 和 Token'); openSettings(); throw new Error('未配置'); }
  let r;
  try{ r = await fetch(apiUrl(path, params), {cache:'no-store'}); }
  catch(e){
    await ensureDnsIp(cfg.url, true);
    r = await fetch(apiUrl(path, params), {cache:'no-store'});
  }
  let d; try{ d = await r.json(); }catch(e){ throw new Error('Agent 返回非 JSON（HTTP '+r.status+'）'); }
  if(r.status === 401 || d.code === 401) throw new Error('Token 无效，请检查设置');
  if(d.code === 301) throw Object.assign(new Error(d.msg||'请先在 PC Agent 扫码登录'), {code:301});
  if(r.status >= 400 && d.code !== 200) throw new Error(d.msg || ('HTTP '+r.status));
  return d;
}
function streamUrl(id){ return apiUrl('/car/stream', {id}); }
function coverUrl(id){ return apiUrl('/car/cover', {id}); }
function coverLoad(id){
  const key = String(id||'');
  if(!key || coverFail.has(key)) return Promise.resolve(false);
  if(coverCache[key]) return coverCache[key];
  coverCache[key] = new Promise(res=>{
    const img = new Image();
    img.onload = ()=>res(true);
    img.onerror = ()=>{ coverFail.add(key); res(false); };
    img.src = coverUrl(key);
  });
  return coverCache[key];
}
function coverBg(id, el){
  if(!el) return;
  const key = String(id||'');
  if(!key || coverFail.has(key)){ el.style.backgroundImage=''; return; }
  coverLoad(key).then(ok=>{
    if(ok && curSong() && curSong().id===key) el.style.backgroundImage = 'url("'+coverUrl(key).replace(/"/g,'%22')+'")';
    else if(!ok) el.style.backgroundImage = '';
  });
}
function onCoverError(id, el){ coverFail.add(String(id)); if(el && el.parentNode) el.remove(); }
function normSong(s){
  if(!s || s.id === undefined || s.id === null) return null;
  const ar = s.ar || s.artists || [];
  const artist = s.artist || (Array.isArray(ar) ? ar.map(a=>a && a.name).filter(Boolean).join(' / ') : String(ar||'')) || '未知歌手';
  const al = s.al || s.album || {};
  return { id:String(s.id), name:s.name || s.title || '未知歌曲', artist, album:al.name || s.album || '', pic:al.picUrl || s.picUrl || '', dt:Number(s.dt||0) };
}
function normList(arr){ return (Array.isArray(arr)?arr:[]).map(normSong).filter(Boolean); }
function artistHtml(artist){
  const parts = String(artist||'').split(/\s*\/\s*/).filter(Boolean);
  if(!parts.length) return '未知歌手';
  return parts.map(n=>'<span class="artist-link" data-name="'+esc(n)+'" onclick="event.stopPropagation();searchKeywords(this.dataset.name)">'+esc(n)+'</span>').join('<span class="artist-sep"> / </span>');
}

/* ---------- 导航与视图 ---------- */
const MENU = [
  ['discover','发现音乐', [
    ['daily','🎵','每日推荐'], ['intelligence','💓','心动模式'], ['top100','🔥','收藏较高 TOP100'],
    ['hot','🌟','热门歌单'], ['cats','🗂','分类歌单']
  ]],
  ['mine','我的音乐', [
    ['my','📚','我的歌单'], ['favorites','❤️','我的收藏'], ['unplayable','⛔','不可播放列表'], ['search','🔍','搜索歌曲']
  ]]
];
function buildNav(){
  $('nav').innerHTML = MENU.map(([g,label,items])=>'<div class="nav-group">'+label+'</div>'+items.map(([k,ico,name])=>
    '<div class="nav-item'+(view.key===k?' active':'')+'" onclick="go(\''+k+'\')"><span class="ico">'+ico+'</span>'+name+'</div>').join('')).join('');
}
function go(key, opt){
  if(!key) return;
  view.key = key; view.page = 1; view.force = false; view.kind = 'songs'; view.songs = []; view.playlists = []; view.total = 0; view.pages = 1;
  if(key==='cats'){ view.cat = '全部'; view.order = 'hot'; }
  if(key==='search'){ view.keywords = ''; }
  const mi = MENU.flatMap(g=>g[2]).find(x=>x[0]===key);
  view.title = (opt && opt.title) ? opt.title : (mi ? mi[2] : view.title);
  $('viewTitle').textContent = view.title;
  $('content').innerHTML = '<div class="empty">加载中…</div>';
  saveJson(LS_VIEW, key);
  $('sidebar').classList.remove('open');
  buildNav();
  renderView();
}
function refreshView(){ view.force = true; renderView(); }
function toggleSidebar(){ $('sidebar').classList.toggle('open'); }
function setConn(txt, cls){ const el=$('connBadge'); el.textContent=txt; el.className='conn'+(cls?' '+cls:''); }

async function renderView(){
  const k = view.key;
  $('viewTitle').textContent = view.title;
  $('content').innerHTML = '<div class="empty">加载中…</div>';
  try{
    if(k==='daily'){
      const d = await api('/car/daily_recommend', {force:view.force?1:0});
      view.songs = normList(d.items); view.kind='songs'; view.title='每日推荐';
    } else if(k==='intelligence'){
      const d = await api('/car/intelligence_songs', {force:view.force?1:0});
      view.songs = normList(d.items); view.kind='songs'; view.title='心动模式';
    } else if(k==='top100'){
      const d = await api('/car/top100', {page:view.page, size:view.size, force:view.force?1:0});
      view.songs = normList(d.items); view.total=d.total||0; view.pages=d.pages||1; view.kind='songs'; view.title='收藏较高 TOP100';
    } else if(k==='hot'){
      const d = await api('/car/hot_playlists', {page:view.page, size:view.size, force:view.force?1:0});
      view.playlists = d.items||[]; view.total=d.total||0; view.pages=d.pages||1; view.kind='playlists'; view.title='热门歌单';
    } else if(k==='cats'){
      const c = await api('/car/categories', {page:1, size:100});
      view.cats = c.items||[];
      const d = await api('/car/playlists', {cat:view.cat, order:view.order, page:view.page, size:view.size, force:view.force?1:0});
      view.playlists = d.items||[]; view.total=d.total||0; view.pages=d.pages||1; view.kind='playlists'; view.title='分类歌单';
    } else if(k==='my'){
      const d = await api('/car/my_playlists', {group:view.group, page:view.page, size:100, force:view.force?1:0});
      view.playlists = d.items||[]; view.total=d.total||0; view.pages=d.pages||1; view.kind='my_playlists'; view.title='我的歌单';
      view.likedId = d.likedId || '';
    } else if(k==='favorites'){
      const d = await api('/car/favorites', {page:view.page, size:view.size});
      view.songs = normList(d.items); view.total=d.total||0; view.pages=d.pages||1; view.kind='songs'; view.title='我的收藏';
    } else if(k==='unplayable'){
      const d = await api('/car/unplayable');
      view.songs = normList(d.items); view.kind='unplayable'; view.title='不可播放列表';
    } else if(k==='search'){
      view.kind='search'; view.title='搜索歌曲';
      if(view.keywords){
        const d = await api('/car/search', {keywords:view.keywords, page:view.page, size:view.size});
        view.songs = normList(d.items); view.total=d.total||0; view.pages=d.pages||1;
      } else view.songs = [];
    } else if(k==='playlist_songs'){
      const d = await api('/car/playlist_songs', {id:view.pid, force:view.force?1:0});
      view.songs = normList(d.items); view.kind='songs'; view.title=view.title||'歌单歌曲';
    }
    view.force = false;
    drawContent();
    setConn('已连通', 'ok');
  }catch(e){
    if(e.code===301) setConn('Agent 未登录', 'err');
    else setConn('连接异常', 'err');
    $('content').innerHTML = '<div class="empty">'+esc(e.message||'加载失败')+'<div style="margin-top:16px"><button class="primary-btn" onclick="openSettings()">检查设置</button></div></div>';
  }
}
function pagerHtml(){
  if(view.pages<=1) return '';
  return '<div class="pager"><button class="ghost-btn" '+(view.page<=1?'disabled':'')+' onclick="setPage(1)">首页</button>'+
    '<button class="ghost-btn" '+(view.page<=1?'disabled':'')+' onclick="setPage('+(view.page-1)+')">上一页</button>'+
    '<span class="badge">第 '+view.page+' / '+view.pages+' 页 · 共 '+view.total+' 条</span>'+
    '<button class="ghost-btn" '+(view.page>=view.pages?'disabled':'')+' onclick="setPage('+(view.page+1)+')">下一页</button>'+
    '<button class="ghost-btn" '+(view.page>=view.pages?'disabled':'')+' onclick="setPage('+view.pages+')">末页</button></div>';
}
function setPage(p){ view.page=Math.max(1,Math.min(view.pages||1,p)); renderView(); $('content').scrollTop=0; }
function playlistCards(items, isMine){
  if(!items || !items.length) return '<div class="empty">暂无歌单</div>';
  return '<div class="pl-grid">'+items.map(p=>{
    const id = p.id, name = p.name || '未命名歌单', cov = p.coverImgUrl || p.picUrl || '';
    const sub = isMine ? ((p.isLiked?'我喜欢的音乐':p.isMine?'我创建的':'我收藏的') + (p.trackCount?' · '+p.trackCount+' 首':''))
      : ((p.playCount ? (p.playCount>=10000 ? (p.playCount/10000).toFixed(1)+'万' : p.playCount)+' 次播放' : '') + (p.trackCount?' · '+p.trackCount+' 首':''));
    return '<div class="pl-card" onclick="openPlaylistById(\''+esc(id)+'\')">'+
      '<div class="pl-cov">'+(cov?'<img src="'+esc(cov)+'" alt="" loading="lazy" onerror="this.remove()">':'♪')+'</div>'+
      '<div class="pl-info"><div class="t">'+esc(name)+'</div><div class="s">'+esc(sub)+'</div></div></div>';
  }).join('')+'</div>';
}
function openPlaylistById(id){
  const p = (view.playlists||[]).find(x=>String(x.id)===String(id));
  openPlaylist(id, p ? p.name : '歌单歌曲');
}
function openPlaylist(id, name){
  view.pid = String(id); view.title = name || '歌单歌曲'; view.page = 1; view.kind = 'songs';
  view.key = 'playlist_songs'; buildNav(); renderView();
}
function songRows(list, opt){
  opt = opt || {};
  if(!list.length) return '<div class="empty">暂无歌曲</div>';
  const cur = curSong();
  return '<div class="song-list">'+list.map((s,i)=>{
    const playing = cur && cur.id === s.id;
    const rowClick = opt.onClick !== undefined ? opt.onClick : 'playViewSong('+i+')';
    return '<div class="song-row'+(playing?' playing':'')+'" data-song-id="'+esc(s.id)+'" data-row-index="'+i+'" onclick="'+rowClick+'">'+
      '<div class="song-idx">'+(playing?'♪':(i+1))+'</div>'+
      '<div class="song-thumb">'+(coverFail.has(s.id)?'':'<img src="'+coverUrl(s.id)+'" alt="" loading="lazy" onerror="onCoverError(\''+esc(s.id)+'\',this)">')+'♪</div>'+
      '<div class="song-main"><div class="song-name">'+esc(s.name)+'</div><div class="song-sub">'+artistHtml(s.artist)+(s.album?' · '+esc(s.album):'')+'</div></div>'+
      (opt.unplayable ? '<button type="button" class="icon-btn" title="移出黑名单" onclick="event.stopPropagation();unmarkBad(\''+esc(s.id)+'\')">↻ 恢复</button>'
        : '<div class="song-act"><button type="button" class="icon-btn" title="加入队列" onclick="event.stopPropagation();addToQueue(\''+esc(s.id)+'\')">＋</button></div>')+
      (s.dt?'<div class="song-dur">'+fmtTime(s.dt/1000)+'</div>':'')+'</div>';
  }).join('')+'</div>';
}
function drawContent(){
  let html = '';
  if(view.kind==='songs' || view.kind==='search' || view.kind==='unplayable'){
    if(view.kind==='search'){
      html = '<div class="toolbar"><div class="search-box"><input id="searchInput" type="search" placeholder="搜索歌曲 / 歌手，回车搜索" value="'+esc(view.keywords)+'" onkeydown="if(event.key===\'Enter\')doSearch()"><button class="primary-btn" onclick="doSearch()">搜索</button></div></div>';
      if(!view.keywords) html += '<div class="empty">输入关键词搜索网易云歌曲</div>';
      else html += '<div class="play-all"><span class="badge">找到 '+view.songs.length+' 首</span>'+(view.songs.length?'<button class="primary-btn" onclick="playAllView()">▶ 播放全部</button>':'')+'</div>'+songRows(view.songs);
    } else if(view.kind==='unplayable'){
      html = '<div class="section-head"><h2>不可播放列表</h2><span class="badge">'+view.songs.length+' 首</span><button class="ghost-btn" onclick="recheckUnplayable()">↻ 重检全部</button></div>'+
        '<p class="modal-tip">由 PC Agent 记录的 VIP / 试听 / 无完整 MP3 音源曲目，恢复后可从列表移除。</p>'+
        songRows(view.songs, {unplayable:true, onClick:''});
    } else {
      html = '<div class="play-all"><h2>'+esc(view.title)+'</h2>'+(view.songs.length?'<span class="badge">'+view.songs.length+' 首</span><button class="primary-btn" onclick="playAllView()">▶ 播放全部</button><button class="ghost-btn" onclick="appendViewToQueue()">＋ 加入队列</button>':'')+'</div>'+
        songRows(view.songs) + pagerHtml();
    }
  } else if(view.kind==='playlists'){
    html = '<div class="section-head"><h2>'+esc(view.title)+'</h2><span class="badge">共 '+view.total+' 个歌单</span></div>'+playlistCards(view.playlists,false)+pagerHtml();
  } else if(view.kind==='my_playlists'){
    html = '<div class="toolbar">'+[['all','全部'],['created','我创建的'],['subscribed','我收藏的']].map(([g,n])=>
      '<button class="chip'+(view.group===g?' active':'')+'" onclick="myGroup(\''+g+'\')">'+n+'</button>').join('')+'</div>'+playlistCards(view.playlists,true);
  } else if(view.kind==='cats'){
    html = '<div class="toolbar"><select class="chip" id="catSel" onchange="view.cat=this.value;view.page=1;renderView()">'+
      (view.cats||[]).map(c=>'<option value="'+esc(c)+'"'+(view.cat===c?' selected':'')+'>'+esc(c)+'</option>').join('')+'</select>'+
      [['hot','热门'],['new','最新']].map(([o,n])=>'<button class="chip'+(view.order===o?' active':'')+'" onclick="view.order=\''+o+'\';view.page=1;renderView()">'+n+'</button>').join('')+'</div>'+
      '<div class="section-head"><h2>'+esc(view.cat)+'</h2><span class="badge">共 '+view.total+' 个歌单</span></div>'+playlistCards(view.playlists,false)+pagerHtml();
  }
  $('content').innerHTML = html;
}
function myGroup(g){ view.group=g; view.page=1; renderView(); }
function doSearch(){ view.keywords = ($('searchInput')?.value||'').trim(); view.page=1; if(!view.keywords) return; renderView(); }
async function searchKeywords(kw){ if(!kw) return; go('search'); view.keywords=kw; renderView(); }

/* ---------- 播放控制 ---------- */
function curSong(){ return st.queue[st.qIndex] || null; }
function saveState(){ saveJson(LS_STATE, {queue:st.queue, qIndex:st.qIndex, mode:st.mode, curTime:audio.currentTime||0}); }
function playViewSong(i){ st.queue = view.songs.slice(); st.qIndex = i; saveState(); playSong(i); renderView(); }
function playAllView(){ if(!view.songs.length) return; st.queue = view.songs.slice(); st.qIndex = 0; saveState(); playSong(0); renderView(); }
function appendViewToQueue(){ if(!view.songs.length) return; st.queue = st.queue.concat(view.songs); saveState(); renderQueue(); toast('已加入 '+view.songs.length+' 首'); }
async function addToQueue(id){
  let s = st.queue.find(x=>x.id===String(id)) || view.songs.find(x=>x.id===String(id));
  if(!s){ try{ const d = await api('/song/detail', {ids:id}); s = normList(d.songs||[])[0]; }catch(e){ return; } }
  if(!s) return;
  st.queue.push(s); saveState(); renderQueue(); toast('已加入队列：'+s.name);
}
function playSong(i, resumeTime){
  if(!st.queue.length) return;
  st.qIndex = ((i % st.queue.length) + st.queue.length) % st.queue.length;
  const s = curSong();
  clearWatchdog(); conFails = 0; audioDnsRetry = 0;
  audio.src = streamUrl(s.id);
  audio.load();
  if(resumeTime>0){ const goT = () => { try{ audio.currentTime = resumeTime; }catch(e){} audio.removeEventListener('loadedmetadata', goT); }; audio.addEventListener('loadedmetadata', goT); }
  audio.play().catch(()=>{});
  startWatchdog(s.id);
  coverBg(s.id, $('pbCover')); coverBg(s.id, $('fpCover')); coverBg(s.id, $('fpBg'));
  $('pbName').textContent = $('fpName').textContent = s.name;
  $('pbArtist').innerHTML = $('fpArtist').innerHTML = artistHtml(s.artist);
  loadLyric(s.id); checkLike(s.id);
  updatePlayerUI(); renderQueue(); refreshPlayingRows();
  saveState();
}
function togglePlay(){
  if(!curSong()){ if(view.songs.length) playAllView(); return; }
  if(audio.paused) audio.play().catch(()=>{}); else audio.pause();
}
function nextSong(manual){
  if(!st.queue.length) return;
  if(!manual && st.mode==='single'){ audio.currentTime=0; audio.play().catch(()=>{}); return; }
  let i = st.qIndex + 1;
  if(st.mode==='shuffle' && st.queue.length>1){
    do { i = Math.floor(Math.random()*st.queue.length); } while(i===st.qIndex);
  }
  playSong(i >= st.queue.length ? (st.mode==='order' ? 0 : st.qIndex) : i);
}
function prevSong(){ if(!st.queue.length) return; playSong(st.qIndex - 1); }
const MODES = [['order','顺序','⇄'],['single','单曲','↻¹'],['shuffle','随机','⤨']];
function setModeUI(){
  const m = MODES.find(x=>x[0]===st.mode) || MODES[0];
  ['pbMode','fpMode'].forEach(id=>{ const el=$(id); if(el){ el.textContent = m[2]; el.title = '播放模式：'+m[1]; } });
}
function cycleMode(){
  const idx = MODES.findIndex(m=>m[0]===st.mode);
  const next = MODES[(idx+1)%MODES.length];
  st.mode = next[0];
  setModeUI();
  cfg.mode = st.mode; saveJson(LS_SET, cfg); saveState();
  toast('播放模式：'+next[1]);
}
function seekByRange(v){
  if(!isFinite(audio.duration) || audio.duration<=0) return;
  audio.currentTime = audio.duration * Number(v)/100;
}
function setVolume(v){ audio.volume = Math.max(0, Math.min(1, Number(v)||0)); cfg.volume = audio.volume; saveJson(LS_SET, cfg); }
function updatePlayerUI(){
  const playing = !audio.paused && curSong();
  const ico = playing?'⏸':'▶';
  $('pbPlay').textContent = $('fpPlay').textContent = ico;
  setModeUI();
  $('pbVol').value = audio.volume;
  const dur = isFinite(audio.duration) ? audio.duration : 0;
  const pct = dur>0 ? (audio.currentTime/dur*100) : 0;
  $('pbFill').style.width = pct+'%';
  $('pbSeek').value = $('fpSeek').value = pct;
  $('pbCur').textContent = $('fpCur').textContent = fmtTime(audio.currentTime);
  $('pbDur').textContent = $('fpDur').textContent = fmtTime(dur);
  const like = curSong() ? likeMap[curSong().id] : false;
  $('pbLike').textContent = $('fpLike').textContent = like?'♥':'♡';
  $('pbLike').classList.toggle('on', !!like); $('fpLike').classList.toggle('on', !!like);
}
function renderQueue(){
  $('qCount').textContent = st.queue.length;
  $('qList').innerHTML = st.queue.length ? st.queue.map((s,i)=>
    '<div class="song-row'+(i===st.qIndex?' playing':'')+'" data-song-id="'+esc(s.id)+'" data-row-index="'+i+'" onclick="playSong('+i+')">'+
    '<div class="song-idx">'+(i===st.qIndex?'♪':i+1)+'</div>'+
    '<div class="song-main"><div class="song-name">'+esc(s.name)+'</div><div class="song-sub">'+artistHtml(s.artist)+'</div></div>'+
    '<button type="button" class="icon-btn" title="移出队列" onclick="event.stopPropagation();removeQueue('+i+')">✕</button></div>').join('')
    : '<div class="empty">队列为空</div>';
}
/** 切歌时增量刷新主列表与队列的「正在播放」标注，避免重绘整页丢失滚动位置。 */
function refreshPlayingRows(){
  const cur = curSong();
  const id = cur ? String(cur.id) : '';
  document.querySelectorAll('.song-row[data-song-id]').forEach(row=>{
    const active = !!id && row.getAttribute('data-song-id') === id;
    row.classList.toggle('playing', active);
    const idx = row.querySelector('.song-idx');
    if(idx) idx.textContent = active ? '♪' : String(Number(row.getAttribute('data-row-index')) + 1);
  });
}
function removeQueue(i){ st.queue.splice(i,1); if(st.qIndex>=st.queue.length) st.qIndex=Math.max(0,st.queue.length-1); saveState(); renderQueue(); updatePlayerUI(); }
function clearQueue(){ st.queue=[]; st.qIndex=0; audio.pause(); audio.removeAttribute('src'); saveState(); renderQueue(); updatePlayerUI(); }
function toggleQueue(force){
  const open = force===undefined ? !$('queueDrawer').classList.contains('open') : !!force;
  $('queueDrawer').classList.toggle('open', open); $('queueMask').classList.toggle('open', open);
}
function toggleFull(){ $('fullPlayer').classList.toggle('open'); syncLyric(true); }

/* ---------- 播放容错与 watchdog ---------- */
function startWatchdog(id){
  clearWatchdog();
  watchdog = setTimeout(()=>{
    if(curSong() && curSong().id===id && audio.readyState<2){
      toast('播放超时，即将切换下一曲');
      nextSong(false);
    }
  }, 9000);
}
function clearWatchdog(){ if(watchdog){ clearTimeout(watchdog); watchdog=null; } }
async function handlePlayError(){
  const s = curSong(); if(!s) return;
  clearWatchdog();
  let status = 0;
  try{ const r = await fetch(streamUrl(s.id), {method:'HEAD'}); status = r.status; }
  catch(e){ await ensureDnsIp(cfg.url, true); try{ const r = await fetch(streamUrl(s.id), {method:'HEAD'}); status = r.status; }catch(e2){ status = 0; } }
  if(status===422){
    toast('该曲无完整 MP3 音源，已加入不可播放列表');
    try{ await api('/car/mark_bad', {id:s.id, name:s.name, artist:s.artist, reason:'网页版播放 422'}); }catch(e){}
  } else if(status===502){
    conFails++;
    toast('服务器连接失败或缓存异常（连续 '+conFails+' 次）');
  } else {
    toast('播放失败，即将切换下一曲');
  }
  if(st.queue.length<=1){ audio.pause(); updatePlayerUI(); return; }
  nextSong(false);
}

/* ---------- 歌词 ---------- */
function parseLrc(raw){
  const out = [];
  String(raw||'').split(/\r?\n/).forEach(line=>{
    const clean = line.replace(/\(\d+,\d+\)/g,'');
    const re = /\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?\]/g;
    const times = []; let m;
    while((m=re.exec(clean))!==null){
      times.push(Number(m[1])*60 + Number(m[2]) + Number((m[3]||'0').padEnd(3,'0'))/1000);
    }
    const text = clean.replace(re,'').trim();
    if(!text) return;
    times.forEach(t=>out.push({t, text}));
  });
  return out.sort((a,b)=>a.t-b.t);
}
async function loadLyric(id){
  lyrics=[]; lyricIdx=-1;
  $('fpLyric').innerHTML = '<div class="lyric-empty">歌词加载中…</div>';
  try{
    const d = await api('/car/lyric', {id});
    const raw = (d.lrc && d.lrc.lyric) || (d.yrc && d.yrc.lyric) || '';
    lyrics = parseLrc(raw);
    $('fpLyric').innerHTML = lyrics.length
      ? lyrics.map((l,i)=>'<div class="lyric-line" data-i="'+i+'" onclick="seekLyric('+i+')">'+esc(l.text)+'</div>').join('')
      : '<div class="lyric-empty">暂无歌词</div>';
    syncLyric(true);
  }catch(e){ $('fpLyric').innerHTML = '<div class="lyric-empty">暂无歌词</div>'; }
}
function seekLyric(i){ if(lyrics[i]){ audio.currentTime = lyrics[i].t; audio.play().catch(()=>{}); } }
function syncLyric(force){
  if(!lyrics.length) return;
  const t = audio.currentTime || 0;
  let idx = -1;
  for(let i=0;i<lyrics.length;i++){ if(lyrics[i].t <= t + 0.15) idx=i; else break; }
  if(!force && idx===lyricIdx) return;
  lyricIdx = idx;
  const box = $('fpLyric');
  const lines = box.querySelectorAll('.lyric-line');
  lines.forEach((el,i)=>el.classList.toggle('cur', i===idx));
  const cur = lines[idx];
  if(cur) box.scrollTop = Math.max(0, cur.offsetTop - box.clientHeight/2 + cur.clientHeight/2);
}

/* ---------- 喜欢 / 黑名单 / 定时 ---------- */
async function checkLike(id){
  try{ const d = await api('/car/isliked', {id}); likeMap[id] = !!d.liked; }
  catch(e){ likeMap[id] = false; }
  updatePlayerUI();
}
async function toggleLike(){
  const s = curSong(); if(!s) return;
  const next = !likeMap[s.id];
  try{ await api('/car/like', {id:s.id, like:next?'true':'false'}); likeMap[s.id]=next; updatePlayerUI(); toast(next?'已加入我喜欢的音乐':'已取消喜欢'); }
  catch(e){ toast(e.message||'操作失败（需在 PC Agent 登录）'); }
}
async function unmarkBad(id){
  try{ const d = await api('/car/unmark_bad', {id}); toast(d.removed?'已移出不可播放列表':'未找到该曲目'); renderView(); }catch(e){ toast(e.message||'操作失败'); }
}
async function recheckUnplayable(){
  try{ await api('/car/unplayable/recheck'); toast('已开始重检，稍后刷新查看'); }catch(e){ toast(e.message||'操作失败'); }
}
function openSleepModal(){
  $('sleepOpts').innerHTML = [['', '关闭'],[15,'15 分钟'],[30,'30 分钟'],[45,'45 分钟'],[60,'60 分钟'],[90,'90 分钟'],[120,'120 分钟']]
    .map(([m,n])=>'<button type="button" class="chip" onclick="setSleep('+(m||0)+')">'+n+'</button>').join('');
  $('sleepModal').classList.add('open');
}
function closeSleepModal(){ $('sleepModal').classList.remove('open'); }
function setSleep(min){
  if(!min){ localStorage.removeItem(LS_SLEEP); toast('已关闭定时停止'); }
  else{ localStorage.setItem(LS_SLEEP, String(Date.now()+min*60000)); toast('定时停止：'+min+' 分钟后暂停'); }
  updateSleepTag(); closeSleepModal();
}
function updateSleepTag(){
  const end = Number(localStorage.getItem(LS_SLEEP)||0);
  const left = end ? Math.ceil((end-Date.now())/1000) : 0;
  $('sleepTag').textContent = left>0 ? Math.ceil(left/60)+'m' : '';
  if(end && left<=0){ localStorage.removeItem(LS_SLEEP); audio.pause(); toast('定时停止：已暂停播放'); }
}

/* ---------- 音质与设置 ---------- */
function qualityLabel(level){ const f = QUALITY_LEVELS.find(x=>x[0]===level); return f ? f[1] : '较高 192k MP3'; }
async function refreshQuality(){
  const tag = $('qualityTag'), sel = $('setQuality');
  const opts = QUALITY_LEVELS.map(([k,n])=>'<option value="'+k+'">'+n+'</option>').join('');
  if(tag && !tag.options.length) tag.innerHTML = opts;
  if(sel && !sel.options.length) sel.innerHTML = opts;
  if(!cfg.url || !cfg.token) return;
  try{
    const d = await api('/car/status');
    const q = QUALITY_LEVELS.some(x=>x[0]===d.quality) ? d.quality : 'higher';
    if(tag) tag.value = q;
    if(sel) sel.value = q;
  }catch(e){}
}
async function applyQuality(level){
  if(!QUALITY_LEVELS.some(x=>x[0]===level)) return;
  try{
    const d = await api('/car/quality', {level});
    const label = d.label || qualityLabel(level);
    if($('qualityTag')) $('qualityTag').value = level;
    if($('setQuality')) $('setQuality').value = level;
    toast('已切换为 ' + label + '，PC 与手机按此音质分目录缓存');
  }catch(e){ toast('切换失败：' + (e.message||'未知错误')); refreshQuality(); }
}
function openSettings(){ $('setUrl').value = cfg.url||''; $('setToken').value = cfg.token||''; $('connResult').textContent=''; $('connResult').className='conn-result'; $('settingsModal').classList.add('open'); refreshQuality(); }
function closeSettings(){ $('settingsModal').classList.remove('open'); if(!cfg.url || !cfg.token) toast('请先填写 URL 与 Token 后才能使用'); }
async function testConnection(){
  const url = $('setUrl').value.trim().replace(/\/+$/,''), token = $('setToken').value.trim();
  const el = $('connResult');
  if(!url || !token){ el.className='conn-result err'; el.textContent='请填写 URL 与 Token'; return; }
  el.className='conn-result'; el.textContent='测试中…';
  try{
    const r = await fetch(applyDnsIp(url) + '/car/status?token=' + encodeURIComponent(token), {cache:'no-store'});
    const d = await r.json();
    if(r.status===401 || d.code===401) throw new Error('Token 无效');
    if(d.code!==200) throw new Error(d.msg||'连接失败');
    el.className='conn-result ok';
    el.textContent='已连通 · 上游端口 '+d.upstream_port+' · 音质 '+(d.quality||'higher')+' · 桌面端'+(d.logged_in?'已登录':'未登录（请在 PC Agent 扫码登录）');
    refreshQuality();
  }catch(e){ el.className='conn-result err'; el.textContent='连接失败：'+(e.message||'请检查地址、端口与跨域/HTTPS 设置'); }
}
function saveSettings(){
  const url = $('setUrl').value.trim().replace(/\/+$/,''), token = $('setToken').value.trim();
  if(!/^https?:\/\/.+/i.test(url)){ toast('URL 需以 http:// 或 https:// 开头'); return; }
  if(!token){ toast('请填写 Token'); return; }
  cfg.url = url; cfg.token = token; saveJson(LS_SET, cfg);
  ensureDnsIp(url, true);
  $('settingsModal').classList.remove('open');
  setConn('已连通', 'ok');
  toast('设置已保存到浏览器');
  refreshQuality();
  renderView();
}

/* ---------- 音频事件与启动 ---------- */
['timeupdate','loadedmetadata','durationchange'].forEach(ev=>audio.addEventListener(ev, ()=>{
  updatePlayerUI(); syncLyric();
  if(Date.now()-stateSaveT>4000){ stateSaveT=Date.now(); saveState(); }
}));
audio.addEventListener('playing', ()=>{ clearWatchdog(); updatePlayerUI(); });
audio.addEventListener('play', updatePlayerUI);
audio.addEventListener('pause', updatePlayerUI);
audio.addEventListener('ended', ()=>nextSong(false));
audio.addEventListener('error', ()=>{
  if(!audio.src) return;
  const s = curSong();
  if(s && audioDnsRetry < 1){
    audioDnsRetry++;
    const at = audio.currentTime;
    ensureDnsIp(cfg.url, true).then(()=>{
      audio.src = streamUrl(s.id);
      audio.load();
      if(at>0){ const go=()=>{ try{ audio.currentTime = at; }catch(e){} audio.removeEventListener('loadedmetadata', go); }; audio.addEventListener('loadedmetadata', go); }
      audio.play().catch(()=>{});
    });
    return;
  }
  audioDnsRetry = 0;
  handlePlayError();
});
document.addEventListener('keydown', e=>{
  if(e.target && /INPUT|TEXTAREA|SELECT/.test(e.target.tagName)) return;
  if(e.code==='Space'){ e.preventDefault(); togglePlay(); }
});
setInterval(updateSleepTag, 1000);

(function init(){
  audio.volume = Number(cfg.volume ?? 0.9);
  st.mode = cfg.mode || st.mode || 'order';
  buildNav();
  const savedView = localStorage.getItem(LS_VIEW);
  if(savedView && MENU.some(g=>g[2].some(x=>x[0]===savedView))) view.key = savedView;
  else view.key = 'daily';
  const menuItem = MENU.flatMap(g=>g[2]).find(x=>x[0]===view.key);
  view.title = menuItem ? menuItem[2] : '每日推荐';
  renderQueue(); updatePlayerUI(); updateSleepTag(); refreshPlayingRows();
  if(!cfg.url || !cfg.token){
    setConn('未配置', 'err');
    $('content').innerHTML = '<div class="empty"><h2>欢迎使用 NaviMusic 网页版</h2><p>请先填入 PC Agent 的地址与 Token</p><button class="primary-btn" onclick="openSettings()">立即设置</button></div>';
    openSettings();
    return;
  }
  renderView(); refreshQuality();
  if(st.queue.length && st.queue[st.qIndex]){
    const s = st.queue[st.qIndex];
    $('pbName').textContent = $('fpName').textContent = s.name;
    $('pbArtist').innerHTML = $('fpArtist').innerHTML = artistHtml(s.artist);
    coverBg(s.id, $('pbCover')); coverBg(s.id, $('fpCover')); coverBg(s.id, $('fpBg'));
    loadLyric(s.id); checkLike(s.id);
    if(st.curTime>0) playSong(st.qIndex, st.curTime); else audio.src = streamUrl(s.id);
  }
})();
