"""Interactive local web tool to match and embed OGG cover art."""

import base64
import hashlib
import io
import json
import mimetypes
import os
import re
import sys
import unicodedata
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse

from mutagen.flac import Picture
from mutagen.oggvorbis import OggVorbis
from PIL import Image

DEFAULT_MUSIC_DIR = r"D:\Drive\LunarTune music data"
JACKET_SUBDIR = "ジャケット"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8765
FRONT_COVER_TYPE = 3
COLOR_DEPTH = 24
SKIP_FILES = {"albumdefault.png"}


def normalize_key(text: str) -> str:
    """Normalize text for loose similarity ranking."""
    s = unicodedata.normalize("NFKC", text or "").lower()
    return re.sub(r"[\s_\-/:*?\"<>|\\.,!！?？'`~～・·。、()（）\[\]【】]+", "", s)


def file_md5(path: str) -> str:
    """Compute MD5 hex digest of a file."""
    with open(path, "rb") as f:
        return hashlib.md5(f.read()).hexdigest()


def scan_library(music_dir: str) -> dict:
    """Scan OGG tracks without art and deduplicated jacket images."""
    jacket_dir = os.path.join(music_dir, JACKET_SUBDIR)
    unmatched = []
    embedded_hashes = set()
    total_ogg = 0

    for fname in sorted(os.listdir(music_dir)):
        if not fname.lower().endswith(".ogg"):
            continue
        fpath = os.path.join(music_dir, fname)
        if not os.path.isfile(fpath):
            continue
        total_ogg += 1
        try:
            audio = OggVorbis(fpath)
            tags = audio.tags or {}
        except Exception:
            continue

        pics = tags.get("metadata_block_picture")
        if pics:
            try:
                pic = Picture(base64.b64decode(pics[0]))
                embedded_hashes.add(hashlib.md5(pic.data).hexdigest())
            except Exception:
                pass
            continue

        unmatched.append({
            "file": fname,
            "title": (tags.get("title") or [os.path.splitext(fname)[0]])[0],
            "artist": (tags.get("artist") or [""])[0],
            "album": (tags.get("album") or [""])[0],
        })

    groups = {}
    if os.path.isdir(jacket_dir):
        for jf in sorted(os.listdir(jacket_dir)):
            low = jf.lower()
            if low in SKIP_FILES or not low.endswith((".jpg", ".jpeg", ".png")):
                continue
            m = re.match(r"^(.*)_([04])\.jpg$", jf, re.I)
            if m:
                groups.setdefault(m.group(1), {})[int(m.group(2))] = jf
            else:
                groups.setdefault(jf, {})[9] = jf

    jackets = []
    seen_hash = set()
    for stem, qmap in groups.items():
        chosen = qmap.get(4) or qmap.get(0) or qmap.get(9)
        jpath = os.path.join(jacket_dir, chosen)
        h = file_md5(jpath)
        if h in seen_hash:
            continue
        seen_hash.add(h)
        jackets.append({
            "file": chosen,
            "stem": stem,
            "used": h in embedded_hashes,
            "key": normalize_key(stem),
        })

    return {
        "total_ogg": total_ogg,
        "unmatched": unmatched,
        "jackets": jackets,
    }


def embed_cover(music_dir: str, track_files: list, jacket_file: str) -> dict:
    """Embed a jacket image into one or more OGG files."""
    jpath = os.path.join(music_dir, JACKET_SUBDIR, jacket_file)
    if not os.path.isfile(jpath):
        return {"ok": False, "error": f"Jacket not found: {jacket_file}"}

    with open(jpath, "rb") as f:
        raw = f.read()
    im = Image.open(io.BytesIO(raw))
    w, h = im.size
    fmt = (im.format or "JPEG").upper()
    mime = "image/png" if fmt == "PNG" else "image/jpeg"

    pic = Picture()
    pic.data = raw
    pic.type = FRONT_COVER_TYPE
    pic.mime = mime
    pic.desc = "Front Cover"
    pic.width = w
    pic.height = h
    pic.depth = COLOR_DEPTH
    encoded = base64.b64encode(pic.write()).decode("ascii")

    updated = []
    errors = []
    for tf in track_files:
        tpath = os.path.join(music_dir, tf)
        if not os.path.isfile(tpath):
            errors.append(f"Missing: {tf}")
            continue
        try:
            audio = OggVorbis(tpath)
            audio["metadata_block_picture"] = [encoded]
            audio.save()
            updated.append(tf)
        except Exception as exc:
            errors.append(f"{tf}: {exc}")

    return {"ok": len(errors) == 0, "updated": updated, "errors": errors}


HTML_PAGE = """<!DOCTYPE html>
<html lang="ja">
<head>
<meta charset="utf-8">
<title>LunarTune Jacket Matcher</title>
<style>
  * { box-sizing: border-box; }
  body { margin: 0; font-family: system-ui, sans-serif; background: #121318; color: #e8eaed; }
  header { display: flex; align-items: center; gap: 16px; padding: 12px 20px; background: #1b1d24; border-bottom: 1px solid #2b2f3a; position: sticky; top: 0; z-index: 10; }
  header h1 { margin: 0; font-size: 16px; font-weight: 600; }
  .stats { font-size: 13px; color: #9aa0a6; }
  .tabs { display: flex; gap: 8px; margin-left: auto; }
  button { background: #2a2e39; color: #e8eaed; border: 1px solid #3c4252; border-radius: 6px; padding: 7px 14px; cursor: pointer; font-size: 13px; }
  button:hover { background: #363b49; }
  button.primary { background: #3b82f6; border-color: #3b82f6; color: #fff; font-weight: 600; }
  button.primary:hover { background: #2563eb; }
  button.active { background: #3b82f6; border-color: #3b82f6; color: #fff; }
  main { display: grid; grid-template-columns: 380px 1fr; height: calc(100vh - 53px); }
  .pane { overflow-y: auto; padding: 14px; }
  .left { border-right: 1px solid #2b2f3a; background: #16181f; }
  .search { width: 100%; padding: 8px 10px; border-radius: 6px; border: 1px solid #3c4252; background: #121318; color: #e8eaed; margin-bottom: 10px; font-size: 13px; }
  .item { padding: 10px; border-radius: 8px; border: 1px solid transparent; cursor: pointer; margin-bottom: 6px; background: #1e212b; }
  .item:hover { border-color: #3c4252; }
  .item.selected { border-color: #3b82f6; background: #1e293b; }
  .item-title { font-size: 14px; font-weight: 600; word-break: break-all; }
  .item-sub { font-size: 12px; color: #9aa0a6; margin-top: 3px; word-break: break-all; }
  .toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin-bottom: 12px; }
  .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(155px, 1fr)); gap: 10px; }
  .card { background: #1e212b; border: 2px solid transparent; border-radius: 8px; padding: 8px; cursor: pointer; display: flex; flex-direction: column; }
  .card:hover { border-color: #4b5563; }
  .card.selected { border-color: #3b82f6; background: #1e293b; }
  .card img { width: 100%; aspect-ratio: 1; object-fit: cover; border-radius: 4px; background: #0d0e12; }
  .card-name { font-size: 11px; color: #cbd5e1; margin-top: 6px; word-break: break-all; line-height: 1.3; }
  .badge { display: inline-block; font-size: 10px; padding: 1px 6px; border-radius: 4px; background: #334155; color: #93c5fd; margin-top: 4px; align-self: flex-start; }
  .preview-box { background: #1b1d24; border: 1px solid #2b2f3a; border-radius: 8px; padding: 12px; margin-bottom: 12px; }
  .preview-row { display: flex; gap: 14px; align-items: center; }
  .preview-img { width: 160px; height: 160px; object-fit: cover; border-radius: 6px; background: #0d0e12; }
  audio { width: 100%; height: 34px; margin-top: 8px; }
  .toast { position: fixed; bottom: 18px; right: 18px; background: #10b981; color: #052e16; font-weight: 600; padding: 10px 16px; border-radius: 8px; display: none; z-index: 20; }
  label.chk { display: flex; align-items: center; gap: 6px; font-size: 13px; color: #cbd5e1; cursor: pointer; }
</style>
</head>
<body>
<header>
  <h1>LunarTune Jacket Matcher</h1>
  <div class="stats" id="stats">Loading...</div>
  <div class="tabs">
    <button id="tab-track" class="active" onclick="setMode('track')">曲 → ジャケット</button>
    <button id="tab-jacket" onclick="setMode('jacket')">ジャケット → 曲</button>
  </div>
</header>
<main>
  <div class="pane left" id="left-pane"></div>
  <div class="pane right" id="right-pane"></div>
</main>
<div class="toast" id="toast"></div>

<script>
let state = { total_ogg: 0, unmatched: [], jackets: [] };
let mode = 'track';
let selectedTrack = null;
let selectedJacket = null;
let checkedTracks = new Set();
let showAllJackets = false;
let jacketFilter = '';
let trackFilter = '';
let skippedJackets = new Set();

function norm(s) {
  return (s || '').normalize('NFKC').toLowerCase().replace(/[\\s_\\-/:*?"<>|\\\\.,!！?？'`~～・·。、()（）\\[\\]【】]+/g, '');
}

function scoreJacket(track, j) {
  let sc = 0;
  const al = norm(track.album);
  const ar = norm(track.artist);
  const ti = norm(track.title);
  if (al.length >= 2 && j.key.includes(al)) sc += 100;
  if (ar.length >= 2 && j.key.includes(ar)) sc += 50;
  if (ti.length >= 2 && j.key.includes(ti)) sc += 40;
  if (!j.used) sc += 5;
  return sc;
}

function toast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.style.display = 'block';
  setTimeout(() => { el.style.display = 'none'; }, 2400);
}

async function loadState() {
  const res = await fetch('/api/state');
  state = await res.json();
  const unusedCount = state.jackets.filter(j => !j.used).length;
  document.getElementById('stats').textContent =
    `未設定: ${state.unmatched.length}曲 / 全${state.total_ogg}曲 ｜ 未使用ジャケット: ${unusedCount}枚 (全${state.jackets.length}枚)`;
  if (mode === 'track') {
    if (!selectedTrack || !state.unmatched.find(t => t.file === selectedTrack.file)) {
      selectedTrack = state.unmatched[0] || null;
      selectedJacket = null;
    }
  } else {
    const pool = getJacketPool();
    if (!selectedJacket || !pool.find(j => j.file === selectedJacket.file)) {
      selectedJacket = pool[0] || null;
      checkedTracks.clear();
    }
  }
  render();
}

function getJacketPool() {
  return state.jackets.filter(j => (showAllJackets || !j.used) && !skippedJackets.has(j.file));
}

function setMode(m) {
  mode = m;
  document.getElementById('tab-track').className = m === 'track' ? 'active' : '';
  document.getElementById('tab-jacket').className = m === 'jacket' ? 'active' : '';
  selectedJacket = null;
  checkedTracks.clear();
  if (m === 'track' && !selectedTrack) selectedTrack = state.unmatched[0] || null;
  if (m === 'jacket') selectedJacket = getJacketPool()[0] || null;
  render();
}

async function embedSelected(trackFiles, jacketFile) {
  if (!trackFiles.length || !jacketFile) return;
  const res = await fetch('/api/embed', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ tracks: trackFiles, jacket: jacketFile })
  });
  const data = await res.json();
  if (data.ok) {
    toast(`${data.updated.length}曲にジャケットを埋め込みました`);
    checkedTracks.clear();
    selectedJacket = null;
    await loadState();
  } else {
    alert('エラー: ' + (data.error || (data.errors || []).join('\\n')));
  }
}

function render() {
  if (mode === 'track') renderTrackMode();
  else renderJacketMode();
}

function renderTrackMode() {
  const left = document.getElementById('left-pane');
  const right = document.getElementById('right-pane');

  const qT = trackFilter.toLowerCase();
  const filteredTracks = state.unmatched.filter(t =>
    !qT || (t.title + ' ' + t.artist + ' ' + t.album + ' ' + t.file).toLowerCase().includes(qT)
  );

  left.innerHTML = `<input class="search" placeholder="未設定曲を絞り込み..." value="${escapeHtml(trackFilter)}" oninput="trackFilter=this.value;renderTrackMode()">` +
    filteredTracks.map(t => `
      <div class="item ${selectedTrack && selectedTrack.file === t.file ? 'selected' : ''}" onclick="selectTrack('${escapeAttr(t.file)}')">
        <div class="item-title">${escapeHtml(t.title)}</div>
        <div class="item-sub">${escapeHtml(t.artist || '(アーティストなし)')} ${t.album ? '· ' + escapeHtml(t.album) : ''}</div>
      </div>
    `).join('');

  if (!selectedTrack) {
    right.innerHTML = '<div class="preview-box">未設定の曲はありません！すべて完了しました。</div>';
    return;
  }

  let pool = state.jackets.filter(j => showAllJackets || !j.used);
  const qJ = jacketFilter.toLowerCase();
  if (qJ) pool = pool.filter(j => j.stem.toLowerCase().includes(qJ));
  pool = pool.slice().sort((a, b) => scoreJacket(selectedTrack, b) - scoreJacket(selectedTrack, a));

  right.innerHTML = `
    <div class="preview-box">
      <div class="item-title">${escapeHtml(selectedTrack.title)}</div>
      <div class="item-sub">Artist: ${escapeHtml(selectedTrack.artist || '-')} ｜ Album: ${escapeHtml(selectedTrack.album || '-')} ｜ File: ${escapeHtml(selectedTrack.file)}</div>
      <audio controls preload="none" src="/audio/${encodeURIComponent(selectedTrack.file)}"></audio>
    </div>
    <div class="toolbar">
      <input class="search" style="flex:1;margin:0" placeholder="ジャケット名で検索..." value="${escapeHtml(jacketFilter)}" oninput="jacketFilter=this.value;renderTrackMode()">
      <label class="chk"><input type="checkbox" ${showAllJackets ? 'checked' : ''} onchange="showAllJackets=this.checked;renderTrackMode()"> 使用済みも含む</label>
      <button class="primary" ${selectedJacket ? '' : 'disabled'} onclick="embedSelected([selectedTrack.file], selectedJacket.file)">このジャケットを埋め込む</button>
    </div>
    <div class="grid">
      ${pool.slice(0, 120).map(j => `
        <div class="card ${selectedJacket && selectedJacket.file === j.file ? 'selected' : ''}" onclick="selectJacket('${escapeAttr(j.file)}')" ondblclick="embedSelected([selectedTrack.file], '${escapeAttr(j.file)}')">
          <img loading="lazy" src="/jacket/${encodeURIComponent(j.file)}">
          <div class="card-name">${escapeHtml(j.stem)}</div>
          ${j.used ? '<span class="badge">使用済</span>' : ''}
        </div>
      `).join('')}
    </div>
  `;
}

function renderJacketMode() {
  const left = document.getElementById('left-pane');
  const right = document.getElementById('right-pane');

  let pool = getJacketPool();
  const qJ = jacketFilter.toLowerCase();
  if (qJ) pool = pool.filter(j => j.stem.toLowerCase().includes(qJ));

  left.innerHTML = `
    <div class="toolbar" style="margin-bottom:8px">
      <input class="search" style="flex:1;margin:0" placeholder="ジャケット検索..." value="${escapeHtml(jacketFilter)}" oninput="jacketFilter=this.value;renderJacketMode()">
      <label class="chk"><input type="checkbox" ${showAllJackets ? 'checked' : ''} onchange="showAllJackets=this.checked;renderJacketMode()"> 全て</label>
    </div>
    <div class="grid" style="grid-template-columns: repeat(2, 1fr);">
      ${pool.slice(0, 120).map(j => `
        <div class="card ${selectedJacket && selectedJacket.file === j.file ? 'selected' : ''}" onclick="selectJacketInMode('${escapeAttr(j.file)}')">
          <img loading="lazy" src="/jacket/${encodeURIComponent(j.file)}">
          <div class="card-name">${escapeHtml(j.stem)}</div>
        </div>
      `).join('')}
    </div>
  `;

  if (!selectedJacket) {
    right.innerHTML = '<div class="preview-box">表示するジャケットがありません。</div>';
    return;
  }

  const qT = trackFilter.toLowerCase();
  const tracks = state.unmatched
    .filter(t => !qT || (t.title + ' ' + t.artist + ' ' + t.album + ' ' + t.file).toLowerCase().includes(qT))
    .slice()
    .sort((a, b) => scoreJacket(b, selectedJacket) - scoreJacket(a, selectedJacket));

  right.innerHTML = `
    <div class="preview-box">
      <div class="preview-row">
        <img class="preview-img" src="/jacket/${encodeURIComponent(selectedJacket.file)}">
        <div style="flex:1">
          <div class="item-title">${escapeHtml(selectedJacket.stem)}</div>
          <div class="item-sub" style="margin:6px 0 12px">チェックした曲へこのジャケットを埋め込みます（複数選択可）</div>
          <div style="display:flex;gap:8px;flex-wrap:wrap">
            <button class="primary" ${checkedTracks.size ? '' : 'disabled'} onclick="embedSelected(Array.from(checkedTracks), selectedJacket.file)">選択した ${checkedTracks.size} 曲に埋め込む</button>
            <button onclick="skipCurrentJacket()">不要なのでスキップ</button>
          </div>
        </div>
      </div>
    </div>
    <input class="search" placeholder="未設定曲を絞り込み..." value="${escapeHtml(trackFilter)}" oninput="trackFilter=this.value;renderJacketMode()">
    ${tracks.map(t => `
      <div class="item ${checkedTracks.has(t.file) ? 'selected' : ''}" onclick="toggleCheck('${escapeAttr(t.file)}')">
        <label class="chk" style="pointer-events:none">
          <input type="checkbox" ${checkedTracks.has(t.file) ? 'checked' : ''}>
          <div>
            <div class="item-title">${escapeHtml(t.title)}</div>
            <div class="item-sub">${escapeHtml(t.artist || '-')} ${t.album ? '· ' + escapeHtml(t.album) : ''}</div>
          </div>
        </label>
      </div>
    `).join('')}
  `;
}

function selectTrack(file) {
  selectedTrack = state.unmatched.find(t => t.file === file) || null;
  selectedJacket = null;
  renderTrackMode();
}

function selectJacket(file) {
  selectedJacket = state.jackets.find(j => j.file === file) || null;
  renderTrackMode();
}

function selectJacketInMode(file) {
  selectedJacket = state.jackets.find(j => j.file === file) || null;
  checkedTracks.clear();
  renderJacketMode();
}

function toggleCheck(file) {
  if (checkedTracks.has(file)) checkedTracks.delete(file);
  else checkedTracks.add(file);
  renderJacketMode();
}

function skipCurrentJacket() {
  if (!selectedJacket) return;
  skippedJackets.add(selectedJacket.file);
  selectedJacket = getJacketPool()[0] || null;
  checkedTracks.clear();
  renderJacketMode();
}

function escapeHtml(s) {
  return String(s || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}
function escapeAttr(s) {
  return escapeHtml(s).replace(/'/g, '&#39;');
}

loadState();
</script>
</body>
</html>
"""


def build_handler(music_dir: str):
    """Create HTTP handler bound to the target music directory."""
    jacket_dir = os.path.join(music_dir, JACKET_SUBDIR)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def send_json(self, code: int, payload: dict):
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def send_file(self, base_dir: str, rel_name: str):
            name = os.path.basename(unquote(rel_name))
            fpath = os.path.join(base_dir, name)
            if not os.path.isfile(fpath):
                self.send_error(404)
                return
            ctype, _ = mimetypes.guess_type(fpath)
            with open(fpath, "rb") as f:
                data = f.read()
            self.send_response(200)
            self.send_header("Content-Type", ctype or "application/octet-stream")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            path = urlparse(self.path).path
            if path == "/":
                body = HTML_PAGE.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if path == "/api/state":
                self.send_json(200, scan_library(music_dir))
                return
            if path.startswith("/jacket/"):
                self.send_file(jacket_dir, path[len("/jacket/"):])
                return
            if path.startswith("/audio/"):
                self.send_file(music_dir, path[len("/audio/"):])
                return
            self.send_error(404)

        def do_POST(self):
            path = urlparse(self.path).path
            if path != "/api/embed":
                self.send_error(404)
                return
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            res = embed_cover(
                music_dir,
                body.get("tracks") or [],
                body.get("jacket") or "",
            )
            self.send_json(200 if res.get("ok") else 400, res)

    return Handler


def main():
    music_dir = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_MUSIC_DIR
    port = int(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_PORT
    server = ThreadingHTTPServer((DEFAULT_HOST, port), build_handler(music_dir))
    print(f"Jacket Matcher running at http://{DEFAULT_HOST}:{port}/", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
