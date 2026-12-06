"""Interactive local web tool to audit, search, and embed OGG cover art.

Syncs both the OGG embedded picture (500x500) and the ジャケット folder
(*_4.jpg 500x500 and *_0.jpg 150x150) in one click.
"""

import base64
import hashlib
import io
import json
import mimetypes
import os
import re
import sys
import unicodedata
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlparse

from mutagen.flac import Picture
from mutagen.oggvorbis import OggVorbis
from PIL import Image, ImageOps

DEFAULT_MUSIC_DIR = r"D:\Drive\My digital record\LunarTune music data"
JACKET_SUBDIR = "ジャケット"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8765

FRONT_COVER_TYPE = 3
COLOR_DEPTH = 24
LOW_RES_THRESHOLD_PX = 300
LARGE_COVER_SIZE = 500
SMALL_COVER_SIZE = 150
LARGE_JPEG_QUALITY = 92
SMALL_JPEG_QUALITY = 84
SKIP_FILES = {"albumdefault.png"}
ITUNES_TIMEOUT_SEC = 12


def normalize_key(text: str) -> str:
    """Normalize text for loose similarity ranking."""
    s = unicodedata.normalize("NFKC", text or "").lower()
    return re.sub(r"[\s_\-/:*?\"<>|\\.,!！?？'`~～・·。、()（）\[\]【】]+", "", s)


def safe_stem(name: str) -> str:
    """Convert track or album stem into a Windows-safe filename stem."""
    cleaned = re.sub(r'[\\/:*?"<>|]+', "_", (name or "").strip())
    return cleaned.strip(" .") or "cover"


def file_md5(path: str) -> str:
    """Compute MD5 hex digest of a file."""
    with open(path, "rb") as f:
        return hashlib.md5(f.read()).hexdigest()


def inspect_embedded_picture(tags: dict) -> tuple:
    """Return (width, height, md5_hex, raw_bytes) for the first embedded picture."""
    pics = tags.get("metadata_block_picture")
    if not pics:
        return (0, 0, None, None)
    try:
        pic = Picture(base64.b64decode(pics[0]))
        raw = pic.data
        w = int(pic.width or 0)
        h = int(pic.height or 0)
        if w <= 0 or h <= 0:
            im = Image.open(io.BytesIO(raw))
            w, h = im.size
        return (w, h, hashlib.md5(raw).hexdigest(), raw)
    except Exception:
        return (0, 0, None, None)


def classify_art_status(width: int, height: int) -> str:
    """Classify cover art quality into missing, low_res, or ok."""
    if width <= 0 or height <= 0:
        return "missing"
    if max(width, height) < LOW_RES_THRESHOLD_PX:
        return "low_res"
    return "ok"


def scan_library(music_dir: str) -> dict:
    """Scan all OGG tracks with embedded art dimensions and folder jackets."""
    jacket_dir = os.path.join(music_dir, JACKET_SUBDIR)
    tracks = []
    embedded_hashes = set()

    for fname in sorted(os.listdir(music_dir)):
        if not fname.lower().endswith(".ogg"):
            continue
        fpath = os.path.join(music_dir, fname)
        if not os.path.isfile(fpath):
            continue
        try:
            audio = OggVorbis(fpath)
            tags = audio.tags or {}
        except Exception:
            continue

        w, h, pic_hash, _ = inspect_embedded_picture(tags)
        if pic_hash:
            embedded_hashes.add(pic_hash)
        status = classify_art_status(w, h)
        tracks.append({
            "file": fname,
            "stem": os.path.splitext(fname)[0],
            "title": (tags.get("title") or [os.path.splitext(fname)[0]])[0],
            "artist": (tags.get("artist") or [""])[0],
            "album": (tags.get("album") or [""])[0],
            "artWidth": w,
            "artHeight": h,
            "status": status,
            "sizeBytes": os.path.getsize(fpath),
        })

    groups = {}
    if os.path.isdir(jacket_dir):
        for jf in sorted(os.listdir(jacket_dir)):
            low = jf.lower()
            if low in SKIP_FILES or not low.endswith((".jpg", ".jpeg", ".png", ".webp")):
                continue
            m = re.match(r"^(.*)_([04])\.jpg$", jf, re.I)
            if m:
                groups.setdefault(m.group(1), {})[int(m.group(2))] = jf
            else:
                groups.setdefault(os.path.splitext(jf)[0], {})[9] = jf

    jackets = []
    seen_hash = set()
    for stem, qmap in groups.items():
        chosen = qmap.get(4) or qmap.get(9) or qmap.get(0)
        jpath = os.path.join(jacket_dir, chosen)
        try:
            h_md5 = file_md5(jpath)
            if h_md5 in seen_hash:
                continue
            seen_hash.add(h_md5)
            with Image.open(jpath) as im:
                jw, jh = im.size
        except Exception:
            continue
        jackets.append({
            "file": chosen,
            "stem": stem,
            "width": jw,
            "height": jh,
            "hasLarge": 4 in qmap or max(jw, jh) >= LOW_RES_THRESHOLD_PX,
            "hasSmall": 0 in qmap,
            "used": h_md5 in embedded_hashes,
            "key": normalize_key(stem),
        })

    missing_count = sum(1 for t in tracks if t["status"] == "missing")
    low_res_count = sum(1 for t in tracks if t["status"] == "low_res")
    return {
        "musicDir": music_dir,
        "totalOgg": len(tracks),
        "missingCount": missing_count,
        "lowResCount": low_res_count,
        "okCount": len(tracks) - missing_count - low_res_count,
        "tracks": tracks,
        "jackets": jackets,
    }


def build_cover_jpegs(raw_bytes: bytes) -> tuple:
    """Convert any source image bytes into (500x500_jpeg, 150x150_jpeg, (w, h))."""
    with Image.open(io.BytesIO(raw_bytes)) as src:
        rgb = ImageOps.exif_transpose(src).convert("RGB")
        # Fit into square 500x500 (upscales only if smaller, preserves aspect cleanly via center crop)
        large_img = ImageOps.fit(rgb, (LARGE_COVER_SIZE, LARGE_COVER_SIZE), method=Image.LANCZOS)
        small_img = large_img.resize((SMALL_COVER_SIZE, SMALL_COVER_SIZE), Image.LANCZOS)

        buf_large = io.BytesIO()
        large_img.save(buf_large, format="JPEG", quality=LARGE_JPEG_QUALITY, optimize=True)
        buf_small = io.BytesIO()
        small_img.save(buf_small, format="JPEG", quality=SMALL_JPEG_QUALITY, optimize=True)
        return (buf_large.getvalue(), buf_small.getvalue(), (LARGE_COVER_SIZE, LARGE_COVER_SIZE))


def fetch_url_bytes(url: str) -> bytes:
    """Download image bytes from an http(s) URL."""
    req = urllib.request.Request(url, headers={"User-Agent": "LunarTuneJacketMatcher/2.0"})
    with urllib.request.urlopen(req, timeout=ITUNES_TIMEOUT_SEC) as resp:
        return resp.read()


def search_itunes_covers(query: str) -> list:
    """Search iTunes Search API and return 600x600 artwork candidates."""
    q = (query or "").strip()
    if not q:
        return []
    params = urllib.parse.urlencode({
        "term": q,
        "media": "music",
        "entity": "song",
        "country": "JP",
        "limit": 12,
    })
    url = f"https://itunes.apple.com/search?{params}"
    req = urllib.request.Request(url, headers={"User-Agent": "LunarTuneJacketMatcher/2.0"})
    with urllib.request.urlopen(req, timeout=ITUNES_TIMEOUT_SEC) as resp:
        payload = json.loads(resp.read().decode("utf-8"))

    seen_urls = set()
    results = []
    for item in payload.get("results", []):
        art100 = item.get("artworkUrl100") or ""
        if not art100:
            continue
        art600 = re.sub(r"/\d+x\d+bb\.", "/600x600bb.", art100)
        if art600 in seen_urls:
            continue
        seen_urls.add(art600)
        results.append({
            "title": item.get("trackName") or "",
            "artist": item.get("artistName") or "",
            "album": item.get("collectionName") or "",
            "thumbUrl": art100,
            "imageUrl": art600,
        })
    return results


def apply_cover(
    music_dir: str,
    track_files: list,
    source_kind: str,
    source_value: str,
    jacket_stem_override: str = "",
    sync_jacket_folder: bool = True,
) -> dict:
    """Embed 500x500 cover into OGG files and save 500x500 + 150x150 into ジャケット."""
    if not track_files:
        return {"ok": False, "error": "No tracks selected"}

    jacket_dir = os.path.join(music_dir, JACKET_SUBDIR)
    try:
        if source_kind == "jacket_file":
            jpath = os.path.join(jacket_dir, source_value)
            with open(jpath, "rb") as f:
                raw = f.read()
        elif source_kind == "url":
            raw = fetch_url_bytes(source_value)
        elif source_kind == "upload_base64":
            b64 = source_value.split(",", 1)[-1]
            raw = base64.b64decode(b64)
        else:
            return {"ok": False, "error": f"Unknown source_kind: {source_kind}"}
        large_jpg, small_jpg, (w, h) = build_cover_jpegs(raw)
    except Exception as exc:
        return {"ok": False, "error": f"Failed to load image: {exc}"}

    pic = Picture()
    pic.data = large_jpg
    pic.type = FRONT_COVER_TYPE
    pic.mime = "image/jpeg"
    pic.desc = "Front Cover"
    pic.width = w
    pic.height = h
    pic.depth = COLOR_DEPTH
    encoded = base64.b64encode(pic.write()).decode("ascii")

    updated = []
    errors = []
    saved_jackets = []

    if sync_jacket_folder:
        os.makedirs(jacket_dir, exist_ok=True)
        stem = safe_stem(jacket_stem_override or os.path.splitext(track_files[0])[0])
        large_name = f"{stem}_4.jpg"
        small_name = f"{stem}_0.jpg"
        with open(os.path.join(jacket_dir, large_name), "wb") as f:
            f.write(large_jpg)
        with open(os.path.join(jacket_dir, small_name), "wb") as f:
            f.write(small_jpg)
        saved_jackets.extend([large_name, small_name])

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

    return {
        "ok": len(errors) == 0,
        "updated": updated,
        "savedJackets": saved_jackets,
        "errors": errors,
    }


HTML_PAGE = r"""<!doctype html>
<html lang="ja">
<head>
<meta charset="utf-8">
<title>LunarTune Jacket Manager</title>
<style>
  * { box-sizing: border-box; }
  body { margin: 0; font-family: "Segoe UI", "Yu Gothic UI", sans-serif; background: #14151a; color: #e9ecf2; }
  header { padding: 12px 20px; background: #1c1e26; border-bottom: 1px solid #2b2f3c; display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
  header h1 { margin: 0; font-size: 17px; font-weight: 700; }
  .stats { font-size: 13px; color: #a7b0c2; }
  .pill-bar { display: flex; gap: 6px; margin-left: auto; }
  .pill { padding: 6px 12px; border-radius: 999px; border: 1px solid #353b4d; background: #232633; color: #cfd6e6; cursor: pointer; font-size: 12.5px; }
  .pill.active { background: #4c6ef5; border-color: #4c6ef5; color: #fff; font-weight: 600; }
  .main { display: grid; grid-template-columns: 380px 1fr; height: calc(100vh - 54px); }
  .pane { overflow-y: auto; padding: 14px; border-right: 1px solid #262936; }
  .pane:last-child { border-right: none; }
  input.search { width: 100%; padding: 8px 10px; border-radius: 8px; border: 1px solid #353b4d; background: #1c1e26; color: #fff; font-size: 13px; }
  .track-row { display: flex; align-items: center; gap: 10px; padding: 8px; border-radius: 8px; cursor: pointer; border: 1px solid transparent; margin-top: 6px; background: #1a1c24; }
  .track-row:hover { background: #232633; }
  .track-row.selected { background: #263159; border-color: #4c6ef5; }
  .thumb { width: 46px; height: 46px; border-radius: 6px; object-fit: cover; background: #252836; flex-shrink: 0; }
  .t-meta { min-width: 0; flex: 1; }
  .t-title { font-size: 13.5px; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .t-sub { font-size: 11.5px; color: #9aa4b8; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin-top: 2px; }
  .badge { font-size: 10.5px; padding: 2px 6px; border-radius: 4px; font-weight: 700; flex-shrink: 0; }
  .b-miss { background: #5c1f29; color: #ff9aa8; }
  .b-low { background: #5a4217; color: #ffd479; }
  .b-ok { background: #1d4732; color: #8ff0be; }
  .compare-card { display: flex; align-items: center; gap: 16px; background: #1c1e26; border: 1px solid #2e3345; border-radius: 12px; padding: 14px; margin-bottom: 14px; flex-wrap: wrap; }
  .art-box { text-align: center; }
  .art-box img { width: 128px; height: 128px; border-radius: 10px; object-fit: cover; background: #262936; border: 1px solid #383e52; display: block; }
  .art-box .cap { font-size: 11.5px; color: #a7b0c2; margin-top: 5px; }
  .arrow { font-size: 24px; color: #6e7891; font-weight: 700; }
  .apply-col { flex: 1; min-width: 220px; display: flex; flex-direction: column; gap: 8px; }
  button.primary { padding: 10px 16px; border: none; border-radius: 8px; background: #4c6ef5; color: #fff; font-weight: 700; cursor: pointer; font-size: 13.5px; }
  button.primary:disabled { background: #363c50; color: #8c95aa; cursor: not-allowed; }
  button.secondary { padding: 7px 12px; border: 1px solid #3a4157; border-radius: 8px; background: #232633; color: #e2e7f2; cursor: pointer; font-size: 12.5px; }
  .tabs { display: flex; gap: 8px; margin-bottom: 10px; }
  .tab { padding: 6px 12px; border-radius: 8px; background: #1e212b; border: 1px solid #313649; color: #b9c2d6; cursor: pointer; font-size: 13px; }
  .tab.active { background: #303a61; border-color: #4c6ef5; color: #fff; font-weight: 600; }
  .grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(136px, 1fr)); gap: 10px; margin-top: 10px; }
  .card { background: #1c1e26; border: 2px solid transparent; border-radius: 10px; padding: 7px; cursor: pointer; text-align: center; }
  .card:hover { background: #252836; }
  .card.selected { border-color: #4c6ef5; background: #243059; }
  .card img { width: 100%; aspect-ratio: 1 / 1; object-fit: cover; border-radius: 6px; background: #121318; }
  .card .cname { font-size: 11.5px; margin-top: 5px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .card .csub { font-size: 10.5px; color: #8e98ad; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .dropzone { border: 2px dashed #434b66; border-radius: 12px; padding: 28px; text-align: center; color: #aeb8cc; background: #1a1c24; margin-top: 10px; }
  .dropzone.over { border-color: #4c6ef5; background: #222a45; color: #fff; }
  .toast { position: fixed; bottom: 18px; right: 18px; background: #237a4b; color: #fff; padding: 10px 16px; border-radius: 8px; font-size: 13px; font-weight: 600; display: none; box-shadow: 0 6px 20px rgba(0,0,0,0.45); }
</style>
</head>
<body>
<header>
  <h1>LunarTune Jacket Manager</h1>
  <div class="stats" id="stats">読み込み中...</div>
  <div class="pill-bar">
    <button class="pill active" data-f="needs_fix" onclick="setFilter('needs_fix')">要修正</button>
    <button class="pill" data-f="missing" onclick="setFilter('missing')">無しのみ</button>
    <button class="pill" data-f="low_res" onclick="setFilter('low_res')">低画質のみ</button>
    <button class="pill" data-f="all" onclick="setFilter('all')">すべて</button>
  </div>
</header>
<div class="main">
  <div class="pane">
    <input class="search" id="track-search" placeholder="曲名・アーティストで絞り込み..." oninput="renderTracks()">
    <div id="track-list"></div>
  </div>
  <div class="pane" id="right-pane"></div>
</div>
<div class="toast" id="toast"></div>

<script>
let state = { tracks: [], jackets: [], totalOgg: 0, missingCount: 0, lowResCount: 0, okCount: 0 };
let filterMode = 'needs_fix';
let selectedTrack = null;
let sourceTab = 'itunes';
let itunesResults = [];
let selectedCandidate = null; // { kind, value, previewUrl, label, stem }
let jacketFilter = '';
let versionNonce = Date.now();

function esc(s) {
  return String(s || '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

function showToast(msg, isError=false) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.style.background = isError ? '#9e2a2b' : '#237a4b';
  el.style.display = 'block';
  clearTimeout(window._t);
  window._t = setTimeout(() => el.style.display = 'none', 3200);
}

async function loadState(keepFile=null) {
  const res = await fetch('/api/state');
  state = await res.json();
  versionNonce = Date.now();
  const need = state.missingCount + state.lowResCount;
  document.getElementById('stats').textContent =
    `全${state.totalOgg}曲 ｜ 要修正: ${need}曲 (無し ${state.missingCount} / 低画質 ${state.lowResCount}) ｜ 正常: ${state.okCount}曲`;
  if (keepFile) {
    selectedTrack = state.tracks.find(t => t.file === keepFile) || null;
  }
  if (!selectedTrack) {
    const vis = filteredTracks();
    selectedTrack = vis[0] || null;
  }
  renderTracks();
  renderRight();
  if (selectedTrack && sourceTab === 'itunes') {
    runItunesSearch(defaultQuery(selectedTrack));
  }
}

function defaultQuery(t) {
  return `${t.title || ''} ${t.artist || ''}`.trim();
}

function setFilter(f) {
  filterMode = f;
  document.querySelectorAll('.pill').forEach(b => b.classList.toggle('active', b.dataset.f === f));
  renderTracks();
}

function filteredTracks() {
  const q = (document.getElementById('track-search').value || '').trim().toLowerCase();
  return state.tracks.filter(t => {
    if (filterMode === 'needs_fix' && t.status === 'ok') return false;
    if (filterMode === 'missing' && t.status !== 'missing') return false;
    if (filterMode === 'low_res' && t.status !== 'low_res') return false;
    if (!q) return true;
    return (`${t.title} ${t.artist} ${t.album} ${t.file}`).toLowerCase().includes(q);
  });
}

function renderTracks() {
  const list = filteredTracks();
  const el = document.getElementById('track-list');
  el.innerHTML = list.map(t => {
    const sel = selectedTrack && selectedTrack.file === t.file ? 'selected' : '';
    const badge = t.status === 'missing'
      ? '<span class="badge b-miss">無し</span>'
      : t.status === 'low_res'
      ? `<span class="badge b-low">${t.artWidth}x${t.artHeight}</span>`
      : `<span class="badge b-ok">${t.artWidth}x${t.artHeight}</span>`;
    const thumb = t.status === 'missing'
      ? '<div class="thumb"></div>'
      : `<img class="thumb" loading="lazy" src="/api/track-art/${encodeURIComponent(t.file)}?v=${versionNonce}">`;
    return `<div class="track-row ${sel}" onclick="selectTrack('${esc(t.file)}')">
      ${thumb}
      <div class="t-meta">
        <div class="t-title">${esc(t.title)}</div>
        <div class="t-sub">${esc(t.artist || t.file)}</div>
      </div>
      ${badge}
    </div>`;
  }).join('');
}

function selectTrack(file) {
  selectedTrack = state.tracks.find(t => t.file === file) || null;
  selectedCandidate = null;
  renderTracks();
  renderRight();
  if (selectedTrack && sourceTab === 'itunes') {
    runItunesSearch(defaultQuery(selectedTrack));
  }
}

function setSourceTab(tab) {
  sourceTab = tab;
  renderRight();
  if (tab === 'itunes' && selectedTrack && itunesResults.length === 0) {
    runItunesSearch(defaultQuery(selectedTrack));
  }
}

async function runItunesSearch(q) {
  const inp = document.getElementById('itunes-q');
  if (inp && q !== undefined) inp.value = q;
  const term = (inp ? inp.value : q) || '';
  const box = document.getElementById('itunes-grid');
  if (box) box.innerHTML = '<div style="color:#9aa4b8;padding:12px">iTunes 検索中...</div>';
  try {
    const res = await fetch('/api/itunes?q=' + encodeURIComponent(term));
    const data = await res.json();
    itunesResults = data.results || [];
    renderItunesGrid();
  } catch (e) {
    if (box) box.innerHTML = '<div style="color:#ff9aa8;padding:12px">検索に失敗しました</div>';
  }
}

function renderItunesGrid() {
  const box = document.getElementById('itunes-grid');
  if (!box) return;
  if (!itunesResults.length) {
    box.innerHTML = '<div style="color:#9aa4b8;padding:12px">候補なし。キーワードを短くして再検索してください。</div>';
    return;
  }
  box.innerHTML = itunesResults.map((r, i) => {
    const sel = selectedCandidate && selectedCandidate.value === r.imageUrl ? 'selected' : '';
    return `<div class="card ${sel}" onclick="pickItunes(${i})">
      <img src="${esc(r.thumbUrl)}">
      <div class="cname">${esc(r.title)}</div>
      <div class="csub">${esc(r.artist)}</div>
    </div>`;
  }).join('');
}

function pickItunes(i) {
  const r = itunesResults[i];
  selectedCandidate = {
    kind: 'url',
    value: r.imageUrl,
    previewUrl: r.imageUrl,
    label: `iTunes 600px (${r.album || r.title})`,
    stem: selectedTrack ? selectedTrack.stem : ''
  };
  renderRight();
  renderItunesGrid();
}

function pickFolderJacket(file, stem, w, h) {
  selectedCandidate = {
    kind: 'jacket_file',
    value: file,
    previewUrl: '/api/jacket/' + encodeURIComponent(file),
    label: `${file} (${w}x${h})`,
    stem: stem
  };
  renderRight();
}

function handleUploadedBlob(blob, name) {
  const reader = new FileReader();
  reader.onload = () => {
    selectedCandidate = {
      kind: 'upload_base64',
      value: reader.result,
      previewUrl: reader.result,
      label: `手元画像 (${name || 'pasted'})`,
      stem: selectedTrack ? selectedTrack.stem : ''
    };
    renderRight();
  };
  reader.readAsDataURL(blob);
}

async function applySelected() {
  if (!selectedTrack || !selectedCandidate) return;
  const syncFolder = document.getElementById('chk-sync-folder').checked;
  const btn = document.getElementById('btn-apply');
  btn.disabled = true;
  btn.textContent = '書き込み中...';
  try {
    const res = await fetch('/api/apply', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        tracks: [selectedTrack.file],
        sourceKind: selectedCandidate.kind,
        sourceValue: selectedCandidate.value,
        jacketStem: selectedCandidate.stem || selectedTrack.stem,
        syncJacketFolder: syncFolder,
      })
    });
    const data = await res.json();
    if (!data.ok) {
      showToast('エラー: ' + (data.error || (data.errors || []).join(', ')), true);
      btn.disabled = false;
      btn.textContent = '500x500 を曲へ埋め込み＆ジャケット保存';
      return;
    }
    showToast(`完了: ${selectedTrack.title} を 500x500 に更新しました`);
    const curFile = selectedTrack.file;
    selectedCandidate = null;
    await loadState(filterMode === 'all' ? curFile : null);
  } catch (e) {
    showToast('通信エラー: ' + e, true);
  }
}

function renderRight() {
  const pane = document.getElementById('right-pane');
  if (!selectedTrack) {
    pane.innerHTML = '<div style="padding:24px;color:#9aa4b8">要修正の曲はありません。</div>';
    return;
  }
  const t = selectedTrack;
  const curImg = t.status === 'missing'
    ? '<div style="width:128px;height:128px;border-radius:10px;background:#262936;display:flex;align-items:center;justify-content:center;color:#7f8aa1;font-size:12px">ジャケット無し</div>'
    : `<img src="/api/track-art/${encodeURIComponent(t.file)}?v=${versionNonce}">`;
  const curCap = t.status === 'missing' ? '現在: 無し' : `現在: ${t.artWidth}x${t.artHeight}`;
  const nextImg = selectedCandidate
    ? `<img src="${esc(selectedCandidate.previewUrl)}">`
    : '<div style="width:128px;height:128px;border-radius:10px;background:#20232e;border:1px dashed #3d455e;display:flex;align-items:center;justify-content:center;color:#7f8aa1;font-size:12px">候補を選択</div>';
  const nextCap = selectedCandidate ? '適用後: 500x500 (+150x150)' : '未選択';

  let bodyHtml = '';
  if (sourceTab === 'itunes') {
    bodyHtml = `
      <div style="display:flex;gap:8px">
        <input class="search" id="itunes-q" value="${esc(defaultQuery(t))}" onkeydown="if(event.key==='Enter')runItunesSearch()">
        <button class="secondary" onclick="runItunesSearch()">検索</button>
      </div>
      <div class="grid" id="itunes-grid"></div>`;
  } else if (sourceTab === 'folder') {
    const q = jacketFilter.trim().toLowerCase();
    const list = state.jackets.filter(j => !q || j.file.toLowerCase().includes(q) || j.stem.toLowerCase().includes(q));
    bodyHtml = `
      <input class="search" placeholder="ジャケットフォルダ内を検索..." value="${esc(jacketFilter)}" oninput="jacketFilter=this.value;renderRight()">
      <div class="grid">${list.slice(0, 80).map(j => {
        const sel = selectedCandidate && selectedCandidate.value === j.file ? 'selected' : '';
        return `<div class="card ${sel}" onclick="pickFolderJacket('${esc(j.file)}','${esc(j.stem)}',${j.width},${j.height})">
          <img loading="lazy" src="/api/jacket/${encodeURIComponent(j.file)}">
          <div class="cname">${esc(j.stem)}</div>
          <div class="csub">${j.width}x${j.height}</div>
        </div>`;
      }).join('')}</div>`;
  } else {
    bodyHtml = `
      <div class="dropzone" id="dropzone">
        ここに画像をドラッグ＆ドロップ、または <b>Ctrl+V</b> で貼り付け<br><br>
        <input type="file" accept="image/*" onchange="if(this.files[0]) handleUploadedBlob(this.files[0], this.files[0].name)">
      </div>`;
  }

  pane.innerHTML = `
    <div class="compare-card">
      <div class="art-box">${curImg}<div class="cap">${curCap}</div></div>
      <div class="arrow">→</div>
      <div class="art-box">${nextImg}<div class="cap">${nextCap}</div></div>
      <div class="apply-col">
        <div style="font-size:15px;font-weight:700">${esc(t.title)}</div>
        <div style="font-size:12px;color:#9aa4b8">${esc(t.artist)} / ${esc(t.file)}</div>
        <label style="font-size:12px;color:#cfd6e6;display:flex;align-items:center;gap:6px">
          <input type="checkbox" id="chk-sync-folder" checked>
          ジャケットフォルダにも 500x500 (_4) と 150x150 (_0) を同時保存
        </label>
        <button class="primary" id="btn-apply" ${selectedCandidate ? '' : 'disabled'} onclick="applySelected()">
          500x500 を曲へ埋め込み＆ジャケット保存
        </button>
      </div>
    </div>
    <div class="tabs">
      <button class="tab ${sourceTab==='itunes'?'active':''}" onclick="setSourceTab('itunes')">iTunes 高画質検索</button>
      <button class="tab ${sourceTab==='folder'?'active':''}" onclick="setSourceTab('folder')">ジャケットフォルダ (${state.jackets.length})</button>
      <button class="tab ${sourceTab==='upload'?'active':''}" onclick="setSourceTab('upload')">手元画像 / 貼付 (Ctrl+V)</button>
    </div>
    ${bodyHtml}
  `;

  if (sourceTab === 'itunes' && itunesResults.length) {
    renderItunesGrid();
  }
  const dz = document.getElementById('dropzone');
  if (dz) {
    dz.ondragover = e => { e.preventDefault(); dz.classList.add('over'); };
    dz.ondragleave = () => dz.classList.remove('over');
    dz.ondrop = e => {
      e.preventDefault();
      dz.classList.remove('over');
      if (e.dataTransfer.files && e.dataTransfer.files[0]) {
        handleUploadedBlob(e.dataTransfer.files[0], e.dataTransfer.files[0].name);
      }
    };
  }
}

window.addEventListener('paste', e => {
  if (!selectedTrack || !e.clipboardData) return;
  for (const item of e.clipboardData.items) {
    if (item.type && item.type.startsWith('image/')) {
      handleUploadedBlob(item.getAsFile(), 'clipboard.png');
      break;
    }
  }
});

loadState();
</script>
</body>
</html>
"""


def make_handler(music_dir: str):
    jacket_dir = os.path.join(music_dir, JACKET_SUBDIR)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            return

        def send_json(self, obj: dict, status: int = 200):
            data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            parsed = urlparse(self.path)
            path = parsed.path

            if path == "/":
                data = HTML_PAGE.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return

            if path == "/api/state":
                self.send_json(scan_library(music_dir))
                return

            if path == "/api/itunes":
                qs = parse_qs(parsed.query)
                q = (qs.get("q") or [""])[0]
                try:
                    self.send_json({"ok": True, "results": search_itunes_covers(q)})
                except Exception as exc:
                    self.send_json({"ok": False, "error": str(exc), "results": []}, 502)
                return

            if path.startswith("/api/track-art/"):
                fname = os.path.basename(unquote(path[len("/api/track-art/"):]))
                tpath = os.path.join(music_dir, fname)
                if not os.path.isfile(tpath):
                    self.send_error(404)
                    return
                try:
                    audio = OggVorbis(tpath)
                    _, _, _, raw = inspect_embedded_picture(audio.tags or {})
                except Exception:
                    raw = None
                if not raw:
                    self.send_error(404)
                    return
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            if path.startswith("/api/jacket/"):
                fname = os.path.basename(unquote(path[len("/api/jacket/"):]))
                jpath = os.path.join(jacket_dir, fname)
                if not os.path.isfile(jpath):
                    self.send_error(404)
                    return
                mime = mimetypes.guess_type(jpath)[0] or "image/jpeg"
                with open(jpath, "rb") as f:
                    raw = f.read()
                self.send_response(200)
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            self.send_error(404)

        def do_POST(self):
            if self.path != "/api/apply":
                self.send_error(404)
                return
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            res = apply_cover(
                music_dir=music_dir,
                track_files=body.get("tracks") or [],
                source_kind=body.get("sourceKind") or "",
                source_value=body.get("sourceValue") or "",
                jacket_stem_override=body.get("jacketStem") or "",
                sync_jacket_folder=bool(body.get("syncJacketFolder", True)),
            )
            self.send_json(res, 200 if res.get("ok") else 400)

    return Handler


def main():
    music_dir = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_MUSIC_DIR
    port = int(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_PORT
    if not os.path.isdir(music_dir):
        print(f"Directory not found: {music_dir}", file=sys.stderr)
        sys.exit(1)
    server = ThreadingHTTPServer((DEFAULT_HOST, port), make_handler(music_dir))
    print(f"LunarTune Jacket Manager running at http://{DEFAULT_HOST}:{port}/")
    print(f"Target folder: {music_dir}")
    server.serve_forever()


if __name__ == "__main__":
    main()
