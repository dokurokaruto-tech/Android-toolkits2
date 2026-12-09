/**
 * Google Drive (LunarTerminal) -> GitHub 自動プッシュ用 Google Apps Script
 *
 * 【仕組み】
 * - Drive 内の更新されたファイルだけを抽出し、Git blob SHA-1 で GitHub 側と完全比較。
 * - 差分があるファイルだけを GitHub Git Data API で「1つのコミット」にまとめて push。
 * - push された瞬間に GitHub Actions (.github/workflows/build-apk.yml) が自動起動し、
 *   最新 APK が GitHub Releases に公開されます。
 *
 * 【初回セットアップ（GAS の「プロジェクトの設定」→「スクリプト プロパティ」に登録）】
 *   1. GITHUB_TOKEN         : GitHub の Fine-grained Personal Access Token
 *                             (権限: LunarTerminal に対して Contents: Read & write / Workflows: Read & write)
 *   2. GITHUB_OWNER         : dokurokaruto-tech
 *   3. GITHUB_REPO          : LunarTerminal
 *   4. GITHUB_BRANCH        : main
 *   5. DRIVE_ROOT_FOLDER_ID : 1SC-7GVmCdvsU_ZgzkYJ72WLEM7HQArV3
 *   6. TRIGGER_SECRET       : (任意) WebアプリURLをスマホから叩くときの合言葉（ランダム英数字）
 *
 * 【使い方】
 * - 自動同期: GAS 左メニュー「トリガー」→ 関数 `syncDriveToGitHub` を 5分 or 10分おきに設定
 * - 手動1タップ: GAS 右上「デプロイ」→「ウェブアプリ」として公開し、
 *                `https://script.google.com/.../exec?key=設定したTRIGGER_SECRET` をスマホでブックマーク
 */

const IGNORED_DIRS = new Set([
  ".git",
  ".gradle",
  ".idea",
  ".kotlin",
  ".cxx",
  "build",
  "captures",
  "node_modules"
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

/**
 * 定期トリガー / 手動実行のメイン関数（差分スキャン）
 */
function syncDriveToGitHub() {
  return runSyncInternal_(false);
}

/**
 * 全ファイルを強制スキャンして差分があれば一括コミット（初回や不整合リセット用）
 */
function forceFullSyncDriveToGitHub() {
  return runSyncInternal_(true);
}

/**
 * スマホのブラウザから 1 タップで同期を実行する Web アプリ用エンドポイント
 * URL 例: https://script.google.com/macros/s/XXXX/exec?key=YOUR_TRIGGER_SECRET
 * 全件スキャンしたい場合は &full=1 を追加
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

  const full = !!(e && e.parameter && e.parameter.full === "1");
  const result = runSyncInternal_(full);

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

function runSyncInternal_(forceFullScan) {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(15000)) {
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
    const lastSyncMs = forceFullScan ? 0 : Number(props.getProperty("LAST_SYNC_MS") || "0");
    // 同期ずれを防ぐため 2 分間のオーバーラップを持たせる
    const cutoffMs = lastSyncMs > 0 ? Math.max(0, lastSyncMs - 120000) : 0;

    // 1. GitHub の最新コミットと全ファイルツリーを取得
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

    // 2. Drive フォルダを走査して更新候補ファイルを収集
    const rootFolder = DriveApp.getFolderById(rootFolderId);
    const candidates = [];
    collectDriveCandidates_(rootFolder, "", cutoffMs, candidates);

    if (candidates.length === 0) {
      props.setProperty("LAST_SYNC_MS", String(nowMs));
      return { ok: true, message: "変更候補はありません（最新状態です）。", changedFiles: [] };
    }

    // 3. Git blob SHA-1 で厳密比較し、本当に変わったファイルだけ blob 作成
    const treeEntries = [];
    const changedFiles = [];

    for (let i = 0; i < candidates.length; i++) {
      const item = candidates[i];
      const bytes = item.file.getBlob().getBytes();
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
      return { ok: true, message: "GitHub 側と内容が完全一致しているためコミット不要でした。", changedFiles: [] };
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
    const msg = changedFiles.length + "件のファイルを GitHub (" + branch + ") にプッシュしました（commit: " + newCommit.sha.slice(0, 7) + "）。GitHub Actions が自動でビルドを開始します。";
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

function collectDriveCandidates_(folder, prefix, cutoffMs, outList) {
  const files = folder.getFiles();
  while (files.hasNext()) {
    const file = files.next();
    if (file.isTrashed()) {
      continue;
    }
    const name = file.getName();
    if (shouldIgnoreFile_(name)) {
      continue;
    }
    const mime = file.getMimeType();
    // Google Docs / Sheets などの仮想ファイルはスキップ
    if (mime && mime.indexOf("application/vnd.google-apps.") === 0) {
      continue;
    }
    const updatedMs = file.getLastUpdated().getTime();
    if (cutoffMs === 0 || updatedMs >= cutoffMs) {
      outList.push({
        path: prefix ? (prefix + "/" + name) : name,
        file: file
      });
    }
  }

  const subfolders = folder.getFolders();
  while (subfolders.hasNext()) {
    const sub = subfolders.next();
    if (sub.isTrashed()) {
      continue;
    }
    const dirName = sub.getName();
    if (IGNORED_DIRS.has(dirName)) {
      continue;
    }
    const nextPrefix = prefix ? (prefix + "/" + dirName) : dirName;
    collectDriveCandidates_(sub, nextPrefix, cutoffMs, outList);
  }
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
