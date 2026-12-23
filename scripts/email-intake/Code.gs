/**
 * GnuCash Email Intake Relay - Google Apps Script
 *
 * Pushes financial alert emails matching INPUT_LABEL into Firebase Firestore
 * using GCP Service Account JWT authentication (RS256).
 */

/**
 * Main scheduled entrypoint.
 */
function syncNow() {
  const props = PropertiesService.getScriptProperties().getProperties();
  const gmailAccount = props.GMAIL_ACCOUNT_LABEL;
  if (!gmailAccount) {
    throw new Error("Missing GMAIL_ACCOUNT_LABEL script property.");
  }
  const inputLabelName = props.INPUT_LABEL || "to-ingest";
  const relayedLabelName = props.RELAYED_LABEL || "relayed";
  const lookbackDays = props.LOOKBACK_DAYS || "30";
  const projectId = props.FIREBASE_PROJECT_ID;
  if (!projectId) {
    throw new Error("Missing FIREBASE_PROJECT_ID script property.");
  }
  const databaseId = props.FIREBASE_DATABASE_ID || "(default)";
  const collection = props.FIREBASE_COLLECTION || "incoming_emails";
  const saJsonStr = props.FIREBASE_SA_JSON;
  if (!saJsonStr) {
    throw new Error("Missing FIREBASE_SA_JSON script property.");
  }

  const sa = JSON.parse(saJsonStr);
  const accessToken = getAccessToken(sa);

  const inputLabel = GmailApp.getUserLabelByName(inputLabelName);
  if (!inputLabel) {
    Logger.log('Input label "' + inputLabelName + '" not found in Gmail.');
    return;
  }
  let relayedLabel = GmailApp.getUserLabelByName(relayedLabelName);
  if (!relayedLabel) {
    relayedLabel = GmailApp.createLabel(relayedLabelName);
  }

  const query = buildQuery(inputLabelName, lookbackDays);
  const threads = GmailApp.search(query, 0, 50);
  Logger.log('Found ' + threads.length + ' thread(s) for query: ' + query);

  for (let i = 0; i < threads.length; i++) {
    const thread = threads[i];
    const messages = thread.getMessages();
    let allSucceeded = true;

    for (let j = 0; j < messages.length; j++) {
      const msg = messages[j];
      const messageId = msg.getId();
      const threadId = thread.getId();
      const docId = buildDocId(gmailAccount, messageId);

      const rawPlain = msg.getPlainBody() || "";
      const rawHtml = msg.getBody() || "";
      const cleanHtml = sanitizeHtml(rawHtml);
      const bodies = truncateBodies(rawPlain, cleanHtml, 200000);

      const docPayload = buildFirestoreDocument({
        gmailAccount: gmailAccount,
        messageId: messageId,
        threadId: threadId,
        from: msg.getFrom() || "",
        to: msg.getTo() || "",
        subject: msg.getSubject() || "",
        receivedAt: msg.getDate() ? msg.getDate().toISOString() : new Date().toISOString(),
        plainBody: bodies.plainBody,
        htmlBody: bodies.htmlBody,
        bodyTruncated: bodies.bodyTruncated,
        pushedAt: new Date().toISOString()
      });

      const result = pushToFirestore(projectId, collection, docId, docPayload, accessToken, databaseId);
      if (!result.success) {
        allSucceeded = false;
        Logger.log('Message ' + messageId + ' in thread ' + threadId + ' failed to push (HTTP ' + result.statusCode + ').');
      }
    }

    if (allSucceeded) {
      thread.removeLabel(inputLabel);
      thread.addLabel(relayedLabel);
      Logger.log('Thread ' + thread.getId() + ' processed successfully. Removed label "' + inputLabelName + '" and added "' + relayedLabelName + '".');
    } else {
      Logger.log('Thread ' + thread.getId() + ' had message failures; retaining label "' + inputLabelName + '".');
    }
  }
}

/**
 * Dry-run entrypoint for testing without modifying Firestore or Gmail labels.
 */
function testDryRun() {
  const props = PropertiesService.getScriptProperties().getProperties();
  const gmailAccount = props.GMAIL_ACCOUNT_LABEL || "test@example.com";
  const inputLabelName = props.INPUT_LABEL || "to-ingest";
  const lookbackDays = props.LOOKBACK_DAYS || "30";

  const query = buildQuery(inputLabelName, lookbackDays);
  const threads = GmailApp.search(query, 0, 50);
  Logger.log('[DRY RUN] Found ' + threads.length + ' thread(s) for query: ' + query);

  for (let i = 0; i < threads.length; i++) {
    const thread = threads[i];
    const messages = thread.getMessages();
    Logger.log('[DRY RUN] Thread ' + (i + 1) + '/' + threads.length + ' (ID: ' + thread.getId() + ') has ' + messages.length + ' message(s). Subject: "' + thread.getFirstMessageSubject() + '"');

    for (let j = 0; j < messages.length; j++) {
      const msg = messages[j];
      const messageId = msg.getId();
      const docId = buildDocId(gmailAccount, messageId);
      const rawPlain = msg.getPlainBody() || "";
      const rawHtml = msg.getBody() || "";
      const cleanHtml = sanitizeHtml(rawHtml);
      const bodies = truncateBodies(rawPlain, cleanHtml, 200000);

      Logger.log('  Message ' + (j + 1) + ': ID=' + messageId + ', docId=' + docId + ', From="' + msg.getFrom() + '"');
      Logger.log('  Plain length: ' + bodies.plainBody.length + ', HTML length: ' + bodies.htmlBody.length + ', Truncated: ' + bodies.bodyTruncated);
      Logger.log('  Plain preview: ' + bodies.plainBody.substring(0, 100).replace(/\n/g, " "));
    }
  }
}

/**
 * Fetches OAuth2 access token using RS256 JWT assertion from Service Account credentials,
 * with 50-minute caching via CacheService.
 */
function getAccessToken(sa) {
  const cache = CacheService.getScriptCache();
  const cachedToken = cache.get("FIRESTORE_ACCESS_TOKEN");
  if (cachedToken) {
    return cachedToken;
  }
  const token = fetchAccessTokenFromJwt(sa);
  cache.put("FIRESTORE_ACCESS_TOKEN", token, 3000);
  return token;
}

/**
 * Generates JWT and exchanges it for an OAuth2 access token at token_uri.
 */
function fetchAccessTokenFromJwt(sa) {
  const now = Math.floor(Date.now() / 1000);
  const tokenUri = sa.token_uri || "https://oauth2.googleapis.com/token";

  const header = { alg: "RS256", typ: "JWT" };
  const payload = {
    iss: sa.client_email,
    sub: sa.client_email,
    aud: tokenUri,
    iat: now,
    exp: now + 3600,
    scope: "https://www.googleapis.com/auth/datastore"
  };

  const encodedHeader = base64UrlEncode(JSON.stringify(header));
  const encodedPayload = base64UrlEncode(JSON.stringify(payload));
  const unsignedJwt = encodedHeader + "." + encodedPayload;

  const signatureBytes = Utilities.computeRsaSha256Signature(unsignedJwt, sa.private_key);
  const encodedSignature = base64UrlEncode(signatureBytes);
  const jwtAssertion = unsignedJwt + "." + encodedSignature;

  const response = UrlFetchApp.fetch(tokenUri, {
    method: "post",
    contentType: "application/x-www-form-urlencoded",
    payload: {
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: jwtAssertion
    },
    muteHttpExceptions: true
  });

  const statusCode = response.getResponseCode();
  const responseText = response.getContentText();
  if (statusCode !== 200) {
    throw new Error("OAuth token exchange failed (HTTP " + statusCode + "): " + responseText);
  }

  const data = JSON.parse(responseText);
  if (!data.access_token) {
    throw new Error("OAuth response missing access_token: " + responseText);
  }
  return data.access_token;
}

/**
 * Helper to base64url-encode strings or byte arrays (removes trailing '=').
 */
function base64UrlEncode(input) {
  const encoded = Utilities.base64EncodeWebSafe(input);
  return encoded.replace(/=+$/, "");
}

/**
 * Executes Firestore REST POST document creation.
 * Treats HTTP 200, 201, and 409 (ALREADY_EXISTS) as success.
 */
function pushToFirestore(projectId, collection, docId, docPayload, accessToken, databaseId) {
  const dbId = databaseId || "(default)";
  const url = "https://firestore.googleapis.com/v1/projects/" + projectId + "/databases/" + dbId + "/documents/" + collection + "?documentId=" + docId;
  const response = UrlFetchApp.fetch(url, {
    method: "post",
    contentType: "application/json",
    headers: {
      Authorization: "Bearer " + accessToken
    },
    payload: JSON.stringify(docPayload),
    muteHttpExceptions: true
  });

  const statusCode = response.getResponseCode();
  if (statusCode === 200 || statusCode === 201 || statusCode === 409) {
    return { success: true, statusCode: statusCode };
  } else {
    Logger.log("Firestore push failed for docId " + docId + ": HTTP " + statusCode + " - " + response.getContentText());
    return { success: false, statusCode: statusCode, body: response.getContentText() };
  }
}

// ============================================================================
// Pure Helper Functions (Testable locally or in Apps Script)
// ============================================================================

/**
 * Sanitizes HTML content by removing:
 * 1. <script>...</script> tags and inline script content
 * 2. <style>...</style> tags and inline style content
 * 3. HTML comments <!-- ... -->
 * 4. Inline base64 data:image URIs
 */
function sanitizeHtml(html) {
  if (!html) return "";
  let clean = html;
  // Strip <script>...</script>
  clean = clean.replace(/<script\b[\s\S]*?<\/script>/gi, "");
  // Strip <style>...</style>
  clean = clean.replace(/<style\b[\s\S]*?<\/style>/gi, "");
  // Strip HTML comments <!-- ... -->
  clean = clean.replace(/<!--[\s\S]*?-->/g, "");
  // Strip inline data:image URIs including multiline base64 payloads
  clean = clean.replace(/data:image\/[^"'>)\]]+/gi, "");
  return clean;
}

/**
 * Truncates plainBody and htmlBody so combined size stays <= maxCombinedLength (default 200,000).
 * Preserves plainBody first, using remaining budget for htmlBody.
 * Returns { plainBody, htmlBody, bodyTruncated }.
 */
function truncateBodies(plainBody, htmlBody, maxCombinedLength) {
  const maxCombined = maxCombinedLength || 200000;
  let plain = plainBody || "";
  let html = htmlBody || "";
  let truncated = false;

  if (plain.length > maxCombined) {
    plain = plain.substring(0, maxCombined);
    html = "";
    truncated = true;
  } else {
    const remainingBudget = maxCombined - plain.length;
    if (html.length > remainingBudget) {
      html = html.substring(0, remainingBudget);
      truncated = true;
    }
  }

  return {
    plainBody: plain,
    htmlBody: html,
    bodyTruncated: truncated
  };
}

/**
 * Computes deterministic lowercase hex SHA-256 docId from `${gmailAccount}:${messageId}`.
 * Supports both Google Apps Script (Utilities.computeDigest) and Node.js environment (crypto).
 */
function buildDocId(gmailAccount, messageId) {
  const input = gmailAccount + ":" + messageId;
  if (typeof Utilities !== "undefined" && Utilities.computeDigest) {
    const digest = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, input);
    let hex = "";
    for (let i = 0; i < digest.length; i++) {
      const byteVal = digest[i] < 0 ? digest[i] + 256 : digest[i];
      const byteHex = byteVal.toString(16);
      hex += byteHex.length === 1 ? "0" + byteHex : byteHex;
    }
    return hex;
  } else if (typeof require !== "undefined") {
    const crypto = require("crypto");
    return crypto.createHash("sha256").update(input).digest("hex");
  } else {
    throw new Error("No SHA-256 implementation available.");
  }
}

/**
 * Builds Gmail search query string for a given input label and lookback window in days.
 */
function buildQuery(inputLabel, lookbackDays) {
  const label = inputLabel || "to-ingest";
  const days = lookbackDays || "30";
  return 'label:"' + label + '" newer_than:' + days + 'd';
}

/**
 * Constructs exact Firestore REST API document JSON payload matching Ticket 03 schema.
 */
function buildFirestoreDocument(msgData) {
  return {
    fields: {
      gmailAccount: { stringValue: msgData.gmailAccount || "" },
      messageId: { stringValue: msgData.messageId || "" },
      threadId: { stringValue: msgData.threadId || "" },
      from: { stringValue: msgData.from || "" },
      to: { stringValue: msgData.to || "" },
      subject: { stringValue: msgData.subject || "" },
      receivedAt: { stringValue: msgData.receivedAt || new Date().toISOString() },
      plainBody: { stringValue: msgData.plainBody || "" },
      htmlBody: { stringValue: msgData.htmlBody || "" },
      bodyTruncated: { booleanValue: Boolean(msgData.bodyTruncated) },
      pushedAt: { stringValue: msgData.pushedAt || new Date().toISOString() }
    }
  };
}

// Module export for local testing with Node.js
if (typeof module !== "undefined" && module.exports) {
  module.exports = {
    sanitizeHtml: sanitizeHtml,
    truncateBodies: truncateBodies,
    buildDocId: buildDocId,
    buildQuery: buildQuery,
    buildFirestoreDocument: buildFirestoreDocument
  };
}
