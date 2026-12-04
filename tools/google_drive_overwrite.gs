/**
 * LunarTune / Android-toolkits Google Drive 連携用 Google Apps Script (GAS)
 *
 * 対応機能:
 * 1. 音楽ファイルの上書き (action: "overwrite_file" または action 未指定)
 * 2. アプリ全データバックアップの保存 (action: "backup_save")
 * 3. アプリ全データバックアップの取得 (action: "backup_load")
 *
 * デプロイ手順:
 * 1. https://script.google.com/ で新しいプロジェクトを作成し、このコードを貼り付ける
 * 2. 下の SECRET_TOKEN を任意のパスワード文字列に変更する
 * 3. 右上「デプロイ」→「新しいデプロイ」→ 種類:「ウェブアプリ」
 *    - 次のユーザーとして実行: 自分
 *    - アクセスできるユーザー: 全員
 * 4. 表示されたウェブアプリ URL と SECRET_TOKEN をアプリの設定へ入力する
 */

const SECRET_TOKEN = "CHANGE_ME_TO_YOUR_SECRET_TOKEN";
const BACKUP_FOLDER_NAME = "Android-toolkits-backups";
const BACKUP_LATEST_NAME = "backup_latest.json";
const BACKUP_HISTORY_LIMIT = 15;

function doPost(e) {
  try {
    const body = JSON.parse(e.postData.contents || "{}");
    if (!body.token || body.token !== SECRET_TOKEN) {
      return jsonResponse({ ok: false, error: "トークンが一致しません。" });
    }

    const action = String(body.action || "overwrite_file").trim();
    if (action === "backup_save") {
      return handleBackupSave(body);
    }
    if (action === "backup_load") {
      return handleBackupLoad();
    }
    return handleOverwriteFile(body);
  } catch (err) {
    return jsonResponse({ ok: false, error: String(err && err.message ? err.message : err) });
  }
}

function handleOverwriteFile(body) {
  const fileId = String(body.fileId || "").trim();
  const fileName = String(body.fileName || "").trim();
  const mimeType = String(body.mimeType || "audio/ogg").trim();
  const contentBase64 = String(body.contentBase64 || "");

  if (!fileId || !contentBase64) {
    return jsonResponse({ ok: false, error: "fileId またはファイルデータが不足しています。" });
  }

  const existing = DriveApp.getFileById(fileId);
  const targetName = fileName || existing.getName();
  const bytes = Utilities.base64Decode(contentBase64);

  const boundary = "lunartune_" + Utilities.getUuid().replace(/-/g, "");
  const metadataJson = JSON.stringify({ name: targetName });

  const headerPart =
    "--" + boundary + "\r\n" +
    "Content-Type: application/json; charset=UTF-8\r\n\r\n" +
    metadataJson + "\r\n" +
    "--" + boundary + "\r\n" +
    "Content-Type: " + mimeType + "\r\n\r\n";
  const footerPart = "\r\n--" + boundary + "--";

  const payloadBytes = Utilities.newBlob(headerPart).getBytes()
    .concat(bytes)
    .concat(Utilities.newBlob(footerPart).getBytes());

  const url = "https://www.googleapis.com/upload/drive/v3/files/" +
    encodeURIComponent(fileId) + "?uploadType=multipart&fields=id,name,modifiedTime";

  const res = UrlFetchApp.fetch(url, {
    method: "patch",
    contentType: "multipart/related; boundary=" + boundary,
    headers: { Authorization: "Bearer " + ScriptApp.getOAuthToken() },
    payload: payloadBytes,
    muteHttpExceptions: true
  });

  const code = res.getResponseCode();
  const text = res.getContentText();
  if (code < 200 || code >= 300) {
    return jsonResponse({ ok: false, error: "Drive API HTTP " + code + ": " + text.slice(0, 200) });
  }

  const updated = JSON.parse(text);
  return jsonResponse({
    ok: true,
    id: updated.id,
    name: updated.name,
    modifiedTime: updated.modifiedTime
  });
}

function handleBackupSave(body) {
  const backupJson = String(body.backupJson || "");
  if (!backupJson) {
    return jsonResponse({ ok: false, error: "バックアップデータが空です。" });
  }

  const folder = getOrCreateBackupFolder();
  const existingLatest = folder.getFilesByName(BACKUP_LATEST_NAME);
  if (existingLatest.hasNext()) {
    existingLatest.next().setContent(backupJson);
  } else {
    folder.createFile(BACKUP_LATEST_NAME, backupJson, MimeType.PLAIN_TEXT);
  }

  const stamp = Utilities.formatDate(new Date(), "Asia/Tokyo", "yyyyMMdd_HHmmss");
  const historyName = "backup_" + stamp + ".json";
  folder.createFile(historyName, backupJson, MimeType.PLAIN_TEXT);
  pruneOldBackups(folder);

  return jsonResponse({
    ok: true,
    folder: BACKUP_FOLDER_NAME,
    fileName: historyName,
    savedAt: stamp
  });
}

function handleBackupLoad() {
  const folder = getOrCreateBackupFolder();
  const latestIter = folder.getFilesByName(BACKUP_LATEST_NAME);
  let targetFile = latestIter.hasNext() ? latestIter.next() : null;

  if (!targetFile) {
    const historyFiles = listHistoryFiles(folder);
    if (historyFiles.length > 0) {
      targetFile = historyFiles[0];
    }
  }
  if (!targetFile) {
    return jsonResponse({ ok: false, error: "Google Drive にバックアップが見つかりません。" });
  }

  return jsonResponse({
    ok: true,
    fileName: targetFile.getName(),
    modifiedTime: targetFile.getLastUpdated().toISOString(),
    backupJson: targetFile.getBlob().getDataAsString("UTF-8")
  });
}

function getOrCreateBackupFolder() {
  const iter = DriveApp.getFoldersByName(BACKUP_FOLDER_NAME);
  if (iter.hasNext()) {
    return iter.next();
  }
  return DriveApp.createFolder(BACKUP_FOLDER_NAME);
}

function listHistoryFiles(folder) {
  const list = [];
  const iter = folder.getFiles();
  while (iter.hasNext()) {
    const f = iter.next();
    const name = f.getName();
    if (name.indexOf("backup_") === 0 && name !== BACKUP_LATEST_NAME && name.slice(-5) === ".json") {
      list.push(f);
    }
  }
  list.sort(function(a, b) {
    return b.getLastUpdated().getTime() - a.getLastUpdated().getTime();
  });
  return list;
}

function pruneOldBackups(folder) {
  const history = listHistoryFiles(folder);
  for (let i = BACKUP_HISTORY_LIMIT; i < history.length; i++) {
    history[i].setTrashed(true);
  }
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
