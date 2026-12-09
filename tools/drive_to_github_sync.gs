/**
 * Google Drive (LunarTerminal) -> GitHub 自動プッシュ用 Google Apps Script（超高速検索版）
 *
 * 【仕組み】
 * - フォルダ全件走査をやめ、DriveApp.searchFiles(modifiedDate > ...) の1回検索で
 *   「直近に変更されたファイルだけ」を数秒で抽出し、親フォルダを辿って LunarTerminal 配下を特定します。
 * - テキストファイルは改行コード (CRLF/LF) を正規化したうえで Git blob SHA-1 を完全比較し、
 *   本当に変わったファイルだけを GitHub Git Data API で「1つのコミット」にまとめて push します。
 * - push された瞬間に GitHub Actions (.github/workflows/build-apk.yml) が自動起動し、
 *   最新 APK が GitHub Releases に公開されます。
 *
 * 【スクリプト プロパティ】
 *   1. GITHUB_TOKEN         : GitHub の Fine-grained Personal Access Token
 *                             (All repositories or LunarTerminal / Contents: Read & write / Workflows: Read & write)
 *   2. GITHUB_OWNER         : dokurokaruto-tech
 *   3. GITHUB_REPO          : LunarTerminal
 *   4. GITHUB_BRANCH        : main
 *   5. DRIVE_ROOT_FOLDER_ID : 1SC-7GVmCdvsU_ZgzkYJ72WLEM7HQArV3
 *   6. TRIGGER_SECRET       : (任意) WebアプリURLをスマホから叩くときの合言葉
 */

const IGNORED_DIRS = new Set([
  ".git",
  ".gradle",
  ".idea",
  ".kotlin",
  ".cxx",
  ".artifacts",
  "build",
  "captures",
  "node_modules",
  "downloads",
  "backups"
]);

const IGNORED_FILES = new Set([
  "local.properties",
  ".DS_Store",
  "Thumbs.db"
]);

const IGNORED_EXTENSIONS = [
  ".iml",
  ".apk",
  ".aab",
  ".zip",
  ".hprof",
  ".log"
];

const TEXT_EXTENSIONS = [
  ".kt", ".kts", ".java", ".xml", ".json", ".yml", ".yaml",
  ".properties", ".gradle", ".gs", ".js", ".html", ".css",
  ".md", ".txt", ".py", ".sh", ".ps1", ".bat", ".pro", ".gitignore"
];

const MAX_FILE_BYTES = 5 * 1024 * 1024; // 5MB超の巨大ファイルはスキップ
const INITIAL_LOOKBACK_MS = 24 * 60 * 60 * 1000; // 初回は直近24時間の更新ファイルのみ対象
const TIME_BUDGET_MS = 60 * 1000; // 60秒ガード（アプリ側の90秒タイムアウト内に確実に返答）

/**
 * 定期トリガー / 手動実行のメイン関数（超高速差分スキャン）
 */
function syncDriveToGitHub() {
  return runSyncInternal_(false);
}

/**
 * 直近7日分のファイルを対象にスキャン（大きく遡りたいとき用）
 */
function syncLast7DaysToGitHub() {
  return runSyncInternal_(true);
}

/**
 * スマホのブラウザ・LunarTerminalアプリから 1 タップで同期を実行する Web アプリ用エンドポイント
 */
function doGet(e) {
  const props = PropertiesService.getScriptProperties();
  const expectedSecret = (props.getProperty("TRIGGER_SECRET") || "").trim();
  const providedSecret = (e && e.parameter && e.parameter.key) ? String(e.parameter.key).trim() : "";

  if (expectedSecret && providedSecret !== expectedSecret) {
    return ContentService
      .createTextOutput(JSON.stringify({ ok: false, error: "Unauthorized: invalid key" }))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const deep = !!(e && e.parameter && e.parameter.full === "1");
  const result = runSyncInternal_(deep);

  if (e && e.parameter && e.parameter.format === "json") {
    return ContentService
      .createTextOutput(JSON.stringify(result, null, 2))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const owner = props.getProperty("GITHUB_OWNER") || "dokurokaruto-tech";
  const repo = props.getProperty("GITHUB_REPO") || "LunarTerminal";
  const actionsUrl = "https://github.com/" + owner + "/" + repo + "/actions";
  const releasesUrl = "https://github.com/" + owner + "/" + repo + "/releases";

  const statusColor = result.ok ? "#34C759" : "#FF3B30";
  const filesHtml = (result.changedFiles && result.changedFiles.length > 0)
    ? "<ul>" + result.changedFiles.map(function (p) { return "<li><code>" + escapeHtml_(p) + "</code></li>"; }).join("") + "</ul>"
    : "<p style='color:#98989F'>変更されたファイルはありませんでした。</p>";

  const html =
    "<!doctype html><html><head><meta charset='utf-8'>" +
    "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
    "<title>Drive → GitHub Sync</title>" +
    "<style>body{font-family:-apple-system,sans-serif;background:#111;color:#f2f2f7;padding:20px;line-height:1.6}" +
    ".card{background:#1c1c1e;border-radius:14px;padding:18px;max-width:560px;margin:0 auto}" +
    ".badge{display:inline-block;padding:4px 10px;border-radius:999px;font-weight:700;font-size:13px;background:" + statusColor + "22;color:" + statusColor + "}" +
    "a.btn{display:inline-block;margin:10px 8px 0 0;padding:10px 14px;border-radius:10px;background:#0a84ff;color:#fff;text-decoration:none;font-weight:600}" +
    "code{background:#2c2c2e;padding:2px 6px;border-radius:6px;font-size:12px}</style></head><body>" +
    "<div class='card'>" +
    "<div class='badge'>" + (result.ok ? "SYNC OK" : "ERROR") + "</div>" +
    "<h2 style='margin:10px 0 6px'>Drive → GitHub 同期結果</h2>" +
    "<p>" + escapeHtml_(result.message) + "</p>" +
    filesHtml +
    "<div><a class='btn' href='" + actionsUrl + "'>GitHub Actions を見る</a>" +
    "<a class='btn' style='background:#30d158' href='" + releasesUrl + "'>Releases (APK)</a></div>" +
    "</div></body></html>";

  return HtmlService.createHtmlOutput(html).setTitle("Drive → GitHub Sync");
}

function runSyncInternal_(lookback7Days) {
  const startedMs = Date.now();
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) {
    return { ok: false, message: "別の同期処理が実行中です。少し待ってから再実行してください。", changedFiles: [] };
  }

  try {
    const props = PropertiesService.getScriptProperties();
    const token = (props.getProperty("GITHUB_TOKEN") || "").trim();
    const owner = (props.getProperty("GITHUB_OWNER") || "dokurokaruto-tech").trim();
    const repo = (props.getProperty("GITHUB_REPO") || "LunarTerminal").trim();
    const branch = (props.getProperty("GITHUB_BRANCH") || "main").trim();
    const rootFolderId = (props.getProperty("DRIVE_ROOT_FOLDER_ID") || "").trim();

    if (!token || !rootFolderId) {
      throw new Error("スクリプトプロパティに GITHUB_TOKEN と DRIVE_ROOT_FOLDER_ID を設定してください。");
    }

    const nowMs = Date.now();
    const lastSyncMs = Number(props.getProperty("LAST_SYNC_MS") || "0");
    // 初回は直近24時間、2回目以降は前回同期の2分前（最大7日前）から検索
    const cutoffMs = lookback7Days
      ? (nowMs - 7 * 24 * 60 * 60 * 1000)
      : (lastSyncMs > 0
          ? Math.max(nowMs - 7 * 24 * 60 * 60 * 1000, lastSyncMs - 120000)
          : (nowMs - INITIAL_LOOKBACK_MS));

    // 1. DriveApp.searchFiles で更新されたファイルだけを一発検索（フォルダ全走査を回避）
    const candidates = searchRecentRepoFiles_(rootFolderId, cutoffMs, startedMs);

    if (candidates.length === 0) {
      props.setProperty("LAST_SYNC_MS", String(nowMs));
      const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
      return { ok: true, message: "変更候補はありません（最新状態です / " + elapsed + "秒）。", changedFiles: [] };
    }

    // 2. 変更候補が見つかったときだけ GitHub の最新ツリーを取得
    const refData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/ref/heads/" + branch);
    const latestCommitSha = refData.object.sha;
    const commitData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/commits/" + latestCommitSha);
    const baseTreeSha = commitData.tree.sha;
    const treeData = ghRequest_(token, "GET", "/repos/" + owner + "/" + repo + "/git/trees/" + baseTreeSha + "?recursive=1");

    const remoteShaByPath = {};
    if (treeData.tree && treeData.tree.length) {
      for (let i = 0; i < treeData.tree.length; i++) {
        const entry = treeData.tree[i];
        if (entry.type === "blob") {
          remoteShaByPath[entry.path] = entry.sha;
        }
      }
    }

    // 更新日時が新しい順に並べる
    candidates.sort(function (a, b) { return b.updatedMs - a.updatedMs; });

    // 3. Git blob SHA-1 で厳密比較し、本当に変わったファイルだけ blob 作成
    const treeEntries = [];
    const changedFiles = [];

    for (let i = 0; i < candidates.length; i++) {
      if (Date.now() - startedMs > TIME_BUDGET_MS) {
        Logger.log("Time budget reached; committing " + treeEntries.length + " files so far.");
        break;
      }
      const item = candidates[i];
      let bytes = item.file.getBlob().getBytes();
      if (isTextFile_(item.path)) {
        const lfText = Utilities.newBlob(bytes).getDataAsString("UTF-8").replace(/\r\n/g, "\n");
        bytes = Utilities.newBlob(lfText, "text/plain", item.path).getBytes();
      }
      const localSha = computeGitBlobSha1_(bytes);
      if (remoteShaByPath[item.path] === localSha) {
        continue;
      }

      const blobRes = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/blobs", {
        content: Utilities.base64Encode(bytes),
        encoding: "base64"
      });

      treeEntries.push({
        path: item.path,
        mode: item.path === "gradlew" ? "100755" : "100644",
        type: "blob",
        sha: blobRes.sha
      });
      changedFiles.push(item.path);
    }

    if (treeEntries.length === 0) {
      props.setProperty("LAST_SYNC_MS", String(nowMs));
      const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
      return { ok: true, message: "GitHub 側と内容が完全一致しているためコミット不要でした（" + elapsed + "秒）。", changedFiles: [] };
    }

    // 4. 新しい Tree → Commit → Branch Ref を 1 回のコミットで原子的に更新
    const newTree = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/trees", {
      base_tree: baseTreeSha,
      tree: treeEntries
    });

    const summaryNames = changedFiles.slice(0, 3).map(function (p) {
      return p.split("/").pop();
    }).join(", ");
    const moreSuffix = changedFiles.length > 3 ? " +" + (changedFiles.length - 3) + " files" : "";
    const commitMessage = "Sync from Drive: " + summaryNames + moreSuffix;

    const newCommit = ghRequest_(token, "POST", "/repos/" + owner + "/" + repo + "/git/commits", {
      message: commitMessage,
      tree: newTree.sha,
      parents: [latestCommitSha]
    });

    ghRequest_(token, "PATCH", "/repos/" + owner + "/" + repo + "/git/refs/heads/" + branch, {
      sha: newCommit.sha,
      force: false
    });

    props.setProperty("LAST_SYNC_MS", String(nowMs));
    const elapsed = ((Date.now() - startedMs) / 1000).toFixed(1);
    const msg = changedFiles.length + "件のファイルを GitHub (" + branch + ") にプッシュしました（commit: " + newCommit.sha.slice(0, 7) + " / " + elapsed + "秒）。GitHub Actions が自動でビルドを開始します。";
    Logger.log(msg);
    return { ok: true, message: msg, commitSha: newCommit.sha, changedFiles: changedFiles };
  } catch (err) {
    const errMsg = "同期エラー: " + (err && err.message ? err.message : String(err));
    Logger.log(errMsg);
    return { ok: false, message: errMsg, changedFiles: [] };
  } finally {
    lock.releaseLock();
  }
}

/**
 * DriveApp.searchFiles で cutoffMs 以降に更新されたファイルだけを1回検索し、
 * 親フォルダをキャッシュ付きで辿って rootFolderId 配下のファイルだけを返す。
 */
function searchRecentRepoFiles_(rootFolderId, cutoffMs, startedMs) {
  const cutoffIso = new Date(cutoffMs).toISOString();
  const query = "modifiedDate > '" + cutoffIso + "' and trashed = false";
  const files = DriveApp.searchFiles(query);

  const folderCache = {};
  folderCache[rootFolderId] = { inside: true, relPath: "" };

  const outList = [];
  const seenPaths = {};

  while (files.hasNext()) {
    if (Date.now() - startedMs > TIME_BUDGET_MS) {
      Logger.log("Search time budget reached; collected " + outList.length + " files.");
      break;
    }
    const file = files.next();
    const name = file.getName();
    if (shouldIgnoreFile_(name)) {
      continue;
    }
    const mime = file.getMimeType();
    if (mime && mime.indexOf("application/vnd.google-apps.") === 0) {
      continue;
    }

    const relPath = resolveFileRepoPath_(file, name, rootFolderId, folderCache);
    if (!relPath) {
      continue;
    }
    if (file.getSize() > MAX_FILE_BYTES) {
      continue;
    }
    if (seenPaths[relPath]) {
      continue;
    }
    seenPaths[relPath] = true;

    outList.push({
      path: relPath,
      file: file,
      updatedMs: file.getLastUpdated().getTime()
    });
  }

  return outList;
}

function resolveFileRepoPath_(file, fileName, rootFolderId, folderCache) {
  const parents = file.getParents();
  while (parents.hasNext()) {
    const parent = parents.next();
    const info = resolveFolderInfo_(parent, rootFolderId, folderCache, 0);
    if (info.inside) {
      return info.relPath ? (info.relPath + "/" + fileName) : fileName;
    }
  }
  return null;
}

function resolveFolderInfo_(folder, rootFolderId, folderCache, depth) {
  const id = folder.getId();
  if (folderCache[id] !== undefined) {
    return folderCache[id];
  }
  if (depth > 20 || folder.isTrashed()) {
    folderCache[id] = { inside: false, relPath: "" };
    return folderCache[id];
  }
  const dirName = folder.getName();
  if (IGNORED_DIRS.has(dirName)) {
    folderCache[id] = { inside: false, relPath: "" };
    return folderCache[id];
  }

  const parents = folder.getParents();
  while (parents.hasNext()) {
    const p = parents.next();
    const pInfo = resolveFolderInfo_(p, rootFolderId, folderCache, depth + 1);
    if (pInfo.inside) {
      const relPath = pInfo.relPath ? (pInfo.relPath + "/" + dirName) : dirName;
      folderCache[id] = { inside: true, relPath: relPath };
      return folderCache[id];
    }
  }

  folderCache[id] = { inside: false, relPath: "" };
  return folderCache[id];
}

function shouldIgnoreFile_(name) {
  if (IGNORED_FILES.has(name)) {
    return true;
  }
  const low = name.toLowerCase();
  for (let i = 0; i < IGNORED_EXTENSIONS.length; i++) {
    if (low.endsWith(IGNORED_EXTENSIONS[i])) {
      return true;
    }
  }
  return false;
}

function isTextFile_(path) {
  const low = path.toLowerCase();
  if (low === "gradlew") {
    return true;
  }
  for (let i = 0; i < TEXT_EXTENSIONS.length; i++) {
    if (low.endsWith(TEXT_EXTENSIONS[i])) {
      return true;
    }
  }
  return false;
}

function computeGitBlobSha1_(fileBytes) {
  const headerStr = "blob " + fileBytes.length + "\u0000";
  const headerBytes = Utilities.newBlob(headerStr).getBytes();
  const combined = headerBytes.concat(fileBytes);
  const digest = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_1, combined);
  return digest.map(function (b) {
    const v = (b < 0 ? b + 256 : b).toString(16);
    return v.length === 1 ? "0" + v : v;
  }).join("");
}

function ghRequest_(token, method, apiPath, payload) {
  const url = "https://api.github.com" + apiPath;
  const options = {
    method: method,
    muteHttpExceptions: true,
    headers: {
      "Authorization": "Bearer " + token,
      "Accept": "application/vnd.github+json",
      "X-GitHub-Api-Version": "2022-11-28",
      "User-Agent": "LunarTerminal-Drive-GitHub-Sync-GAS"
    }
  };
  if (payload !== undefined) {
    options.contentType = "application/json";
    options.payload = JSON.stringify(payload);
  }
  const res = UrlFetchApp.fetch(url, options);
  const code = res.getResponseCode();
  const body = res.getContentText();
  if (code < 200 || code >= 300) {
    throw new Error("GitHub API " + method + " " + apiPath + " failed (" + code + "): " + body.slice(0, 300));
  }
  return body ? JSON.parse(body) : {};
}

function escapeHtml_(s) {
  return String(s || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}
