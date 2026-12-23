const assert = require("assert");
const test = require("node:test");
const {
  sanitizeHtml,
  truncateBodies,
  buildDocId,
  buildQuery,
  buildFirestoreDocument
} = require("./Code.gs");

test("sanitizeHtml - strips script, style, comments, and data URIs", () => {
  const inputHtml = `
    <html>
      <head>
        <style>body { color: red; }</style>
        <script>alert('xss');</script>
      </head>
      <body>
        <!-- This is a secret comment -->
        <p>Your purchase of $42.50 at Amazon</p>
        <img src="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==" alt="logo" />
        <img src="data:image/jpeg;base64,/9j/4AAQSkZJRgABAQ\nAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQ==" alt="multiline" />
        <script type="text/javascript">console.log("nested");</script>
      </body>
    </html>
  `;

  const clean = sanitizeHtml(inputHtml);

  assert.strictEqual(clean.includes("<script"), false);
  assert.strictEqual(clean.includes("alert('xss')"), false);
  assert.strictEqual(clean.includes("<style"), false);
  assert.strictEqual(clean.includes("color: red"), false);
  assert.strictEqual(clean.includes("secret comment"), false);
  assert.strictEqual(clean.includes("data:image"), false);
  assert.strictEqual(clean.includes("Your purchase of $42.50 at Amazon"), true);
});

test("truncateBodies - under limit requires no truncation", () => {
  const result = truncateBodies("Hello plain", "<p>Hello html</p>", 200000);
  assert.strictEqual(result.plainBody, "Hello plain");
  assert.strictEqual(result.htmlBody, "<p>Hello html</p>");
  assert.strictEqual(result.bodyTruncated, false);
});

test("truncateBodies - truncates htmlBody when combined exceeds limit", () => {
  const plain = "A".repeat(100);
  const html = "B".repeat(200);
  const result = truncateBodies(plain, html, 250);

  assert.strictEqual(result.plainBody, plain);
  assert.strictEqual(result.htmlBody, "B".repeat(150));
  assert.strictEqual(result.plainBody.length + result.htmlBody.length, 250);
  assert.strictEqual(result.bodyTruncated, true);
});

test("truncateBodies - truncates plainBody and clears htmlBody when plain exceeds limit", () => {
  const plain = "A".repeat(300);
  const html = "B".repeat(200);
  const result = truncateBodies(plain, html, 250);

  assert.strictEqual(result.plainBody, "A".repeat(250));
  assert.strictEqual(result.htmlBody, "");
  assert.strictEqual(result.bodyTruncated, true);
});

test("buildDocId - computes correct lowercase hex SHA-256", () => {
  const expected = require("crypto")
    .createHash("sha256")
    .update("personal@gmail.com:msg123")
    .digest("hex");

  const docId = buildDocId("personal@gmail.com", "msg123");
  assert.strictEqual(docId, expected);
  assert.strictEqual(docId, docId.toLowerCase());
  assert.strictEqual(docId.length, 64);
});

test("buildQuery - formats Gmail query correctly", () => {
  assert.strictEqual(buildQuery("to-ingest", "30"), 'label:"to-ingest" newer_than:30d');
  assert.strictEqual(buildQuery("my-label", "14"), 'label:"my-label" newer_than:14d');
});

test("buildFirestoreDocument - constructs exact REST payload", () => {
  const msgData = {
    gmailAccount: "personal@gmail.com",
    messageId: "msg123",
    threadId: "thread456",
    from: "Bank <alerts@bank.com>",
    to: "personal@gmail.com",
    subject: "Card Alert",
    receivedAt: "2025-01-15T10:00:00.000Z",
    plainBody: "Spent $50",
    htmlBody: "<p>Spent $50</p>",
    bodyTruncated: false,
    pushedAt: "2025-01-15T10:05:00.000Z"
  };

  const doc = buildFirestoreDocument(msgData);

  assert.deepStrictEqual(doc, {
    fields: {
      gmailAccount: { stringValue: "personal@gmail.com" },
      messageId: { stringValue: "msg123" },
      threadId: { stringValue: "thread456" },
      from: { stringValue: "Bank <alerts@bank.com>" },
      to: { stringValue: "personal@gmail.com" },
      subject: { stringValue: "Card Alert" },
      receivedAt: { stringValue: "2025-01-15T10:00:00.000Z" },
      plainBody: { stringValue: "Spent $50" },
      htmlBody: { stringValue: "<p>Spent $50</p>" },
      bodyTruncated: { booleanValue: false },
      pushedAt: { stringValue: "2025-01-15T10:05:00.000Z" }
    }
  });
});
