# 3-Account Setup Runbook: Firebase, GCP IAM, Gmail & Apps Script Relay

This runbook details every step required to deploy the email intake pipeline across 3 Google accounts:
- **Dev Account C:** GCP / Firebase project, Firestore Database, IAM Roles, and Service Accounts.
- **Ubuntu Server:** `GnuCashReports` intake service deployment and configuration.
- **Inbox Account A & Inbox Account B:** Gmail filters, Google Apps Script deployment, and time-driven triggers.

---

## 1. Dev Account C: Firebase & GCP IAM Setup

### 1.1 Create Firebase Project & Firestore Database
1. Go to the [Firebase Console](https://console.firebase.google.com/) signed in as **Dev Account C**.
2. Click **Add project** (or **Create a project**).
   - Enter project name: `gnucash-email-intake` (or your preferred project ID).
   - Disable Google Analytics (optional).
   - Click **Create project**.
3. In the Firebase left navigation menu, expand **Build** and select **Firestore Database**.
4. Click **Create database**.
   - **Database ID:** `(default)`
   - **Location:** Choose a region close to your server (e.g., `us-central1`).
   - **Security Rules:** Start in **Production mode**.
   - Click **Create**.

### 1.2 Lock Firestore Security Rules
1. In the Firestore Database section, click the **Rules** tab.
2. Replace all rule content with the following locked configuration (disallows all direct client/web access; only service accounts bypass rule evaluations via IAM):
   ```cel
   rules_version = '2';
   service cloud.firestore {
     match /databases/{database}/documents {
       match /{document=**} {
         allow read, write: if false;
       }
     }
   }
   ```
3. Click **Publish**.

### 1.3 Create Custom IAM Role (`emailIngestWriter`)
1. Open the [GCP Console IAM Roles page](https://console.cloud.google.com/iam-admin/roles) and select your Firebase project (`gnucash-email-intake`).
2. Click **+ CREATE ROLE** at the top bar.
3. Fill in the details:
   - **Title:** `Email Ingest Writer`
   - **Role ID:** `emailIngestWriter`
   - **Role launch stage:** `General Availability`
4. Click **+ ADD PERMISSIONS**.
   - Filter/search for `datastore.entities.create`.
   - Check the checkbox next to `datastore.entities.create`.
   - Click **ADD**.
5. Click **CREATE**.

### 1.4 Create Apps Script Service Account (`email-ingest-writer`)
1. Open the [GCP Console Service Accounts page](https://console.cloud.google.com/iam-admin/serviceaccounts).
2. Click **+ CREATE SERVICE ACCOUNT**.
   - **Service account name:** `email-ingest-writer`
   - **Service account ID:** `email-ingest-writer`
   - Click **CREATE AND CONTINUE**.
3. Under **Grant this service account access to project**:
   - Role dropdown -> select `Custom` -> `Email Ingest Writer` (`projects/<PROJECT_ID>/roles/emailIngestWriter`).
   - Click **CONTINUE**, then click **DONE**.
4. In the Service Accounts list, click on `email-ingest-writer@<PROJECT_ID>.iam.gserviceaccount.com`.
5. Click the **KEYS** tab -> **ADD KEY** -> **Create new key**.
6. Select **JSON**, then click **CREATE**.
7. Save the downloaded JSON file securely on your machine. *This full JSON string will be pasted into Apps Script as `FIREBASE_SA_JSON`.*

### 1.5 Create Server Poller Service Account (`ledger-intake-server`)
1. Return to the [GCP Console Service Accounts page](https://console.cloud.google.com/iam-admin/serviceaccounts).
2. Click **+ CREATE SERVICE ACCOUNT**.
   - **Service account name:** `ledger-intake-server`
   - **Service account ID:** `ledger-intake-server`
   - Click **CREATE AND CONTINUE**.
3. Under **Grant this service account access to project**:
   - Role dropdown -> search and select `Cloud Datastore User` (`roles/datastore.user`).
   - Click **CONTINUE**, then click **DONE**.
4. Click on `ledger-intake-server@<PROJECT_ID>.iam.gserviceaccount.com`.
5. Click the **KEYS** tab -> **ADD KEY** -> **Create new key**.
6. Select **JSON**, then click **CREATE**.
7. Save the downloaded JSON file as `firebase-server-key.json`.

---

## 2. Ubuntu Server Setup (`GnuCashReports`)

1. Copy `firebase-server-key.json` to the server repo directory at `input/firebase-server-key.json`.
2. Set strict file permissions:
   ```bash
   chmod 600 input/firebase-server-key.json
   ```
3. Copy `input/email_intake.example.json` to `input/email_intake.json`:
   ```bash
   cp input/email_intake.example.json input/email_intake.json
   ```
4. Open `input/email_intake.json` and update:
   - `"project_id"`: set to your Firebase project ID (e.g., `"gnucash-email-intake"`).
   - `"account_matchers"`: set `ledger_account_guid` values matching your GnuCash account GUIDs (obtainable via `GET /api/accounts` or opening your GnuCash file).

---

## 3. Inbox Account A & Inbox Account B Setup

*Perform the following steps identically in Inbox Account A (e.g. `personal@gmail.com`) and Inbox Account B (e.g. `secondary@gmail.com`).*

### 3.1 Create Gmail Label & Filter
1. Log into the Gmail inbox account.
2. In the left sidebar, click **+** next to **Labels** to create a new label named `to-ingest`.
3. (Optional) Create a second label named `relayed` (the Apps Script will auto-create this if missing).
4. Go to **Settings** (gear icon) -> **See all settings** -> **Filters and Blocked Addresses** -> **Create a new filter**.
   - **From:** Enter card/bank transaction alert senders (e.g. `alerts@bank.com OR notifications@card.com`).
   - Click **Create filter**.
   - Check **Apply the label:** -> choose `to-ingest`.
   - Check **Never send it to Spam**.
   - Click **Create filter**.

### 3.2 Deploy Google Apps Script (`Code.gs`)
1. Open [Google Apps Script](https://script.google.com) while signed into the inbox account.
2. Click **New project** (top left).
3. Click on **Untitled project** at the top and rename it to `GnuCash Email Intake Relay`.
4. Replace all contents of `Code.gs` with the checked-in code from `scripts/email-intake/Code.gs`.
5. Click **Save** (disk icon or `Cmd+S` / `Ctrl+S`).

### 3.3 Configure Script Properties
1. Click **Project Settings** (gear icon in the left sidebar).
2. Scroll down to the **Script Properties** section.
3. Click **Add script property** for each property listed below:

| Property Name | Required / Default | Example Value | Description |
| :--- | :--- | :--- | :--- |
| `GMAIL_ACCOUNT_LABEL` | **Required** | `personal@gmail.com` | Identifies which inbox account received the email. |
| `INPUT_LABEL` | Optional (default: `to-ingest`) | `to-ingest` | Label applied by Gmail filters for pending emails. |
| `RELAYED_LABEL` | Optional (default: `relayed`) | `relayed` | Label assigned after successful Firestore push. |
| `LOOKBACK_DAYS` | Optional (default: `30`) | `30` | Number of days to search back (`newer_than:Xd`). |
| `FIREBASE_PROJECT_ID` | **Required** | `gnucash-email-intake` | GCP/Firebase project ID. |
| `FIREBASE_COLLECTION` | Optional (default: `incoming_emails`) | `incoming_emails` | Firestore collection name. |
| `FIREBASE_SA_JSON` | **Required** | `{"type":"service_account",...}` | Entire JSON text of `email-ingest-writer` service account key. |

4. Click **Save script properties**.

### 3.4 Authorize and Initial Test Run
1. Click **Editor** (`< >` icon in the left sidebar).
2. In the top toolbar dropdown, select function `testDryRun`.
3. Click **Run**.
   - An **Authorization Required** modal will appear.
   - Click **Review permissions** -> Select your Google account.
   - Click **Advanced** -> Click **Go to GnuCash Email Intake Relay (unsafe)**.
   - Click **Allow**.
4. Check the **Execution log** at the bottom to verify it successfully searches Gmail and logs thread details without errors.
5. In the top toolbar dropdown, select `syncNow` and click **Run** to verify live execution.

### 3.5 Create Time-Driven Trigger
1. Click **Triggers** (alarm clock icon in the left sidebar).
2. Click **+ Add Trigger** (bottom right).
3. Configure the trigger parameters:
   - **Choose which function to run:** `syncNow`
   - **Choose which deployment should run:** `Head`
   - **Select event source:** `Time-driven`
   - **Select type of time based trigger:** `Minutes timer`
   - **Select minute interval:** `Every 15 minutes`
   - **Failure notification settings:** `Notify me immediately`
4. Click **Save**.

---

## 4. Verification & Troubleshooting

### 4.1 End-to-End Verification Flow
1. Send a test email to Inbox Account A (or apply `to-ingest` label to an existing email).
2. Open Apps Script for Account A and run `syncNow()` (or wait for 15-minute trigger).
3. In Gmail, verify that the thread label changes from `to-ingest` to `relayed`.
4. Open the [Firebase Console Firestore Explorer](https://console.firebase.google.com/project/_/firestore/data) -> collection `incoming_emails`.
   - Verify document exists with doc ID matching hex SHA-256 of `personal@gmail.com:msgId`.
5. Trigger server sync (`POST /api/inbox/sync` or click **Sync now** in macOS app).
6. Refresh Firestore Console: verify document was deleted from Firestore.
7. Open macOS app -> **Staging Inbox**: verify transaction candidate appears with unreviewed badge incremented.

### 4.2 Backfilling Older Emails
To process financial alert emails received before the relay was set up:
1. Open Apps Script -> **Project Settings** -> **Script Properties**.
2. Edit `LOOKBACK_DAYS` to a larger value (e.g. `90` or `365`).
3. Apply the `to-ingest` label to historical emails in Gmail.
4. Run `syncNow()`.
5. Reset `LOOKBACK_DAYS` back to `30`.

### 4.3 Re-queueing a Failed or Skipped Email
If an email failed to ingest or needs re-processing:
1. In Gmail, remove the `relayed` label from the thread.
2. Add the `to-ingest` label back to the thread.
3. The next `syncNow()` execution will re-process the email. Duplicate pushes return HTTP 409 (treated as success).

### 4.4 Key Rotation & Security
- **Key Rotation:** If a service account key is compromised, delete the key in GCP Console -> Service Accounts -> Keys, create a new JSON key, and update `FIREBASE_SA_JSON` in Apps Script project settings or `firebase-server-key.json` on the server.
- **Security Reminder:** Never commit `.json` service account keys into version control or paste them into GitHub issues or chat logs.
