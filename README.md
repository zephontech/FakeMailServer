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

## Endpoints
- **SMTP Listener**: `127.0.0.1:1025`
- **Web Inbox UI**: `http://127.0.0.1:8025/`
- **Default `.eml` Directory**: `.\received-emails\`

