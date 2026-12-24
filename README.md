# FakeMailServer

`FakeMailServer` (`com.amps:fakemailserver:1.0.0`) is a zero-dependency Java 17 local test SMTP server and Mailpit-style Web Inbox UI (`target/fakemailer.jar`) for jumpbox and dev testing.

## Prerequisites and build

Configure Java 17 or newer before launching. The script uses JAVA_HOME when set and otherwise looks for java.exe on PATH. It leaves your environment unchanged.

Run these examples from the FakeMailServer directory. Building requires a JDK and Maven on PATH. The launcher builds automatically when the JAR is missing or outdated or when you pass -Rebuild.

```powershell
mvn clean package
```

## Run

### 1. Open Relay (No Auth — default)
```powershell
.\start-fakemail.ps1
```

### 2. Specify Custom `.eml` Directory on Startup
By default, `.eml` files are saved to (and preloaded from) `received-emails`. Override the location via `-EmlDir` (or `--eml-dir`, `-Deml.dir`, or `FAKEMAILER_EML_DIR`; pass `none` for memory-only mode):
```powershell
.\start-fakemail.ps1 -EmlDir ".\test-emails"
```
Skip preloading existing `.eml` files already in that folder on startup:
```powershell
.\start-fakemail.ps1 -EmlDir ".\test-emails" -NoLoadExisting
```

### 3. Accept Any `AUTH PLAIN` / `AUTH LOGIN` Credentials
```powershell
.\start-fakemail.ps1 -AcceptAnyAuth
```

### 4. Enforce Specific SMTP Credentials (rejects unauthenticated with `530`, wrong password with `535`)
```powershell
.\start-fakemail.ps1 -User "testuser" -Pass "testpass"
```

### Direct JAR / JVM Invocation
```powershell
java -jar .\target\fakemailer.jar --smtp-port 1025 --http-port 8025 --eml-dir ".\test-emails"
```
Or via JVM system property (e.g. in NetBeans VM Options):
```powershell
java -Deml.dir=".\test-emails" -jar .\target\fakemailer.jar
```

## Test a large Mass Mailer campaign

Start the server with a new capture directory for each run. The following command keeps the newest 500 messages in the web inbox and writes each captured message to disk.

```powershell
java -jar .\target\fakemailer.jar --smtp-port 1025 --http-port 8025 --max-messages 500 --eml-dir ".\run-01"
```

Point Mass Mailer at `127.0.0.1:1025` on the same machine. For a five-thread test, use the 2,050-row `recipients-2000.csv` fixture from Zephon Mass Mailer. After validation, 2,000 unique valid addresses remain. Select **Maximum speed** for the local test and check the final SMTP counts.

The inbox limit controls the number of messages shown in memory. SMTP continues accepting mail when the inbox fills. With five concurrent deliveries, the server updates the inbox and trims old entries together. Count saved files in the new directory to check the full run.

```powershell
(Get-ChildItem -LiteralPath .\run-01 -Filter *.eml -File).Count
```

If a client loses the final SMTP confirmation, a capture may already exist. Check the saved message before retrying. Clearing the web inbox leaves saved files on disk.

## Endpoints
- **SMTP Listener**: `127.0.0.1:1025`
- **Web Inbox UI**: `http://127.0.0.1:8025/`
- **Default `.eml` Directory**: `.\received-emails\`

