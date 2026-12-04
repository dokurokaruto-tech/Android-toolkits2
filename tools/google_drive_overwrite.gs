/**
 * LunarTune Google Drive 上書き用 Google Apps Script (GAS)
 *
 * デプロイ手順:
 * 1. https://script.google.com/ で新しいプロジェクトを作成し、このコードを貼り付ける
 * 2. 下の SECRET_TOKEN を任意のパスワード文字列に変更する
 * 3. 右上「デプロイ」→「新しいデプロイ」→ 種類:「ウェブアプリ」
 *    - 次のユーザーとして実行: 自分
 *    - アクセスできるユーザー: 全員
 * 4. 表示されたウェブアプリ URL と SECRET_TOKEN をアプリの「Drive上書き設定」へ入力する
 */

const SECRET_TOKEN = "CHANGE_ME_TO_YOUR_SECRET_TOKEN";

function doPost(e) {
  try {
    const body = JSON.parse(e.postData.contents || "{}");
    if (!body.token || body.token !== SECRET_TOKEN) {
      return jsonResponse({ ok: false, error: "トークンが一致しません。" });
    }

    const fileId = String(body.fileId || "").trim();
    const fileName = String(body.fileName || "").trim();
    const mimeType = String(body.mimeType || "audio/ogg").trim();
    const contentBase64 = String(body.contentBase64 || "");

    if (!fileId || !contentBase64) {
      return jsonResponse({ ok: false, error: "fileId またはファイルデータが不足しています。" });
    }

    // Drive スコープを明示的に有効化し、対象ファイルへのアクセス権を確認する
    const existing = DriveApp.getFileById(fileId);
    const targetName = fileName || existing.getName();
    const bytes = Utilities.base64Decode(contentBase64);

    // 同一 fileId のままバイナリとファイル名を上書きするため Drive API v3 multipart PATCH を使う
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
  } catch (err) {
    return jsonResponse({ ok: false, error: String(err && err.message ? err.message : err) });
  }
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
