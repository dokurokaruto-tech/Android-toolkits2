/**
 * Android-toolkits / LunarTune クラウド Vault 用 Google Apps Script (GAS)
 *
 * 保存先: マイドライブ / My digital record / user data
 * ジャンル別フォルダ構成:
 *   - snapshots/          (全データ統合最新 + history/ に最大50世代)
 *   - tags/               (タグ・カテゴリ・プロンプト・継承関係)
 *   - prompt_builder/     (プロンプトカード・プリセット)
 *   - images/             (画像メタデータ一覧 + media/ にイラスト本体)
 *   - thumbnails/         (media/ にカード・プリセット用サムネイル本体)
 *   - chat/               (AIキャラチャット全セッション・履歴)
 *   - music/              (音楽ライブラリ・プレイリスト)
 *
 * デプロイ手順:
 * 1. https://script.google.com/ でプロジェクトを開き、このコードを貼り付ける
 * 2. 下の SECRET_TOKEN を任意のパスワード文字列に変更する
 * 3. 右上「デプロイ」→「新しいデプロイ」→ 種類:「ウェブアプリ」
 *    - 次のユーザーとして実行: 自分
 *    - アクセスできるユーザー: 全員
 * 4. 発行されたウェブアプリ URL と SECRET_TOKEN をアプリの設定へ入力する
 */

const SECRET_TOKEN = "CHANGE_ME_TO_YOUR_SECRET_TOKEN";
const VAULT_ROOT_FOLDER = "My digital record";
const VAULT_USER_DATA_FOLDER = "user data";
const BACKUP_LATEST_NAME = "user_data_latest.json";
const BACKUP_HISTORY_LIMIT = 50;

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
    if (action === "vault_upload_media") {
      return handleUploadMedia(body);
    }
    if (action === "vault_list_media") {
      return handleListMedia(body);
    }
    if (action === "vault_download_media") {
      return handleDownloadMedia(body);
    }
    if (action === "vault_upload_session") {
      return handleUploadSession();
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

  const userData = getOrCreateUserDataFolder();
  const snapshotsDir = getOrCreateChildFolder(userData, "snapshots");
  const historyDir = getOrCreateChildFolder(snapshotsDir, "history");

  upsertTextFile(snapshotsDir, BACKUP_LATEST_NAME, backupJson);

  const stamp = Utilities.formatDate(new Date(), "Asia/Tokyo", "yyyyMMdd_HHmmss");
  const historyName = "user_data_" + stamp + ".json";
  historyDir.createFile(historyName, backupJson, MimeType.PLAIN_TEXT);
  pruneOldBackups(historyDir);

  // ジャンル別フォルダにも見やすく分割保存する
  try {
    const parsed = JSON.parse(backupJson);
    if (parsed.tag_manager) {
      const tagsDir = getOrCreateChildFolder(userData, "tags");
      upsertTextFile(tagsDir, "tags_latest.json", JSON.stringify(parsed.tag_manager, null, 2));
    }
    if (parsed.prompt_manager || parsed.preset_manager) {
      const pbDir = getOrCreateChildFolder(userData, "prompt_builder");
      if (parsed.prompt_manager) {
        upsertTextFile(pbDir, "prompt_cards_latest.json", JSON.stringify(parsed.prompt_manager, null, 2));
      }
      if (parsed.preset_manager) {
        upsertTextFile(pbDir, "presets_latest.json", JSON.stringify(parsed.preset_manager, null, 2));
      }
    }
    if (parsed.data_manager) {
      const imagesDir = getOrCreateChildFolder(userData, "images");
      upsertTextFile(imagesDir, "images_index_latest.json", JSON.stringify(parsed.data_manager, null, 2));
    }
    if (parsed.chat_sessions) {
      const chatDir = getOrCreateChildFolder(userData, "chat");
      upsertTextFile(chatDir, "chat_sessions_latest.json", JSON.stringify(parsed.chat_sessions, null, 2));
    }
    if (parsed.music_library) {
      const musicDir = getOrCreateChildFolder(userData, "music");
      upsertTextFile(musicDir, "music_library_latest.json", JSON.stringify(parsed.music_library, null, 2));
    }
    if (parsed.diary_entries) {
      const diaryDir = getOrCreateChildFolder(userData, "diary");
      upsertTextFile(diaryDir, "diary_latest.json", JSON.stringify(parsed.diary_entries, null, 2));
    }
  } catch (splitErr) {
    // 統合スナップショット自体は保存済みなので分割失敗は致命傷にしない
  }

  return jsonResponse({
    ok: true,
    folder: VAULT_ROOT_FOLDER + "/" + VAULT_USER_DATA_FOLDER,
    fileName: historyName,
    savedAt: stamp
  });
}

function handleBackupLoad() {
  const userData = getOrCreateUserDataFolder();
  const snapshotsDir = getOrCreateChildFolder(userData, "snapshots");
  let targetFile = findFileByName(snapshotsDir, BACKUP_LATEST_NAME)
    || findFileByName(userData, BACKUP_LATEST_NAME);

  if (!targetFile) {
    const historyDir = getOrCreateChildFolder(snapshotsDir, "history");
    const historyFiles = listJsonFilesDesc(historyDir);
    if (historyFiles.length > 0) {
      targetFile = historyFiles[0];
    }
  }
  if (!targetFile) {
    return jsonResponse({ ok: false, error: "My digital record/user data にバックアップが見つかりません。" });
  }

  return jsonResponse({
    ok: true,
    fileName: targetFile.getName(),
    modifiedTime: targetFile.getLastUpdated().toISOString(),
    backupJson: targetFile.getBlob().getDataAsString("UTF-8")
  });
}

function handleUploadMedia(body) {
  const category = sanitizeCategory(body.category);
  const fileName = String(body.fileName || "").trim();
  const mimeType = String(body.mimeType || "application/octet-stream").trim();
  const contentBase64 = String(body.contentBase64 || "");

  if (!fileName || !contentBase64) {
    return jsonResponse({ ok: false, error: "fileName または contentBase64 が不足しています。" });
  }

  const mediaDir = getOrCreateMediaFolder(category);
  const existing = findFileByName(mediaDir, fileName);
  if (existing) {
    return jsonResponse({ ok: true, id: existing.getId(), fileName: fileName, deduplicated: true });
  }

  const bytes = Utilities.base64Decode(contentBase64);
  const blob = Utilities.newBlob(bytes, mimeType, fileName);
  const created = mediaDir.createFile(blob);
  return jsonResponse({ ok: true, id: created.getId(), fileName: fileName, deduplicated: false });
}

function handleListMedia(body) {
  const category = sanitizeCategory(body.category);
  const mediaDir = getOrCreateMediaFolder(category);
  const files = {};
  const iter = mediaDir.getFiles();
  while (iter.hasNext()) {
    const f = iter.next();
    files[f.getName()] = f.getId();
  }
  return jsonResponse({ ok: true, category: category, files: files });
}

function handleDownloadMedia(body) {
  const category = sanitizeCategory(body.category);
  const fileId = String(body.fileId || "").trim();
  const fileName = String(body.fileName || "").trim();

  let target = null;
  if (fileId) {
    try {
      target = DriveApp.getFileById(fileId);
    } catch (e) {
      target = null;
    }
  }
  if (!target && fileName) {
    const mediaDir = getOrCreateMediaFolder(category);
    target = findFileByName(mediaDir, fileName);
  }
  if (!target) {
    return jsonResponse({ ok: false, error: "指定されたメディアファイルが見つかりません。" });
  }

  const blob = target.getBlob();
  return jsonResponse({
    ok: true,
    id: target.getId(),
    fileName: target.getName(),
    mimeType: blob.getContentType(),
    contentBase64: Utilities.base64Encode(blob.getBytes())
  });
}

function handleUploadSession() {
  const imagesDir = getOrCreateMediaFolder("images");
  const thumbsDir = getOrCreateMediaFolder("thumbnails");
  const diaryDir = getOrCreateMediaFolder("diary");
  return jsonResponse({
    ok: true,
    accessToken: ScriptApp.getOAuthToken(),
    expiresInSec: 3000,
    folders: {
      images: imagesDir.getId(),
      thumbnails: thumbsDir.getId(),
      diary: diaryDir.getId()
    }
  });
}

function sanitizeCategory(raw) {
  const value = String(raw || "images").trim().toLowerCase();
  if (value === "thumbnails" || value === "diary") {
    return value;
  }
  return "images";
}

function getOrCreateUserDataFolder() {
  const root = DriveApp.getRootFolder();
  const recordDir = getOrCreateChildFolder(root, VAULT_ROOT_FOLDER);
  return getOrCreateChildFolder(recordDir, VAULT_USER_DATA_FOLDER);
}

function getOrCreateMediaFolder(category) {
  const userData = getOrCreateUserDataFolder();
  const genreDir = getOrCreateChildFolder(userData, category);
  return getOrCreateChildFolder(genreDir, "media");
}

function getOrCreateChildFolder(parent, name) {
  const iter = parent.getFoldersByName(name);
  if (iter.hasNext()) {
    return iter.next();
  }
  return parent.createFolder(name);
}

function findFileByName(folder, name) {
  const iter = folder.getFilesByName(name);
  return iter.hasNext() ? iter.next() : null;
}

function upsertTextFile(folder, name, content) {
  const existing = findFileByName(folder, name);
  if (existing) {
    existing.setContent(content);
  } else {
    folder.createFile(name, content, MimeType.PLAIN_TEXT);
  }
}

function listJsonFilesDesc(folder) {
  const list = [];
  const iter = folder.getFiles();
  while (iter.hasNext()) {
    const f = iter.next();
    if (f.getName().slice(-5) === ".json") {
      list.push(f);
    }
  }
  list.sort(function(a, b) {
    return b.getLastUpdated().getTime() - a.getLastUpdated().getTime();
  });
  return list;
}

function pruneOldBackups(folder) {
  const history = listJsonFilesDesc(folder);
  for (let i = BACKUP_HISTORY_LIMIT; i < history.length; i++) {
    history[i].setTrashed(true);
  }
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
