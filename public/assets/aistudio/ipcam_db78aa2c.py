#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import argparse
import asyncio
import base64
import hashlib
import json
import os
import re
import secrets
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.parse

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

# ───────────────────────────── Trang người xem ─────────────────────────────
VIEWER_HTML = r"""<!doctype html>
<html lang="vi">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover, user-scalable=no">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="mobile-web-app-capable" content="yes">
<meta name="theme-color" content="#000000">
<title>Xem trực tiếp</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
html,body{margin:0;height:100%;background:#000;color:#fff;overflow:hidden;font-family:system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif}
#stage{position:fixed;top:0;left:0;right:0;bottom:0;background:#000;touch-action:manipulation;-webkit-user-select:none;user-select:none}
#stage.idle{cursor:none}
#v{width:100%;height:100%;object-fit:contain;background:#000;display:block}
#stage.cover #v{object-fit:cover}
.panel{position:absolute;top:0;left:0;right:0;bottom:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;padding:24px;text-align:center;background:#0b0e13;transition:opacity .35s}
.panel.hidden{opacity:0;pointer-events:none}
.panel h1{margin:0;font-size:clamp(20px,4vw,30px);font-weight:600}
.panel p{margin:0;color:#8794a8;font-size:clamp(14px,2.4vw,17px)}
.tally{width:14px;height:14px;border-radius:50%;background:#ff3b30;box-shadow:0 0 0 0 rgba(255,59,48,.6);animation:pulse 1.6s ease-out infinite}
@keyframes pulse{70%{box-shadow:0 0 0 16px rgba(255,59,48,0)}100%{box-shadow:0 0 0 0 rgba(255,59,48,0)}}
@media (prefers-reduced-motion:reduce){.tally{animation:none}}
#pinbox{display:none;gap:8px;margin-top:8px}
#pinbox.show{display:flex}
#pinbox input{font:inherit;font-size:20px;padding:10px 14px;border-radius:10px;border:1px solid #2c3647;background:#141922;color:#fff;width:150px;text-align:center;letter-spacing:4px}
button{font:inherit;color:#fff;border:0;cursor:pointer}
#pinbox button{background:#4c8dff;border-radius:10px;padding:10px 16px}
#bar{position:absolute;left:0;right:0;bottom:0;display:flex;gap:8px;justify-content:center;align-items:center;padding:32px 12px max(14px,env(safe-area-inset-bottom));background:linear-gradient(transparent,rgba(0,0,0,.7));transition:opacity .3s}
#bar.hide{opacity:0;pointer-events:none}
#bar button{background:rgba(255,255,255,.16);-webkit-backdrop-filter:blur(6px);backdrop-filter:blur(6px);border-radius:999px;min-width:48px;height:48px;padding:0 16px;font-size:18px;display:flex;align-items:center;justify-content:center;gap:8px}
#bar button:focus-visible,#pinbox button:focus-visible{outline:2px solid #fff;outline-offset:2px}
#bar i{font-style:normal}
#bar span{font-size:14px}
@media (max-width:520px){#bar span{display:none}}
.badge{position:absolute;top:max(12px,env(safe-area-inset-top));padding:6px 12px;border-radius:999px;font-size:13px;background:rgba(0,0,0,.55);display:none}
#live{left:12px}
#live.show{display:block}
#live::before{content:"";display:inline-block;width:8px;height:8px;border-radius:50%;background:#ff3b30;margin-right:6px}
#micoff{right:12px;background:rgba(150,30,30,.8)}
#micoff.show{display:block}
#hint{left:50%;transform:translateX(-50%);background:rgba(76,141,255,.92);white-space:nowrap}
#hint.show{display:block}
</style>
</head>
<body>
<div id="stage">
  <video id="v" autoplay playsinline></video>
  <div id="live" class="badge">Trực tiếp</div>
  <div id="micoff" class="badge">🎙️ Người quay đã tắt mic</div>
  <div id="hint" class="badge">🔇 Chạm vào màn hình để bật tiếng</div>
  <div id="panel" class="panel">
    <div class="tally" id="tally"></div>
    <h1 id="ptitle">Đang kết nối…</h1>
    <p id="psub"></p>
    <div id="pinbox"><input id="pin" inputmode="numeric" autocomplete="off" placeholder="PIN"><button id="pinok">Vào xem</button></div>
  </div>
  <div id="bar">
    <button id="bSound" title="Bật/tắt tiếng (M)"><i>🔊</i><span>Tắt tiếng</span></button>
    <button id="bFit" title="Vừa khung / Tràn màn hình"><i>⤢</i><span>Tràn màn hình</span></button>
    <button id="bFs" title="Toàn màn hình (F)"><i>⛶</i><span>Toàn màn hình</span></button>
  </div>
</div>
<script>
(()=>{
const $=s=>document.querySelector(s);
const stage=$('#stage'),v=$('#v'),panel=$('#panel'),ptitle=$('#ptitle'),psub=$('#psub'),tally=$('#tally'),
  pinbox=$('#pinbox'),pinin=$('#pin'),bar=$('#bar'),hint=$('#hint'),liveB=$('#live'),micoff=$('#micoff'),
  bSound=$('#bSound'),bFit=$('#bFit'),bFs=$('#bFs');
let cfg={iceServers:[],title:''},ws=null,pc=null,state={live:false,mic:true},userMuted=false,denied=false,
  retry=0,chain=Promise.resolve(),pin='',hideT=null,playing=false,triedPin=false;
try{pin=sessionStorage.getItem('pin')||''}catch(e){}
triedPin=!!pin;
try{if(localStorage.getItem('fit')==='cover')stage.classList.add('cover')}catch(e){}

function showPanel(title,sub,opt){
  opt=opt||{};
  ptitle.textContent=title;psub.textContent=sub||'';
  tally.style.display=opt.spin===false?'none':'block';
  pinbox.classList.toggle('show',!!opt.pin);
  panel.classList.remove('hidden');bar.classList.remove('hide');updateUI();
}
function hidePanel(){panel.classList.add('hidden');updateUI();poke();}
function panelShown(){return !panel.classList.contains('hidden');}

function updateUI(){
  const shown=panelShown();
  bSound.querySelector('i').textContent=v.muted?'🔇':'🔊';
  bSound.querySelector('span').textContent=v.muted?'Bật tiếng':'Tắt tiếng';
  hint.classList.toggle('show',playing&&v.muted&&!userMuted&&!shown);
  liveB.classList.toggle('show',playing&&!shown);
  micoff.classList.toggle('show',playing&&!shown&&!state.mic);
  bFit.querySelector('span').textContent=stage.classList.contains('cover')?'Vừa khung':'Tràn màn hình';
}
function poke(){
  stage.classList.remove('idle');bar.classList.remove('hide');clearTimeout(hideT);
  hideT=setTimeout(()=>{if(playing&&!panelShown()){stage.classList.add('idle');bar.classList.add('hide');}},3000);
}
['pointermove','pointerdown','keydown'].forEach(e=>addEventListener(e,poke,{passive:true}));

function wsend(o){if(ws&&ws.readyState===1)ws.send(JSON.stringify(o));}
function closePc(){
  if(pc){try{pc.close()}catch(e){}pc=null;}
  v.srcObject=null;playing=false;updateUI();
}
function applyState(){
  if(denied)return;
  if(!state.live){closePc();showPanel('Chưa phát hình','Đang chờ người quay bật camera…');}
  else if(!playing){showPanel('Đang kết nối…','Sắp có hình');}
  updateUI();
}

async function onMsg(m){
  switch(m.type){
    case 'hello': state=Object.assign({live:false,mic:true},m.state); applyState(); break;
    case 'state': state=Object.assign({live:false,mic:true},m); applyState(); break;
    case 'denied':
      denied=true;
      if(m.reason==='pin'){
        showPanel(triedPin?'Sai mã PIN':'Cần mã PIN',triedPin?'Nhập lại mã PIN do người quay cung cấp':'Nhập mã PIN do người quay cung cấp',{spin:false,pin:true});
        pinin.focus();
      }else showPanel('Phòng đã đầy','Đã đạt số người xem tối đa. Thử lại sau.',{spin:false});
      break;
    case 'kicked': denied=true; showPanel('Bạn đã bị mời ra','Tải lại trang để vào lại.',{spin:false}); break;
    case 'offer': await onOffer(m.sdp); break;
    case 'ice': if(pc){try{await pc.addIceCandidate(m.candidate)}catch(e){}} break;
  }
}

async function onOffer(sdp){
  closePc();
  const mine=pc=new RTCPeerConnection({iceServers:cfg.iceServers||[]});
  const outQ=[];let sent=false;
  mine.onicecandidate=e=>{
    if(!e.candidate)return;
    const o={type:'ice',candidate:e.candidate};
    if(sent)wsend(o);else outQ.push(o);
  };
  mine.ontrack=e=>{
    const s=e.streams[0]||new MediaStream([e.track]);
    if(v.srcObject!==s){v.srcObject=s;tryPlay();}
  };
  mine.onconnectionstatechange=()=>{
    const st=mine.connectionState;
    if(st==='failed'&&pc===mine)reconnect();
    else if(st==='disconnected')setTimeout(()=>{if(pc===mine&&mine.connectionState!=='connected')reconnect();},6000);
  };
  await mine.setRemoteDescription(sdp);
  const ans=await mine.createAnswer();
  await mine.setLocalDescription(ans);
  wsend({type:'answer',sdp:mine.localDescription});
  sent=true;outQ.forEach(wsend);
}
function reconnect(){try{ws.close()}catch(e){}}

async function tryPlay(){
  v.muted=userMuted;
  try{await v.play();}catch(e){v.muted=true;try{await v.play();}catch(e2){}}
  updateUI();
}
function maybeShow(){
  if(v.srcObject&&v.videoWidth>0&&!v.paused){playing=true;hidePanel();}
}
v.addEventListener('playing',maybeShow);
v.addEventListener('resize',maybeShow);
v.addEventListener('loadedmetadata',maybeShow);
v.addEventListener('volumechange',updateUI);

function connect(){
  ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws?pin='+encodeURIComponent(pin));
  const mine=ws;
  mine.onopen=()=>{retry=0;};
  mine.onmessage=e=>{
    let m;try{m=JSON.parse(e.data)}catch(x){return}
    chain=chain.then(()=>onMsg(m)).catch(console.error);
  };
  mine.onclose=()=>{
    if(ws!==mine)return;
    closePc();
    if(denied)return;
    showPanel('Mất kết nối','Đang thử kết nối lại…');
    setTimeout(connect,Math.min(1000*(++retry),5000));
  };
}

function submitPin(){
  pin=pinin.value.trim();
  try{sessionStorage.setItem('pin',pin)}catch(e){}
  triedPin=true;denied=false;
  showPanel('Đang kiểm tra…','');
  connect();
}
$('#pinok').onclick=submitPin;
pinin.addEventListener('keydown',e=>{if(e.key==='Enter')submitPin();});

/* Âm thanh: trình duyệt chỉ cho bật tiếng sau lần chạm đầu tiên của người xem */
bSound.onclick=()=>{
  const audible=!v.muted;
  userMuted=audible;v.muted=audible;
  if(!audible)v.play().catch(()=>{});
  updateUI();
};
function gesture(e){
  if(e.target&&e.target.closest&&e.target.closest('#bar,#pinbox'))return;
  if(e.type==='keydown'&&(e.key==='m'||e.key==='M'))return;
  if(!userMuted&&v.muted&&v.srcObject){v.muted=false;v.play().catch(()=>{v.muted=true;});}
}
addEventListener('click',gesture);
addEventListener('keydown',gesture);

bFit.onclick=()=>{
  stage.classList.toggle('cover');
  try{localStorage.setItem('fit',stage.classList.contains('cover')?'cover':'contain')}catch(e){}
  updateUI();
};
function fsEl(){return document.fullscreenElement||document.webkitFullscreenElement;}
function lockRotate(){
  try{
    if(!screen.orientation||!screen.orientation.lock)return;
    if(fsEl()){
      const mode=(v.videoWidth>=v.videoHeight)?'landscape':'portrait';
      screen.orientation.lock(mode).catch(()=>{});
    }else{
      screen.orientation.unlock();
    }
  }catch(e){}
}
document.addEventListener('fullscreenchange',lockRotate);
document.addEventListener('webkitfullscreenchange',lockRotate);
function toggleFs(){
  if(fsEl()){(document.exitFullscreen||document.webkitExitFullscreen).call(document);return;}
  if(stage.requestFullscreen)stage.requestFullscreen({navigationUI:'hide'}).catch(()=>{});
  else if(stage.webkitRequestFullscreen)stage.webkitRequestFullscreen();
  else if(v.webkitEnterFullscreen)v.webkitEnterFullscreen();
}
bFs.onclick=toggleFs;
v.addEventListener('dblclick',toggleFs);
addEventListener('keydown',e=>{
  if(e.target===pinin)return;
  if(e.key==='f'||e.key==='F')toggleFs();
  else if(e.key==='m'||e.key==='M')bSound.click();
});

showPanel('Đang kết nối…','');
fetch('/config',{cache:'no-store'}).then(r=>r.json()).then(c=>{cfg=c;if(c.title)document.title=c.title;}).catch(()=>{}).then(connect);
})();
</script>
</body>
</html>
"""

# ───────────────────────────── Trang điều khiển (người quay) ─────────────────────────────
ADMIN_HTML = r"""<!doctype html>
<html lang="vi">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="theme-color" content="#0b0e13">
<title>IPCam Lite - Điều khiển</title>
<style>
:root{--bg:#0b0e13;--card:#141922;--line:#232b38;--txt:#e8edf4;--mut:#8794a8;--pri:#4c8dff;--red:#ff3b30}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--txt);font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;padding:max(12px,env(safe-area-inset-top)) 12px 28px;line-height:1.4}
header{display:flex;flex-wrap:wrap;gap:8px;align-items:center;justify-content:space-between;max-width:1100px;margin:0 auto 12px}
h1{font-size:19px;margin:0;font-weight:650}
.chips{display:flex;gap:6px;flex-wrap:wrap}
.chip{background:var(--card);border:1px solid var(--line);border-radius:999px;padding:5px 11px;font-size:13px}
.chip.live{border-color:var(--red);color:#ffd9d6}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;background:#556070;margin-right:6px}
.live .dot{background:var(--red);box-shadow:0 0 0 0 rgba(255,59,48,.6);animation:pulse 1.6s ease-out infinite}
@keyframes pulse{70%{box-shadow:0 0 0 9px rgba(255,59,48,0)}100%{box-shadow:0 0 0 0 rgba(255,59,48,0)}}
@media (prefers-reduced-motion:reduce){.live .dot{animation:none}}
main{display:grid;gap:12px;grid-template-columns:1fr;max-width:1100px;margin:0 auto}
@media(min-width:900px){main{grid-template-columns:1.4fr 1fr;align-items:start}}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:14px}
h2{font-size:15px;margin:0 0 10px;font-weight:600}
.preview{position:relative;background:#000;padding:0;overflow:hidden;aspect-ratio:16/9}
.preview video{width:100%;height:100%;object-fit:contain;display:block;background:#000}
#pvmsg{position:absolute;top:0;left:0;right:0;bottom:0;display:flex;align-items:center;justify-content:center;color:var(--mut);text-align:center;padding:16px}
button,select{font:inherit;color:var(--txt);background:#1d2430;border:1px solid var(--line);border-radius:10px;padding:11px 14px;min-height:46px}
button{cursor:pointer}
button:disabled{opacity:.45;cursor:default}
button:focus-visible,select:focus-visible{outline:2px solid var(--pri);outline-offset:2px}
button.primary{background:var(--pri);border-color:var(--pri);color:#fff}
button.danger{background:var(--red);border-color:var(--red);color:#fff}
button.off{background:#3b1f22;border-color:#6b2f33}
.row{display:flex;flex-wrap:wrap;gap:8px}
.row>*{flex:1 1 130px}
label{display:block;font-size:13px;color:var(--mut);margin-bottom:4px}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:10px}
.muted{color:var(--mut);font-size:13px;margin:8px 0 0}
.lnk{display:flex;gap:8px;align-items:center;margin-bottom:8px}
.lnk a{flex:1;color:#9cc2ff;word-break:break-all;font-size:15px}
.lnk small{color:var(--mut)}
.lnk button{flex:none;min-height:40px;padding:6px 12px}
ul{list-style:none;margin:0;padding:0}
li.v{display:flex;gap:8px;align-items:center;justify-content:space-between;padding:8px 0;border-top:1px solid var(--line)}
li.v:first-child{border-top:0}
li.v button{min-height:36px;padding:4px 10px}
pre{margin:0;max-height:180px;overflow:auto;font-size:12px;color:var(--mut);white-space:pre-wrap}
.preview{max-height:78vh}
.preview.tapok{cursor:crosshair}
#fring{position:absolute;width:68px;height:68px;margin:-34px 0 0 -34px;border:2px solid #ffd60a;border-radius:14px;pointer-events:none;opacity:0}
#fring.show{animation:fring 1.3s ease-out forwards}
@keyframes fring{0%{opacity:1;transform:scale(1.5)}25%{opacity:1;transform:scale(1)}75%{opacity:1}100%{opacity:0;transform:scale(1)}}
@media (prefers-reduced-motion:reduce){#fring.show{animation:none;opacity:1}}
.row2{display:flex;gap:8px}
.row2>*{flex:1 1 0;min-width:0}
input[type=range]{width:100%;accent-color:var(--pri)}
</style>
</head>
<body>
<header>
  <h1>IPCam Lite</h1>
  <div class="chips">
    <span id="chipLive" class="chip"><span class="dot"></span><span id="chipLiveT">Đang tắt</span></span>
    <span id="chipViewers" class="chip">0 người xem</span>
    <span id="chipConn" class="chip">Đang nối server…</span>
  </div>
</header>
<main>
  <section class="card preview" id="pvbox">
    <video id="pv" autoplay playsinline muted></video>
    <div id="fring"></div>
    <div id="pvmsg">Camera đang tắt.<br>Bấm “Bật camera” để bắt đầu phát.</div>
  </section>

  <section class="card">
    <h2>Điều khiển</h2>
    <div class="row">
      <button id="bCam" class="primary">Bật camera</button>
      <button id="bMic">Mic: bật</button>
      <button id="bSwitch" disabled>Đổi camera trước/sau</button>
      <button id="bTorch" hidden>Đèn pin</button>
    </div>
    <div class="grid2" style="margin-top:12px">
      <div><label for="quality">Độ phân giải</label>
        <select id="quality"><option value="360">360p (nhẹ nhất)</option><option value="480">480p</option><option value="720" selected>720p</option><option value="1080">1080p (nặng)</option></select></div>
      <div><label for="fps">Số khung hình/giây</label>
        <select id="fps"><option value="15">15</option><option value="24">24</option><option value="30" selected>30</option></select></div>
    </div>
    <div class="grid2" style="margin-top:12px">
      <div><label for="ratio">Tỉ lệ khung hình</label>
        <select id="ratio"><option value="auto" selected>Gốc (theo camera)</option><option value="16:9">16:9 (ngang)</option><option value="9:16">9:16 (dọc)</option><option value="4:3">4:3 (ngang)</option><option value="3:4">3:4 (dọc)</option><option value="1:1">1:1 (vuông)</option></select></div>
      <div><label>Xoay khung hình: <b id="rotLabel">0°</b></label>
        <div class="row2"><button id="bRotL" title="Xoay trái 90°">⟲ 90°</button><button id="bRotR" title="Xoay phải 90°">⟳ 90°</button></div></div>
    </div>
    <div id="focusBox" hidden>
      <div class="grid2" style="margin-top:12px">
        <div><label for="focusMode">Lấy nét</label><select id="focusMode"></select></div>
        <div><label>&nbsp;</label><button id="bFocusC" style="width:100%">Lấy nét giữa khung</button></div>
      </div>
      <div id="focusSlideRow" hidden style="margin-top:10px"><label for="focusDist">Khoảng cách nét: gần ⟷ xa</label><input type="range" id="focusDist"></div>
      <p class="muted" id="focusHint"></p>
    </div>
    <p class="muted">Giữ Chrome ở màn hình này và để màn hình sáng khi đang phát — Android sẽ tạm dừng camera nếu Chrome chạy nền.</p>
  </section>

  <section class="card">
    <h2>Link cho người xem</h2>
    <div id="links"></div>
    <div class="row" style="margin-top:6px"><button id="bRefresh">Làm mới địa chỉ</button></div>
    <p class="muted" id="pinInfo"></p>
    <p class="muted">Không có Wi-Fi? Bật Điểm phát sóng (hotspot) trên điện thoại này, cho người xem kết nối vào, rồi bấm “Làm mới địa chỉ”.</p>
  </section>

  <section class="card">
    <h2>Người đang xem</h2>
    <ul id="vlist"></ul>
    <p class="muted" id="vempty">Chưa có ai.</p>
  </section>

  <section class="card" style="grid-column:1/-1">
    <h2>Nhật ký</h2>
    <pre id="log"></pre>
  </section>
</main>
<script>
(()=>{
const $=s=>document.querySelector(s);
const QUAL={360:{w:640,h:360,br:600e3},480:{w:854,h:480,br:1000e3},720:{w:1280,h:720,br:2000e3},1080:{w:1920,h:1080,br:4000e3}};
const pv=$('#pv'),logEl=$('#log');
let ws=null,stream=null,pcs=new Map(),viewers=[],vstate={},info={iceServers:[],links:[],pin:false,maxViewers:0},
  facing='environment',micOn=true,torchOn=false,wake=null,chain=Promise.resolve(),busy=false;
let ratio='auto',rot=0,outStream=null,proc=null,focusOk=false,focusDist=null,frameBusy=false,framePend=false;

function log(t){const d=new Date().toLocaleTimeString('vi-VN');logEl.textContent=`[${d}] ${t}\n`+logEl.textContent.slice(0,4000);}
function send(o){if(ws&&ws.readyState===1)ws.send(JSON.stringify(o));}
function pushState(){send({type:'state',live:!!stream,mic:micOn});}

/* ───── giao diện ───── */
function renderControls(){
  const on=!!stream;
  const bc=$('#bCam');
  bc.textContent=on?'Tắt camera':'Bật camera';
  bc.classList.toggle('danger',on);bc.classList.toggle('primary',!on);
  const bm=$('#bMic');
  bm.textContent=micOn?'Mic: bật':'Mic: tắt';bm.classList.toggle('off',!micOn);
  $('#bSwitch').disabled=!on;
  $('#chipLive').classList.toggle('live',on);
  $('#chipLiveT').textContent=on?'Đang phát':'Đang tắt';
  $('#pvmsg').style.display=on?'none':'flex';
  pv.style.transform=(on&&facing==='user')?'scaleX(-1)':'';
  $('#bTorch').textContent=torchOn?'Tắt đèn pin':'Bật đèn pin';
  renderExtra();
}
function renderLinks(){
  const box=$('#links');box.textContent='';
  if(!info.links.length){
    const p=document.createElement('p');p.className='muted';
    p.textContent='Chưa thấy địa chỉ IP nào. Hãy kết nối Wi-Fi hoặc bật hotspot rồi bấm “Làm mới địa chỉ”.';
    box.appendChild(p);
  }
  info.links.forEach(l=>{
    const row=document.createElement('div');row.className='lnk';
    const a=document.createElement('a');a.href=l.url;a.target='_blank';a.textContent=l.url;
    const s=document.createElement('small');s.textContent=l.iface;
    const b=document.createElement('button');b.textContent='Sao chép';
    b.onclick=async()=>{try{await navigator.clipboard.writeText(l.url);b.textContent='Đã chép';setTimeout(()=>b.textContent='Sao chép',1500);}catch(e){log('Không sao chép được, hãy chép thủ công.');}};
    row.append(a,s,b);box.appendChild(row);
  });
  $('#pinInfo').textContent=info.pin?'Đang bật mã PIN: người xem phải nhập PIN.':'Không đặt PIN: ai biết link trong cùng mạng đều xem được (chạy lại với --pin 1234 để bật PIN).';
}
function renderViewers(){
  const ul=$('#vlist');ul.textContent='';
  (info.viewerList||[]).forEach(x=>{
    const li=document.createElement('li');li.className='v';
    const t=document.createElement('span');
    const st=vstate[x.id]||'chờ';
    t.textContent=`${x.id} · ${x.ip} · ${st}`;
    const b=document.createElement('button');b.textContent='Mời ra';
    b.onclick=()=>send({type:'kick',id:x.id});
    li.append(t,b);ul.appendChild(li);
  });
  const n=(info.viewerList||[]).length;
  $('#vempty').style.display=n?'none':'block';
  $('#chipViewers').textContent=`${n} người xem`;
}

/* ───── camera ───── */
function getStream(){
  const q=QUAL[$('#quality').value],fps=+$('#fps').value;
  return navigator.mediaDevices.getUserMedia({
    video:{facingMode:{ideal:facing},width:{ideal:q.w},height:{ideal:q.h},frameRate:{ideal:fps}},
    audio:{echoCancellation:true,noiseSuppression:true,autoGainControl:true}
  });
}
function applyMic(){if(stream)stream.getAudioTracks().forEach(t=>t.enabled=micOn);}
function watchTracks(s){
  s.getTracks().forEach(t=>{
    const n=t.kind==='video'?'Camera':'Mic';
    t.onmute=()=>log(`⚠ ${n} bị tạm dừng (Chrome chạy nền hoặc màn hình tắt?)`);
    t.onunmute=()=>log(`${n} đã chạy lại`);
    t.onended=()=>{if(stream===s&&!busy){log(`${n} bị hệ thống ngắt, đã tắt phát.`);stopCamera();}};
  });
}
function refreshTorch(){
  const t=stream&&stream.getVideoTracks()[0];let ok=false;
  try{ok=!!(t&&t.getCapabilities&&t.getCapabilities().torch);}catch(e){}
  $('#bTorch').hidden=!ok;torchOn=false;
}
async function requestWake(){try{wake=await navigator.wakeLock.request('screen');}catch(e){}}
function releaseWake(){try{wake&&wake.release();}catch(e){}wake=null;}
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible'&&stream)requestWake();});

async function startCamera(){
  if(stream||busy)return;
  busy=true;
  try{
    stream=await getStream();
  }catch(e){
    busy=false;
    log('Không mở được camera/mic: '+e.name+' - hãy cho phép quyền camera và micro cho trang này.');
    return;
  }
  pv.srcObject=await makeOut();applyMic();watchTracks(stream);refreshTorch();refreshFocus();
  await requestWake();
  busy=false;
  renderControls();pushState();
  await syncPeers();
  log('Đã bật camera.');
}
function stopCamera(){
  if(!stream)return;
  stream.getTracks().forEach(t=>t.stop());
  stream=null;pv.srcObject=null;stopProc();
  pcs.forEach(p=>{try{p.close()}catch(e){}});pcs.clear();vstate={};
  releaseWake();
  renderControls();renderViewers();pushState();
  log('Đã tắt camera.');
}
async function useStream(ns){
  stream=ns;const out=await makeOut();pv.srcObject=out;applyMic();watchTracks(ns);refreshTorch();refreshFocus();
  for(const pc of pcs.values()){
    for(const s of pc.getSenders()){
      const t=out.getTracks().find(x=>s.track&&x.kind===s.track.kind);
      if(t){try{await s.replaceTrack(t);}catch(e){}}
    }
    await tuneSender(pc);
  }
}
async function restartStream(){
  if(!stream||busy)return;
  busy=true;
  const prevFacing=facing;
  stream.getTracks().forEach(t=>t.stop());
  try{
    await useStream(await getStream());
  }catch(e){
    log('Không đổi được camera/chất lượng: '+e.name);
    if(facing!==prevFacing)facing=prevFacing;
    try{await useStream(await getStream());}
    catch(e2){busy=false;stream=null;stopCamera();return;}
  }
  busy=false;renderControls();
}
async function setTorch(on){
  const t=stream&&stream.getVideoTracks()[0];
  try{await t.applyConstraints({advanced:[{torch:on}]});torchOn=on;}
  catch(e){log('Thiết bị không hỗ trợ đèn pin.');}
  renderControls();
}
function setMic(on){micOn=!!on;applyMic();renderControls();pushState();log(micOn?'Đã bật mic.':'Đã tắt mic.');}

/* ───── khung hình: tỉ lệ + xoay (cắt/xoay bằng canvas, chỉ bật khi cần) ───── */
const RATIOS={'16:9':16/9,'9:16':9/16,'4:3':4/3,'3:4':3/4,'1:1':1};
function needProc(){return ratio!=='auto'||rot!==0;}
function ensureProc(){
  if(proc)return proc;
  const canvas=document.createElement('canvas');
  const srcv=document.createElement('video');
  srcv.muted=true;srcv.autoplay=true;srcv.playsInline=true;
  srcv.style.cssText='position:fixed;left:0;top:0;width:2px;height:2px;opacity:.01;pointer-events:none';
  document.body.appendChild(srcv);
  proc={canvas,ctx:canvas.getContext('2d',{alpha:false}),srcv,srcTrack:null,track:null,run:0,lastT:-1};
  return proc;
}
function drawFrame(){
  const p=proc;if(!p)return;
  const v=p.srcv,vw=v.videoWidth,vh=v.videoHeight;
  if(!vw||!vh)return;
  let cw=(rot%180)?vh:vw,ch=(rot%180)?vw:vh;          // kích thước sau khi xoay
  if(ratio!=='auto'){const ar=RATIOS[ratio];if(cw/ch>ar)cw=ch*ar;else ch=cw/ar;}   // cắt giữa khung theo tỉ lệ
  cw=Math.max(2,Math.floor(cw/2)*2);ch=Math.max(2,Math.floor(ch/2)*2);
  const c=p.canvas;
  if(c.width!==cw||c.height!==ch){c.width=cw;c.height=ch;updatePvAspect();}
  const x=p.ctx;
  x.save();x.translate(cw/2,ch/2);x.rotate(rot*Math.PI/180);x.drawImage(v,-vw/2,-vh/2,vw,vh);x.restore();
}
function stopPump(){if(proc){proc.run++;proc.srcv.srcObject=null;proc.srcTrack=null;}}
function startPump(){
  const p=proc,id=++p.run,v=p.srcv,hasRvfc=!!v.requestVideoFrameCallback;
  const tick=()=>{
    if(p.run!==id)return;
    if(v.readyState>=2&&(hasRvfc||v.currentTime!==p.lastT)){p.lastT=v.currentTime;drawFrame();}
    if(hasRvfc)v.requestVideoFrameCallback(tick);else requestAnimationFrame(tick);
  };
  tick();
}
function stopProc(){
  outStream=null;
  if(!proc)return;
  proc.run++;
  try{proc.track&&proc.track.stop();}catch(e){}
  proc.srcv.srcObject=null;proc.srcv.remove();
  proc=null;
  $('#pvbox').style.aspectRatio='';
}
function updatePvAspect(){
  const usingProc=proc&&outStream&&outStream.getVideoTracks()[0]===proc.track;
  $('#pvbox').style.aspectRatio=usingProc?`${proc.canvas.width}/${proc.canvas.height}`:'';
}
/* Luồng gửi đi: nếu để "Gốc" + không xoay thì dùng thẳng track camera (không tốn thêm CPU) */
async function makeOut(){
  const vt=stream.getVideoTracks()[0];
  let outV=vt;
  if(needProc()&&vt){
    try{
      const p=ensureProc();
      if(p.srcTrack!==vt){
        p.srcv.srcObject=new MediaStream([vt]);p.srcTrack=vt;
        try{await p.srcv.play();}catch(e){}
      }
      for(let i=0;i<40&&!p.srcv.videoWidth;i++)await new Promise(r=>setTimeout(r,50));
      if(!p.srcv.videoWidth)throw new Error('chưa có hình từ camera');
      drawFrame();
      if(!p.track)p.track=p.canvas.captureStream().getVideoTracks()[0];
      startPump();
      outV=p.track;
    }catch(e){
      log('Không cắt/xoay được khung hình, phát nguyên bản: '+e.message);
      stopPump();
    }
  }else stopPump();
  outStream=new MediaStream([outV,...stream.getAudioTracks()]);
  updatePvAspect();
  return outStream;
}
async function applyFrame(){
  renderExtra();
  if(!stream||busy)return;
  if(frameBusy){framePend=true;return;}
  frameBusy=true;
  try{
    do{
      framePend=false;
      const out=await makeOut();
      pv.srcObject=out;
      const nv=out.getVideoTracks()[0];
      for(const pc of pcs.values())for(const s of pc.getSenders())
        if(s.track&&s.track.kind==='video'&&s.track!==nv){try{await s.replaceTrack(nv);}catch(e){}}
    }while(framePend);
  }finally{frameBusy=false;}
  log('Khung hình: '+(ratio==='auto'?'gốc':ratio)+', xoay '+rot+'°.');
}
function setRot(v){
  if(v==='left')rot=(rot+270)%360;
  else if(v==null||v==='right')rot=(rot+90)%360;
  else if([0,90,180,270].includes(+v))rot=+v;
  else return;
  applyFrame();
}
function setRatio(v){
  v=String(v||'auto');
  if(v!=='auto'&&!RATIOS[v])return;
  ratio=v;$('#ratio').value=v;applyFrame();
}
function renderExtra(){
  $('#rotLabel').textContent=rot+'°';
  $('#focusBox').hidden=!(stream&&focusOk);
  $('#pvbox').classList.toggle('tapok',!!(stream&&focusOk));
}

/* ───── lấy nét ───── */
function vtrack(){return stream&&stream.getVideoTracks()[0];}
function hasFocusMode(m){return [...$('#focusMode').options].some(o=>o.value===m);}
function refreshFocus(){
  const t=vtrack();let caps={},st={};
  try{caps=(t&&t.getCapabilities&&t.getCapabilities())||{};st=(t&&t.getSettings&&t.getSettings())||{};}catch(e){}
  const modes=Array.isArray(caps.focusMode)?caps.focusMode:[];
  const sel=$('#focusMode');sel.textContent='';
  const add=(v,tx)=>{const o=document.createElement('option');o.value=v;o.textContent=tx;sel.appendChild(o);};
  if(modes.includes('continuous'))add('continuous','Tự động (liên tục)');
  if(modes.includes('single-shot'))add('single-shot','Chạm để lấy nét');
  focusDist=(modes.includes('manual')&&caps.focusDistance&&caps.focusDistance.max>caps.focusDistance.min)?caps.focusDistance:null;
  if(focusDist)add('manual','Thủ công');
  focusOk=sel.options.length>0;
  if(focusOk)sel.value=hasFocusMode(st.focusMode)?st.focusMode:sel.options[0].value;
  const r=$('#focusDist');
  if(focusDist){
    r.min=focusDist.min;r.max=focusDist.max;r.step=focusDist.step||'any';
    r.value=st.focusDistance!=null?st.focusDistance:focusDist.min;
  }
  syncFocusUI();renderExtra();
}
function syncFocusUI(){
  const m=$('#focusMode').value;
  $('#focusSlideRow').hidden=m!=='manual';
  $('#focusHint').textContent=m==='manual'?'Kéo thanh để chỉnh nét bằng tay.':'Chạm vào khung xem trước để lấy nét tại điểm đó.';
}
async function applyFocus(c){
  const t=vtrack();if(!t)return false;
  try{await t.applyConstraints({advanced:[c]});return true;}
  catch(e){log('Không đặt được lấy nét: '+(e.name||e.message));return false;}
}
async function onFocusModeChange(){
  const m=$('#focusMode').value;syncFocusUI();
  if(m==='manual')await applyFocus({focusMode:'manual',focusDistance:+$('#focusDist').value});
  else await applyFocus({focusMode:m});
  const o=$('#focusMode').selectedOptions[0];if(o)log('Lấy nét: '+o.textContent+'.');
}
let fdBusy=false,fdPend=null;
async function onFocusSlide(){
  fdPend=+$('#focusDist').value;
  if(fdBusy)return;
  fdBusy=true;
  while(fdPend!=null){const v=fdPend;fdPend=null;await applyFocus({focusMode:'manual',focusDistance:v});}
  fdBusy=false;
}
/* nx,ny: toạ độ 0..1 trên hình gốc của camera */
async function focusAt(nx,ny){
  if(!stream||!focusOk)return;
  const ss=hasFocusMode('single-shot');
  if(!ss&&!hasFocusMode('continuous'))return;
  const ok=await applyFocus({focusMode:ss?'single-shot':'continuous',pointsOfInterest:[{x:nx,y:ny}]});
  if(ok){
    if(ss){$('#focusMode').value='single-shot';syncFocusUI();}
    log('Đã lấy nét tại ('+Math.round(nx*100)+'%, '+Math.round(ny*100)+'%).');
  }
}
async function focusCmd(v){
  if(!stream||!focusOk){log('Chưa có camera hỗ trợ lấy nét.');return;}
  const sel=$('#focusMode');
  if(v==='auto'){
    if(!hasFocusMode('continuous')){log('Camera không có chế độ tự động liên tục.');return;}
    sel.value='continuous';
  }else{
    if(!focusDist||!hasFocusMode('manual')){log('Camera không hỗ trợ lấy nét thủ công.');return;}
    const f=Math.max(0,Math.min(100,+v||0))/100;
    sel.value='manual';$('#focusDist').value=focusDist.min+(focusDist.max-focusDist.min)*f;
  }
  await onFocusModeChange();
}
/* Đổi điểm chạm trên khung xem trước → toạ độ trên hình gốc của camera
   (tính cả viền đen của object-fit:contain, lật gương camera trước, cắt tỉ lệ và xoay) */
function tapToSource(cx,cy){
  const ow=pv.videoWidth,oh=pv.videoHeight;
  if(!ow||!oh)return null;
  const r=pv.getBoundingClientRect(),sc=Math.min(r.width/ow,r.height/oh);
  let px=(cx-r.left-(r.width-ow*sc)/2)/sc,py=(cy-r.top-(r.height-oh*sc)/2)/sc;
  if(px<0||py<0||px>ow||py>oh)return null;
  if(facing==='user')px=ow-px;
  let sx=px,sy=py,W=ow,H=oh;
  const usingProc=proc&&outStream&&outStream.getVideoTracks()[0]===proc.track;
  if(usingProc){
    W=proc.srcv.videoWidth;H=proc.srcv.videoHeight;
    const a=rot*Math.PI/180,c=Math.cos(a),s=Math.sin(a),dx=px-ow/2,dy=py-oh/2;
    sx=dx*c+dy*s+W/2;sy=-dx*s+dy*c+H/2;
  }
  return {x:Math.min(1,Math.max(0,sx/W)),y:Math.min(1,Math.max(0,sy/H))};
}
let ringT=null;
function showRing(cx,cy){
  const ring=$('#fring'),r=$('#pvbox').getBoundingClientRect();
  ring.style.left=(cx-r.left)+'px';ring.style.top=(cy-r.top)+'px';
  ring.classList.remove('show');void ring.offsetWidth;ring.classList.add('show');
  clearTimeout(ringT);ringT=setTimeout(()=>ring.classList.remove('show'),1400);
}

/* ───── WebRTC tới từng người xem ───── */
function preferH264(pc){
  try{
    const caps=RTCRtpSender.getCapabilities('video');if(!caps)return;
    const h=caps.codecs.filter(c=>/h264/i.test(c.mimeType)),r=caps.codecs.filter(c=>!/h264/i.test(c.mimeType));
    pc.getTransceivers().forEach(t=>{if(t.sender.track&&t.sender.track.kind==='video'&&t.setCodecPreferences)t.setCodecPreferences([...h,...r]);});
  }catch(e){}
}
async function tuneSender(pc){
  const q=QUAL[$('#quality').value],fps=+$('#fps').value;
  for(const s of pc.getSenders()){
    if(!s.track)continue;
    try{
      const p=s.getParameters();if(!p.encodings||!p.encodings.length)p.encodings=[{}];
      if(s.track.kind==='video'){p.encodings[0].maxBitrate=q.br;p.encodings[0].maxFramerate=fps;}
      else p.encodings[0].maxBitrate=64000;
      await s.setParameters(p);
    }catch(e){}
  }
}
async function connectViewer(id){
  if(pcs.has(id)||!stream)return;
  const pc=new RTCPeerConnection({iceServers:info.iceServers||[]});
  pcs.set(id,pc);pc._pend=[];
  const outQ=[];let sent=false;
  pc.onicecandidate=e=>{
    if(!e.candidate)return;
    const o={type:'ice',to:id,candidate:e.candidate};
    if(sent)send(o);else outQ.push(o);
  };
  pc.onconnectionstatechange=()=>{
    vstate[id]=({connected:'đã nối',connecting:'đang nối',failed:'lỗi',disconnected:'mất tín hiệu',new:'chờ',closed:'đóng'})[pc.connectionState]||pc.connectionState;
    renderViewers();
    if(pc.connectionState==='failed'&&pcs.get(id)===pc){
      try{pc.close()}catch(e){}pcs.delete(id);
      setTimeout(()=>{if(stream&&viewers.includes(id)&&!pcs.has(id))chain=chain.then(()=>connectViewer(id)).catch(console.error);},1500);
    }
  };
  const out=outStream||stream;
  out.getTracks().forEach(t=>pc.addTrack(t,out));
  preferH264(pc);
  try{
    const offer=await pc.createOffer();
    await pc.setLocalDescription(offer);
    send({type:'offer',to:id,sdp:pc.localDescription});
    sent=true;outQ.forEach(send);
    await tuneSender(pc);
  }catch(e){log('Lỗi tạo kết nối cho '+id+': '+e.message);}
}
async function syncPeers(){
  for(const id of [...pcs.keys()]){
    if(!viewers.includes(id)){try{pcs.get(id).close()}catch(e){}pcs.delete(id);delete vstate[id];}
  }
  if(!stream)return;
  for(const id of viewers)if(!pcs.has(id))await connectViewer(id);
}
async function addIce(pc,c){
  if(!pc)return;
  if(!pc.remoteDescription){pc._pend.push(c);return;}
  try{await pc.addIceCandidate(c);}catch(e){}
}

/* ───── tin nhắn từ server ───── */
async function handle(m){
  switch(m.type){
    case 'info': info=Object.assign(info,m);renderLinks();renderViewers();break;
    case 'viewers':
      viewers=m.list.map(x=>x.id);info.viewerList=m.list;renderViewers();await syncPeers();break;
    case 'answer':{
      const pc=pcs.get(m.from);
      if(pc&&pc.signalingState==='have-local-offer'){
        await pc.setRemoteDescription(m.sdp);
        for(const c of pc._pend.splice(0))await addIce(pc,c);
      }
      break;}
    case 'ice': await addIce(pcs.get(m.from),m.candidate);break;
    case 'cmd': await runCmd(m);break;
  }
}
async function runCmd(m){
  switch(m.cmd){
    case 'cam': if(m.value)await startCamera();else stopCamera();break;
    case 'mic': setMic(m.value);break;
    case 'switch': await switchCam();break;
    case 'torch': if(stream)await setTorch(m.value===undefined?!torchOn:!!m.value);break;
    case 'quality': if(QUAL[m.value]){$('#quality').value=String(m.value);await restartStream();}break;
    case 'rotate': setRot(m.value);break;
    case 'ratio': setRatio(m.value);break;
    case 'focus': await focusCmd(m.value);break;
  }
}
async function switchCam(){
  if(!stream)return;
  facing=facing==='user'?'environment':'user';
  await restartStream();
  log('Đã đổi sang camera '+(facing==='user'?'trước':'sau')+'.');
}

function connect(){
  ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws/admin');
  ws.onopen=()=>{$('#chipConn').textContent='Server: ổn';pushState();};
  ws.onmessage=e=>{
    let m;try{m=JSON.parse(e.data)}catch(x){return}
    chain=chain.then(()=>handle(m)).catch(err=>console.error(err));
  };
  ws.onclose=()=>{$('#chipConn').textContent='Mất kết nối server';setTimeout(connect,1500);};
}

$('#bCam').onclick=()=>stream?stopCamera():startCamera();
$('#bMic').onclick=()=>setMic(!micOn);
$('#bSwitch').onclick=switchCam;
$('#bTorch').onclick=()=>setTorch(!torchOn);
$('#bRefresh').onclick=()=>send({type:'links'});
$('#quality').onchange=restartStream;
$('#ratio').onchange=()=>setRatio($('#ratio').value);
$('#bRotL').onclick=()=>setRot('left');
$('#bRotR').onclick=()=>setRot('right');
$('#focusMode').onchange=onFocusModeChange;
$('#focusDist').oninput=onFocusSlide;
$('#bFocusC').onclick=()=>{const r=$('#pvbox').getBoundingClientRect();showRing(r.left+r.width/2,r.top+r.height/2);focusAt(0.5,0.5);};
$('#pvbox').addEventListener('click',e=>{
  if(!stream||!focusOk)return;
  const p=tapToSource(e.clientX,e.clientY);
  if(!p)return;
  showRing(e.clientX,e.clientY);focusAt(p.x,p.y);
});
$('#fps').onchange=restartStream;
addEventListener('pagehide',()=>{if(stream)stream.getTracks().forEach(t=>t.stop());});

renderControls();renderLinks();renderViewers();
connect();
})();
</script>
</body>
</html>
"""

HELP_TEXT = """\
Lệnh điều khiển (gõ rồi Enter):
  cam on | cam off        bật / tắt camera
  mic on | mic off        bật / tắt tiếng (mute / unmute cũng được)
  switch                  đổi camera trước/sau
  torch [on|off]          bật / tắt đèn pin
  quality 360|480|720|1080  đổi độ phân giải
  rotate [0|90|180|270|left|right]  xoay khung hình (bỏ trống = xoay phải 90°)
  ratio auto|16:9|9:16|4:3|3:4|1:1  đổi tỉ lệ khung hình
  focus auto | focus 0-100  lấy nét tự động / thủ công (0 = gần nhất, 100 = xa nhất)
  status                  xem trạng thái
  viewers                 danh sách người đang xem
  kick <id|all>           mời người xem ra (ví dụ: kick v3)
  link                    hiện lại link + mã QR
  help                    xem bảng này
  quit                    dừng chương trình
Lưu ý: các lệnh cam/mic/... cần trang http://localhost:PORT/admin đang mở trong Chrome."""


# ───────────────────────────── Tiện ích mạng ─────────────────────────────
def _run(cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=4).stdout or ""
    except Exception:
        return ""


def local_ips():
    """Trả về [(tên_giao_diện, ip)] của Wi-Fi / hotspot / USB, bỏ qua 4G và loopback."""
    found = []
    skip = re.compile(r"^(lo|rmnet|ccmni|dummy|tun|ppp|clat|v4-|sit|p2p|docker|veth)")

    def add(iface, ip):
        if ip.startswith(("127.", "169.254.", "0.")) or any(ip == x[1] for x in found):
            return
        if iface and skip.match(iface):
            return
        found.append((iface or "?", ip))

    out = _run(["ip", "-4", "-o", "addr"])
    for m in re.finditer(r"^\d+:\s+(\S+)\s+inet\s+(\d+\.\d+\.\d+\.\d+)", out, re.M):
        add(m.group(1), m.group(2))
    if not found:
        out = _run(["ifconfig"])
        iface = None
        for ln in out.splitlines():
            if ln and not ln[0].isspace():
                iface = re.split(r"[:\s]", ln, maxsplit=1)[0]
            m = re.search(r"inet\s+(?:addr:)?(\d+\.\d+\.\d+\.\d+)", ln)
            if m:
                add(iface, m.group(1))
    if not found:
        for target in ("192.168.43.255", "10.255.255.255", "8.8.8.8"):
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.connect((target, 1))
                add("?", s.getsockname()[0])
                s.close()
            except Exception:
                pass
        try:
            add("?", socket.gethostbyname(socket.gethostname()))
        except Exception:
            pass
    return found


def print_qr(text):
    try:
        import qrcode  # tùy chọn: pip install qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(text)
        qr.make(fit=True)
        qr.print_ascii(invert=True)
    except Exception:
        pass


# ───────────────────────────── WebSocket tối giản ─────────────────────────────
class WS:
    MAX = 256 * 1024

    def __init__(self, reader, writer):
        self.r, self.w = reader, writer
        self.closed = False
        self.last_rx = time.time()

    async def _frame(self, op, payload=b""):
        if self.closed:
            return
        n = len(payload)
        if n < 126:
            head = bytes([0x80 | op, n])
        elif n < 65536:
            head = bytes([0x80 | op, 126]) + n.to_bytes(2, "big")
        else:
            head = bytes([0x80 | op, 127]) + n.to_bytes(8, "big")
        try:
            self.w.write(head + payload)
            await self.w.drain()
        except Exception:
            self.closed = True

    async def send(self, obj):
        await self._frame(0x1, json.dumps(obj, separators=(",", ":")).encode("utf-8"))

    async def close(self):
        if not self.closed:
            await self._frame(0x8, b"\x03\xe8")
            self.closed = True
        try:
            self.w.close()
        except Exception:
            pass

    async def recv(self):
        """Nhận 1 tin nhắn văn bản; trả None khi kết nối đóng."""
        msg = b""
        while True:
            try:
                b1, b2 = await self.r.readexactly(2)
                n = b2 & 0x7F
                if n == 126:
                    n = int.from_bytes(await self.r.readexactly(2), "big")
                elif n == 127:
                    n = int.from_bytes(await self.r.readexactly(8), "big")
                mask = await self.r.readexactly(4) if b2 & 0x80 else None
                if n > self.MAX:
                    return None
                data = await self.r.readexactly(n) if n else b""
            except (asyncio.IncompleteReadError, ConnectionError, OSError):
                return None
            self.last_rx = time.time()
            if mask and n:
                key = (mask * (n // 4 + 1))[:n]
                data = (int.from_bytes(data, "big") ^ int.from_bytes(key, "big")).to_bytes(n, "big")
            op = b1 & 0x0F
            if op == 0x8:
                await self._frame(0x8, data[:2])
                return None
            if op == 0x9:
                await self._frame(0xA, data)
                continue
            if op == 0xA:
                continue
            msg += data
            if len(msg) > self.MAX:
                return None
            if b1 & 0x80:
                try:
                    return msg.decode("utf-8")
                except UnicodeDecodeError:
                    return None

    async def pinger(self):
        try:
            while not self.closed:
                await asyncio.sleep(20)
                if time.time() - self.last_rx > 75:
                    await self.close()
                    return
                await self._frame(0x9, b"")
        except asyncio.CancelledError:
            pass


# ───────────────────────────── Hub: trạng thái + chuyển tiếp tín hiệu ─────────────────────────────
class Hub:
    def __init__(self, args):
        self.args = args
        self.admin = None
        self.viewers = {}   # id -> WS
        self.vip = {}       # id -> ip
        self.seq = 1
        self.state = {"live": False, "mic": True}

    def ice_servers(self):
        out = []
        if self.args.stun:
            out.append({"urls": self.args.stun})
        if self.args.turn:
            out.append({"urls": self.args.turn, "username": self.args.turn_user or "",
                        "credential": self.args.turn_pass or ""})
        return out

    def links(self):
        port = self.args.port
        return [{"iface": i, "url": "http://%s:%d/" % (ip, port)} for i, ip in local_ips()]

    async def send_info(self):
        if self.admin and not self.admin.closed:
            await self.admin.send({
                "type": "info", "links": self.links(), "pin": bool(self.args.pin),
                "maxViewers": self.args.max_viewers, "iceServers": self.ice_servers(),
                "title": self.args.title,
            })

    async def push_viewers(self):
        if self.admin and not self.admin.closed:
            await self.admin.send({"type": "viewers",
                                   "list": [{"id": k, "ip": self.vip.get(k, "?")} for k in self.viewers]})

    async def to_viewers(self, obj):
        for w in list(self.viewers.values()):
            await w.send(obj)

    # --- người quay (trang /admin) ---
    async def run_admin(self, ws):
        if self.admin and not self.admin.closed:
            await self.admin.close()
        self.admin = ws
        print("🎛️  Trang điều khiển đã kết nối.")
        await self.send_info()
        await self.push_viewers()
        ping = asyncio.create_task(ws.pinger())
        try:
            while True:
                txt = await ws.recv()
                if txt is None:
                    break
                try:
                    m = json.loads(txt)
                except ValueError:
                    continue
                if not isinstance(m, dict):
                    continue
                t = m.get("type")
                if t in ("offer", "ice"):
                    v = self.viewers.get(m.get("to"))
                    if v:
                        await v.send({"type": t, "sdp": m.get("sdp"), "candidate": m.get("candidate")})
                elif t == "state":
                    self.state = {"live": bool(m.get("live")), "mic": bool(m.get("mic", True))}
                    await self.to_viewers({"type": "state", **self.state})
                    print("📡 %s | mic %s" % ("ĐANG PHÁT" if self.state["live"] else "đã tắt phát",
                                              "bật" if self.state["mic"] else "tắt"))
                elif t == "links":
                    await self.send_info()
                elif t == "kick":
                    await self.kick(m.get("id"))
        finally:
            ping.cancel()
            if self.admin is ws:
                self.admin = None
                self.state = {"live": False, "mic": True}
                await self.to_viewers({"type": "state", **self.state})
                print("🎛️  Trang điều khiển đã ngắt.")
            await ws.close()

    # --- người xem ---
    async def run_viewer(self, ws, pin, peer):
        if self.args.pin and not secrets.compare_digest(pin.encode(), self.args.pin.encode()):
            await ws.send({"type": "denied", "reason": "pin"})
            await ws.close()
            return
        if len(self.viewers) >= self.args.max_viewers:
            await ws.send({"type": "denied", "reason": "full"})
            await ws.close()
            return
        vid = "v%d" % self.seq
        self.seq += 1
        self.viewers[vid] = ws
        self.vip[vid] = peer
        print("👤 %s (%s) vào xem - hiện có %d người" % (vid, peer, len(self.viewers)))
        await ws.send({"type": "hello", "id": vid, "state": self.state})
        await self.push_viewers()
        ping = asyncio.create_task(ws.pinger())
        try:
            while True:
                txt = await ws.recv()
                if txt is None:
                    break
                try:
                    m = json.loads(txt)
                except ValueError:
                    continue
                if isinstance(m, dict) and m.get("type") in ("answer", "ice"):
                    if self.admin and not self.admin.closed:
                        await self.admin.send({"type": m["type"], "from": vid,
                                               "sdp": m.get("sdp"), "candidate": m.get("candidate")})
        finally:
            ping.cancel()
            self.viewers.pop(vid, None)
            self.vip.pop(vid, None)
            await ws.close()
            print("👤 %s đã rời - còn %d người" % (vid, len(self.viewers)))
            await self.push_viewers()

    async def kick(self, vid):
        targets = list(self.viewers) if vid == "all" else [vid]
        n = 0
        for k in targets:
            w = self.viewers.get(k)
            if w:
                await w.send({"type": "kicked"})
                await w.close()
                n += 1
        return n

    # --- lệnh gõ trong Termux ---
    async def send_admin(self, obj):
        if self.admin and not self.admin.closed:
            await self.admin.send(obj)
            return True
        print("⚠️  Chưa mở trang điều khiển. Mở Chrome → http://localhost:%d/admin" % self.args.port)
        return False

    def print_links(self, qr=True):
        ls = self.links()
        if not ls:
            print("   (chưa thấy IP nào - hãy kết nối Wi-Fi hoặc bật hotspot rồi gõ: link)")
        for l in ls:
            print("   %s   (%s)" % (l["url"], l["iface"]))
        if qr and ls:
            print_qr(ls[0]["url"])

    async def handle_cmd(self, line):
        p = line.strip().split()
        if not p:
            return
        c = p[0].lower()
        a = p[1].lower() if len(p) > 1 else None
        yes = ("on", "bat", "bật", "1")
        no = ("off", "tat", "tắt", "0")
        if c in ("help", "h", "?"):
            print(HELP_TEXT)
        elif c == "cam" and a in yes + no:
            if await self.send_admin({"type": "cmd", "cmd": "cam", "value": a in yes}):
                print("→ đã gửi lệnh camera", "BẬT" if a in yes else "TẮT")
        elif c == "mic" and a in yes + no:
            if await self.send_admin({"type": "cmd", "cmd": "mic", "value": a in yes}):
                print("→ đã gửi lệnh mic", "BẬT" if a in yes else "TẮT")
        elif c in ("mute", "unmute"):
            if await self.send_admin({"type": "cmd", "cmd": "mic", "value": c == "unmute"}):
                print("→ đã gửi lệnh", c)
        elif c == "switch":
            if await self.send_admin({"type": "cmd", "cmd": "switch"}):
                print("→ đã gửi lệnh đổi camera")
        elif c == "torch":
            val = None if a is None else (a in yes)
            if await self.send_admin({"type": "cmd", "cmd": "torch", "value": val}):
                print("→ đã gửi lệnh đèn pin")
        elif c == "quality" and a in ("360", "480", "720", "1080"):
            if await self.send_admin({"type": "cmd", "cmd": "quality", "value": int(a)}):
                print("→ đã gửi lệnh đổi chất lượng", a + "p")
        elif c in ("rotate", "rot"):
            if a is None or a in ("right", "phai", "phải", "r"):
                val = "right"
            elif a in ("left", "trai", "trái", "l"):
                val = "left"
            elif a in ("0", "90", "180", "270"):
                val = int(a)
            else:
                print("Dùng: rotate [0|90|180|270|left|right]")
                return
            if await self.send_admin({"type": "cmd", "cmd": "rotate", "value": val}):
                print("→ đã gửi lệnh xoay khung hình")
        elif c == "ratio" and a in ("auto", "goc", "gốc", "16:9", "9:16", "4:3", "3:4", "1:1"):
            val = "auto" if a in ("auto", "goc", "gốc") else a
            if await self.send_admin({"type": "cmd", "cmd": "ratio", "value": val}):
                print("→ đã gửi lệnh đổi tỉ lệ khung hình", val)
        elif c == "focus" and a:
            if a in ("auto", "tudong"):
                val = "auto"
            else:
                try:
                    val = max(0.0, min(100.0, float(a)))
                except ValueError:
                    print("Dùng: focus auto | focus 0-100")
                    return
            if await self.send_admin({"type": "cmd", "cmd": "focus", "value": val}):
                print("→ đã gửi lệnh lấy nét", val)
        elif c == "status":
            print("Trang điều khiển: %s | Phát: %s | Mic: %s | Người xem: %d/%d | PIN: %s" % (
                "đã mở" if self.admin and not self.admin.closed else "CHƯA mở",
                "có" if self.state["live"] else "không",
                "bật" if self.state["mic"] else "tắt",
                len(self.viewers), self.args.max_viewers, "có" if self.args.pin else "không"))
        elif c == "viewers":
            if not self.viewers:
                print("Chưa có ai xem.")
            for k in self.viewers:
                print("  %s  %s" % (k, self.vip.get(k, "?")))
        elif c == "kick" and a:
            n = await self.kick(p[1])
            print("Đã mời ra %d người." % n)
        elif c in ("link", "links", "qr"):
            self.print_links()
        elif c in ("quit", "exit", "q"):
            os.kill(os.getpid(), signal.SIGINT)
        else:
            print("Lệnh không hợp lệ. Gõ help để xem danh sách.")


# ───────────────────────────── HTTP ─────────────────────────────
async def respond(writer, status, body, ctype="text/plain; charset=utf-8", head_only=False):
    if isinstance(body, str):
        body = body.encode("utf-8")
    reason = {200: "OK", 400: "Bad Request", 403: "Forbidden", 404: "Not Found", 405: "Method Not Allowed"}.get(status, "OK")
    head = ("HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\nCache-Control: no-store\r\n"
            "X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n") % (status, reason, ctype, len(body))
    writer.write(head.encode("latin-1") + (b"" if head_only else body))
    await writer.drain()


def is_local(peer, headers):
    if any(h in headers for h in ("x-forwarded-for", "forwarded", "cf-connecting-ip", "x-real-ip")):
        return False
    return peer in ("127.0.0.1", "::1", "::ffff:127.0.0.1")


def origin_ok(headers):
    origin = headers.get("origin")
    if not origin:
        return True
    host = urllib.parse.urlparse(origin).hostname
    return host in ("localhost", "127.0.0.1", "::1")


async def handle(hub, reader, writer):
    try:
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 15)
        except Exception:
            return
        lines = raw.decode("latin-1").split("\r\n")
        try:
            method, target, _ = lines[0].split(" ", 2)
        except ValueError:
            return
        headers = {}
        for ln in lines[1:]:
            if ":" in ln:
                k, v = ln.split(":", 1)
                headers[k.strip().lower()] = v.strip()
        path, _, query = target.partition("?")
        qs = urllib.parse.parse_qs(query)
        peer = (writer.get_extra_info("peername") or ("?",))[0]
        local = is_local(peer, headers)
        head_only = method == "HEAD"

        if headers.get("upgrade", "").lower() == "websocket" and path in ("/ws", "/ws/admin"):
            key = headers.get("sec-websocket-key")
            if not key:
                await respond(writer, 400, "Bad request")
                return
            if path == "/ws/admin" and not (local and origin_ok(headers)):
                await respond(writer, 403, "Forbidden")
                return
            accept = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
            writer.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                          "Sec-WebSocket-Accept: %s\r\n\r\n" % accept).encode())
            await writer.drain()
            ws = WS(reader, writer)
            if path == "/ws/admin":
                await hub.run_admin(ws)
            else:
                await hub.run_viewer(ws, qs.get("pin", [""])[0], peer)
            return

        if method not in ("GET", "HEAD"):
            await respond(writer, 405, "Method not allowed")
        elif path == "/":
            await respond(writer, 200, VIEWER_HTML, "text/html; charset=utf-8", head_only)
        elif path == "/admin":
            if local:
                await respond(writer, 200, ADMIN_HTML, "text/html; charset=utf-8", head_only)
            else:
                await respond(writer, 403, "Trang điều khiển chỉ mở được trên chính điện thoại đang chạy Termux, "
                                           "tại địa chỉ http://localhost:%d/admin" % hub.args.port)
        elif path == "/config":
            body = json.dumps({"title": hub.args.title, "iceServers": hub.ice_servers(), "pin": bool(hub.args.pin)})
            await respond(writer, 200, body, "application/json; charset=utf-8", head_only)
        elif path == "/favicon.ico":
            await respond(writer, 404, "")
        else:
            await respond(writer, 404, "Không tìm thấy trang")
    except Exception as e:  # không để lỗi của 1 kết nối làm sập server
        print("⚠️  lỗi kết nối:", repr(e))
    finally:
        try:
            writer.close()
        except Exception:
            pass


# ───────────────────────────── Khởi động ─────────────────────────────
def start_cli(hub, loop):
    def reader():
        while True:
            try:
                line = sys.stdin.readline()
            except Exception:
                return
            if not line:
                return
            asyncio.run_coroutine_threadsafe(hub.handle_cmd(line), loop)
    threading.Thread(target=reader, daemon=True).start()


async def main():
    ap = argparse.ArgumentParser(description="IPCam Lite - phát camera điện thoại qua trình duyệt")
    ap.add_argument("--host", default="0.0.0.0", help="địa chỉ lắng nghe (mặc định 0.0.0.0)")
    ap.add_argument("--port", type=int, default=8080, help="cổng (mặc định 8080)")
    ap.add_argument("--pin", default="", help="mã PIN bắt buộc với người xem (để trống = không cần)")
    ap.add_argument("--max-viewers", type=int, default=6, help="số người xem tối đa (mặc định 6)")
    ap.add_argument("--title", default="Xem trực tiếp", help="tiêu đề trang người xem")
    ap.add_argument("--stun", default="", help="máy chủ STUN, ví dụ stun:stun.l.google.com:19302 (chỉ cần khi xem qua Internet)")
    ap.add_argument("--turn", default="", help="máy chủ TURN, ví dụ turn:ten-may:3478 (chỉ cần khi xem qua Internet)")
    ap.add_argument("--turn-user", default="")
    ap.add_argument("--turn-pass", default="")
    args = ap.parse_args()

    hub = Hub(args)
    loop = asyncio.get_running_loop()
    try:
        server = await asyncio.start_server(lambda r, w: handle(hub, r, w), args.host, args.port, reuse_address=True)
    except OSError as e:
        print("❌ Không mở được cổng %d (%s). Thử: python ipcam.py --port %d" % (args.port, e.strerror, args.port + 1))
        return

    print("=" * 56)
    print("  IPCam Lite đang chạy - cổng %d" % args.port)
    print("=" * 56)
    print("▶ NGƯỜI QUAY (mở bằng Chrome trên chính điện thoại này):")
    print("   http://localhost:%d/admin" % args.port)
    print("▶ NGƯỜI XEM (cùng Wi-Fi hoặc hotspot của điện thoại này):")
    hub.print_links()
    if args.pin:
        print("▶ Mã PIN cho người xem: %s" % args.pin)
    print("\nGõ help để xem các lệnh điều khiển. Nhấn Ctrl+C để dừng.\n")
    start_cli(hub, loop)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\nĐã dừng.")
