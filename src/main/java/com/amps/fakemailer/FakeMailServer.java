package com.amps.fakemailer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JDK 17 local test SMTP server + Mailpit-style Web Inbox UI.
 *
 * Run via executable JAR:
 *   E:\jdk17\bin\java.exe -jar target\fakemailer.jar
 *   E:\jdk17\bin\java.exe -jar target\fakemailer.jar --eml-dir E:\temp\eml-files
 *   E:\jdk17\bin\java.exe -jar target\fakemailer.jar --accept-any-auth
 *   E:\jdk17\bin\java.exe -jar target\fakemailer.jar --user testuser --pass testpass
 */
public class FakeMailServer implements Closeable {

    private static final DateTimeFormatter FILE_TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault());
    private static final Pattern ENCODED_WORD =
            Pattern.compile("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=");
    private static final Pattern SAVED_MSG_ID =
            Pattern.compile(".*-msg-(\\d+)\\.eml$", Pattern.CASE_INSENSITIVE);

    public record Config(
            String bindHost,
            int smtpPort,
            int httpPort,
            String requiredUser,
            String requiredPass,
            boolean acceptAnyAuth,
            Path outputDir,
            int maxMessages,
            boolean loadExisting) {
        public Config(
                String bindHost,
                int smtpPort,
                int httpPort,
                String requiredUser,
                String requiredPass,
                boolean acceptAnyAuth,
                Path outputDir,
                int maxMessages) {
            this(bindHost, smtpPort, httpPort, requiredUser, requiredPass, acceptAnyAuth, outputDir, maxMessages, true);
        }

        public boolean advertiseAuth() {
            return acceptAnyAuth || (requiredUser != null && !requiredUser.isEmpty());
        }

        public boolean requireAuth() {
            return requiredUser != null && !requiredUser.isEmpty();
        }

        public String authModeLabel() {
            if (requireAuth()) {
                return "Auth Required (user: " + requiredUser + ")";
            }
            if (acceptAnyAuth) {
                return "Auth Enabled (Accept Any Credentials)";
            }
            return "Open Relay (No Auth)";
        }
    }

    public record CapturedEmail(
            long id,
            long receivedAtMs,
            String mailFrom,
            List<String> rcptTo,
            String authUser,
            String subject,
            String fromHeader,
            String toHeader,
            String contentType,
            boolean smimeSigned,
            String htmlBody,
            String textBody,
            String rawHeaders,
            byte[] rawBytes,
            String savedFile) {
    }

    private final Config config;
    private final AtomicLong nextId = new AtomicLong(1);
    private final CopyOnWriteArrayList<CapturedEmail> messages = new CopyOnWriteArrayList<>();
    private ExecutorService pool;
    private HttpServer httpServer;
    private ServerSocket smtpSocket;

    public FakeMailServer(Config config) {
        this.config = config;
    }

    public static void main(String[] args) throws Exception {
        Config config = parseArgs(args);
        FakeMailServer server = new FakeMailServer(config);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.awaitTermination();
    }

    public void start() throws IOException {
        int preloaded = 0;
        if (config.outputDir() != null) {
            Files.createDirectories(config.outputDir());
            if (config.loadExisting()) {
                preloaded = loadExistingEmlFiles(config.outputDir());
            }
        }
        pool = Executors.newCachedThreadPool();
        InetAddress bindAddr = InetAddress.getByName(config.bindHost());

        httpServer = HttpServer.create(new InetSocketAddress(bindAddr, config.httpPort()), 0);
        httpServer.setExecutor(pool);
        registerHttpRoutes(httpServer);
        httpServer.start();

        smtpSocket = new ServerSocket(config.smtpPort(), 50, bindAddr);

        int boundSmtp = getBoundSmtpPort();
        int boundHttp = getBoundHttpPort();
        String emlSummary = config.outputDir() == null
                ? "(disabled)"
                : config.outputDir().toAbsolutePath()
                        + (config.loadExisting() ? " (loaded " + preloaded + " existing .eml)" : "");
        System.out.println("==============================================================");
        System.out.println(" FakeMailServer started (Pure Java 17)");
        System.out.println("   SMTP Listener : " + config.bindHost() + ":" + boundSmtp);
        System.out.println("   Web Inbox UI  : http://" + config.bindHost() + ":" + boundHttp + "/");
        System.out.println("   Auth Mode     : " + config.authModeLabel());
        System.out.println("   Saved .eml Dir: " + emlSummary);
        System.out.println("==============================================================");

        pool.submit(this::acceptLoop);
    }

    private void acceptLoop() {
        while (smtpSocket != null && !smtpSocket.isClosed()) {
            try {
                Socket client = smtpSocket.accept();
                client.setSoTimeout(30_000);
                pool.submit(() -> handleSmtpClient(client));
            } catch (IOException ex) {
                if (smtpSocket.isClosed()) {
                    break;
                }
            }
        }
    }

    public void awaitTermination() throws InterruptedException {
        while (smtpSocket != null && !smtpSocket.isClosed()) {
            Thread.sleep(500);
        }
    }

    public int getBoundSmtpPort() {
        return smtpSocket == null ? config.smtpPort() : smtpSocket.getLocalPort();
    }

    public int getBoundHttpPort() {
        return httpServer == null ? config.httpPort() : httpServer.getAddress().getPort();
    }

    public List<CapturedEmail> getMessages() {
        return List.copyOf(messages);
    }

    @Override
    public void close() {
        if (smtpSocket != null) {
            try {
                smtpSocket.close();
            } catch (IOException ignored) {
            }
        }
        if (httpServer != null) {
            httpServer.stop(0);
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    public static Config parseArgs(String[] args) {
        String bind = "127.0.0.1";
        int smtpPort = 1025;
        int httpPort = 8025;
        String user = "";
        String pass = "";
        boolean acceptAnyAuth = false;
        Path outDir = resolveDefaultOutputDir();
        int maxMessages = 500;
        boolean loadExisting = true;

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            int eq = rawArg.indexOf('=');
            String flag = eq > 0 ? rawArg.substring(0, eq) : rawArg;
            String inlineVal = eq > 0 ? rawArg.substring(eq + 1) : null;

            switch (flag) {
                case "--bind" -> bind = inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag);
                case "--smtp-port", "-p" -> smtpPort = Integer.parseInt(inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag));
                case "--http-port", "--web-port" -> httpPort = Integer.parseInt(inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag));
                case "--user" -> user = inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag);
                case "--pass" -> pass = inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag);
                case "--accept-any-auth" -> acceptAnyAuth = inlineVal == null || Boolean.parseBoolean(inlineVal);
                case "--eml-dir", "--dir", "--out", "-o" -> {
                    String val = inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag);
                    outDir = parseOutputDir(val);
                }
                case "--no-load-existing" -> loadExisting = false;
                case "--max-messages" -> maxMessages = Integer.parseInt(inlineVal != null ? inlineVal : nextArgValue(args, ++i, flag));
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + rawArg);
            }
        }
        return new Config(bind, smtpPort, httpPort, user, pass, acceptAnyAuth, outDir, maxMessages, loadExisting);
    }

    private static String nextArgValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static Path resolveDefaultOutputDir() {
        String prop = System.getProperty("fakemailer.eml.dir");
        if (prop == null || prop.isBlank()) {
            prop = System.getProperty("eml.dir");
        }
        if (prop == null || prop.isBlank()) {
            prop = System.getenv("FAKEMAILER_EML_DIR");
        }
        if (prop != null && !prop.isBlank()) {
            return parseOutputDir(prop);
        }
        return Paths.get("received-emails");
    }

    private static Path parseOutputDir(String val) {
        if (val == null || val.isBlank() || "none".equalsIgnoreCase(val.trim())) {
            return null;
        }
        return Paths.get(val.trim());
    }

    private static void printUsage() {
        System.out.println("""
                Usage: java -jar fakemailer.jar [options]
                  --eml-dir, --out, -o <dir|none>  Directory for .eml files (default: ./received-emails,
                                                   or -Deml.dir=<dir> / FAKEMAILER_EML_DIR=<dir>)
                  --no-load-existing               Do not preload existing .eml files from --eml-dir on startup
                  --smtp-port, -p <port>           SMTP port (default: 1025)
                  --http-port <port>               Web UI port (default: 8025)
                  --bind <address>                 Bind address (default: 127.0.0.1)
                  --accept-any-auth                Advertise AUTH PLAIN LOGIN and accept any credentials
                  --user <u> --pass <p>            Require exact SMTP AUTH credentials (rejects others with 535)
                  --max-messages <count>           Max messages retained in Web UI memory (default: 500)
                """);
    }

    // -------------------- SMTP Server --------------------

    private void handleSmtpClient(Socket socket) {
        try (socket;
             InputStream in = new BufferedInputStream(socket.getInputStream());
             OutputStream out = new BufferedOutputStream(socket.getOutputStream())) {

            writeLine(out, "220 localhost ESMTP FakeMailer ready");

            boolean authenticated = false;
            String authUser = null;
            String mailFrom = null;
            List<String> rcptTo = new ArrayList<>();

            String line;
            while ((line = readCrlfLine(in)) != null) {
                String upper = line.toUpperCase(Locale.ROOT);

                if (upper.startsWith("EHLO ") || upper.equals("EHLO")) {
                    mailFrom = null;
                    rcptTo.clear();
                    writeRaw(out, "250-localhost Hello\r\n");
                    writeRaw(out, "250-8BITMIME\r\n");
                    writeRaw(out, "250-SIZE 20971520\r\n");
                    if (config.advertiseAuth()) {
                        writeRaw(out, "250-AUTH PLAIN LOGIN\r\n");
                    }
                    writeLine(out, "250 OK");
                } else if (upper.startsWith("HELO ") || upper.equals("HELO")) {
                    mailFrom = null;
                    rcptTo.clear();
                    writeLine(out, "250 localhost");
                } else if (upper.startsWith("AUTH ")) {
                    if (!config.advertiseAuth()) {
                        writeLine(out, "503 5.5.1 AUTH not enabled on this server");
                        continue;
                    }
                    String rest = line.substring(5).trim();
                    String[] parts = rest.split("\\s+", 2);
                    String mechanism = parts[0].toUpperCase(Locale.ROOT);
                    String initial = parts.length > 1 ? parts[1].trim() : null;

                    String verifiedUser = switch (mechanism) {
                        case "PLAIN" -> handleAuthPlain(in, out, initial);
                        case "LOGIN" -> handleAuthLogin(in, out, initial);
                        default -> {
                            writeLine(out, "504 5.7.4 Unrecognized authentication type");
                            yield null;
                        }
                    };
                    if (verifiedUser != null) {
                        authenticated = true;
                        authUser = verifiedUser;
                        writeLine(out, "235 2.7.0 Authentication successful");
                    }
                } else if (upper.startsWith("MAIL FROM:")) {
                    if (config.requireAuth() && !authenticated) {
                        writeLine(out, "530 5.7.0 Authentication required");
                        continue;
                    }
                    mailFrom = extractAddress(line.substring(10).trim());
                    rcptTo.clear();
                    writeLine(out, "250 2.1.0 OK");
                } else if (upper.startsWith("RCPT TO:")) {
                    if (mailFrom == null) {
                        writeLine(out, "503 5.5.1 Need MAIL FROM first");
                        continue;
                    }
                    rcptTo.add(extractAddress(line.substring(8).trim()));
                    writeLine(out, "250 2.1.5 OK");
                } else if (upper.equals("DATA")) {
                    if (mailFrom == null || rcptTo.isEmpty()) {
                        writeLine(out, "503 5.5.1 Need MAIL FROM and RCPT TO before DATA");
                        continue;
                    }
                    writeLine(out, "354 End data with <CR><LF>.<CR><LF>");
                    byte[] rawMessage = readDataBlock(in);
                    storeCapturedMessage(mailFrom, List.copyOf(rcptTo), authUser, rawMessage);
                    mailFrom = null;
                    rcptTo.clear();
                    writeLine(out, "250 2.0.0 Message accepted for local inspection");
                } else if (upper.equals("RSET")) {
                    mailFrom = null;
                    rcptTo.clear();
                    writeLine(out, "250 2.0.0 OK");
                } else if (upper.startsWith("NOOP")) {
                    writeLine(out, "250 2.0.0 OK");
                } else if (upper.startsWith("VRFY")) {
                    writeLine(out, "252 2.1.5 Cannot VRFY user, but will accept message");
                } else if (upper.equals("QUIT")) {
                    writeLine(out, "221 2.0.0 Bye");
                    break;
                } else {
                    writeLine(out, "500 5.5.1 Command unrecognized");
                }
            }
        } catch (IOException ignored) {
        }
    }

    private String handleAuthPlain(InputStream in, OutputStream out, String initial) throws IOException {
        String b64 = initial;
        if (b64 == null || b64.isEmpty() || "=".equals(b64)) {
            writeLine(out, "334 ");
            b64 = readCrlfLine(in);
            if (b64 == null || "*".equals(b64.trim())) {
                writeLine(out, "501 5.7.0 Authentication cancelled");
                return null;
            }
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(b64.trim());
            int firstNul = -1;
            int secondNul = -1;
            for (int i = 0; i < decoded.length; i++) {
                if (decoded[i] == 0) {
                    if (firstNul == -1) {
                        firstNul = i;
                    } else {
                        secondNul = i;
                        break;
                    }
                }
            }
            if (firstNul == -1 || secondNul == -1) {
                writeLine(out, "535 5.7.8 Invalid AUTH PLAIN payload");
                return null;
            }
            String username = new String(decoded, firstNul + 1, secondNul - firstNul - 1, StandardCharsets.UTF_8);
            String password = new String(decoded, secondNul + 1, decoded.length - secondNul - 1, StandardCharsets.UTF_8);
            return verifyCredentials(out, username, password);
        } catch (IllegalArgumentException ex) {
            writeLine(out, "535 5.7.8 Invalid Base64 in AUTH PLAIN");
            return null;
        }
    }

    private String handleAuthLogin(InputStream in, OutputStream out, String initial) throws IOException {
        String userB64 = initial;
        if (userB64 == null || userB64.isEmpty()) {
            writeLine(out, "334 VXNlcm5hbWU6");
            userB64 = readCrlfLine(in);
            if (userB64 == null || "*".equals(userB64.trim())) {
                writeLine(out, "501 5.7.0 Authentication cancelled");
                return null;
            }
        }
        writeLine(out, "334 UGFzc3dvcmQ6");
        String passB64 = readCrlfLine(in);
        if (passB64 == null || "*".equals(passB64.trim())) {
            writeLine(out, "501 5.7.0 Authentication cancelled");
            return null;
        }
        try {
            String username = new String(Base64.getDecoder().decode(userB64.trim()), StandardCharsets.UTF_8);
            String password = new String(Base64.getDecoder().decode(passB64.trim()), StandardCharsets.UTF_8);
            return verifyCredentials(out, username, password);
        } catch (IllegalArgumentException ex) {
            writeLine(out, "535 5.7.8 Invalid Base64 in AUTH LOGIN");
            return null;
        }
    }

    private String verifyCredentials(OutputStream out, String username, String password) throws IOException {
        if (config.acceptAnyAuth() && !config.requireAuth()) {
            return username.isEmpty() ? "(any)" : username;
        }
        if (config.requiredUser().equals(username) && config.requiredPass().equals(password)) {
            return username;
        }
        System.out.printf("[SMTP AUTH FAILED] user='%s'%n", username);
        writeLine(out, "535 5.7.8 Authentication credentials invalid");
        return null;
    }

    private static String extractAddress(String raw) {
        int lt = raw.indexOf('<');
        int gt = raw.indexOf('>');
        if (lt >= 0 && gt > lt) {
            return raw.substring(lt + 1, gt).trim();
        }
        int space = raw.indexOf(' ');
        return (space > 0 ? raw.substring(0, space) : raw).trim();
    }

    private static String readCrlfLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.UTF_8);
            }
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private static byte[] readDataBlock(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        int b;
        while ((b = in.read()) != -1) {
            lineBuf.write(b);
            if (b == '\n') {
                byte[] line = lineBuf.toByteArray();
                lineBuf.reset();
                if ((line.length == 3 && line[0] == '.' && line[1] == '\r' && line[2] == '\n')
                        || (line.length == 2 && line[0] == '.' && line[1] == '\n')) {
                    break;
                }
                if (line.length >= 2 && line[0] == '.' && line[1] == '.') {
                    out.write(line, 1, line.length - 1);
                } else {
                    out.write(line);
                }
            }
        }
        return out.toByteArray();
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        writeRaw(out, line + "\r\n");
    }

    private static void writeRaw(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    // -------------------- MIME Parsing & Storage --------------------

    private int loadExistingEmlFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        record CandidateEml(Path path, long modifiedMs, String fileName) {}
        List<CandidateEml> candidates = new ArrayList<>();
        long maxFileId = 0;

        try (var stream = Files.list(dir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".eml")) {
                    continue;
                }
                Matcher m = SAVED_MSG_ID.matcher(name);
                if (m.matches()) {
                    try {
                        maxFileId = Math.max(maxFileId, Long.parseLong(m.group(1)));
                    } catch (NumberFormatException ignored) {
                    }
                }
                long modMs = 0L;
                try {
                    modMs = Files.getLastModifiedTime(p).toMillis();
                } catch (IOException ignored) {
                }
                candidates.add(new CandidateEml(p, modMs, name));
            }
        } catch (IOException ex) {
            System.err.println("Warning: could not scan .eml directory " + dir + ": " + ex.getMessage());
            return 0;
        }

        // Sort newest-first to cap at maxMessages, then iterate oldest-to-newest so newest ends at index 0
        candidates.sort((a, b) -> {
            int cmp = Long.compare(b.modifiedMs(), a.modifiedMs());
            return cmp != 0 ? cmp : b.fileName().compareToIgnoreCase(a.fileName());
        });
        int limit = Math.min(candidates.size(), Math.max(0, config.maxMessages()));
        int loaded = 0;
        for (int i = limit - 1; i >= 0; i--) {
            CandidateEml c = candidates.get(i);
            try {
                byte[] rawBytes = Files.readAllBytes(c.path());
                ParsedMime parsed = parseMimeEntity(rawBytes);
                boolean smime = parsed.contentType.toLowerCase(Locale.ROOT).contains("multipart/signed")
                        || parsed.contentType.toLowerCase(Locale.ROOT).contains("pkcs7");
                String fromHeader = parsed.headers.getOrDefault("from", "");
                String toHeader = parsed.headers.getOrDefault("to", "");
                String mailFrom = fromHeader.isBlank() ? "(loaded .eml)" : extractAddress(fromHeader);
                List<String> rcptTo = extractRecipientList(toHeader);

                long id = nextId.getAndIncrement();
                CapturedEmail email = new CapturedEmail(
                        id,
                        c.modifiedMs() > 0 ? c.modifiedMs() : System.currentTimeMillis(),
                        mailFrom,
                        rcptTo,
                        null,
                        parsed.headers.getOrDefault("subject", "(No Subject)"),
                        fromHeader.isBlank() ? mailFrom : fromHeader,
                        toHeader.isBlank() ? String.join(", ", rcptTo) : toHeader,
                        parsed.contentType,
                        smime,
                        parsed.htmlBody,
                        parsed.textBody,
                        parsed.rawHeaderBlock,
                        rawBytes,
                        c.path().toAbsolutePath().toString());
                messages.add(0, email);
                loaded++;
            } catch (IOException ex) {
                System.err.println("Warning: skipping unreadable .eml file " + c.path() + ": " + ex.getMessage());
            }
        }

        if (maxFileId >= nextId.get()) {
            nextId.set(maxFileId + 1);
        }
        return loaded;
    }

    private static List<String> extractRecipientList(String toHeader) {
        if (toHeader == null || toHeader.isBlank()) {
            return List.of("(loaded .eml)");
        }
        List<String> list = new ArrayList<>();
        for (String part : toHeader.split(",")) {
            String addr = extractAddress(part.trim());
            if (!addr.isBlank()) {
                list.add(addr);
            }
        }
        return list.isEmpty() ? List.of(toHeader.trim()) : List.copyOf(list);
    }

    private void storeCapturedMessage(
            String mailFrom, List<String> rcptTo, String authUser, byte[] rawBytes) {
        long id = nextId.getAndIncrement();
        long now = System.currentTimeMillis();
        String savedFile = null;
        if (config.outputDir() != null) {
            try {
                String filename = FILE_TS.format(Instant.ofEpochMilli(now)) + "-msg-" + id + ".eml";
                Path target = config.outputDir().resolve(filename);
                Files.write(target, rawBytes);
                savedFile = target.toAbsolutePath().toString();
            } catch (IOException ex) {
                System.err.println("Warning: could not write .eml file: " + ex.getMessage());
            }
        }

        ParsedMime parsed = parseMimeEntity(rawBytes);
        boolean smime = parsed.contentType.toLowerCase(Locale.ROOT).contains("multipart/signed")
                || parsed.contentType.toLowerCase(Locale.ROOT).contains("pkcs7");

        CapturedEmail email = new CapturedEmail(
                id,
                now,
                mailFrom,
                rcptTo,
                authUser,
                parsed.headers.getOrDefault("subject", "(No Subject)"),
                parsed.headers.getOrDefault("from", mailFrom),
                parsed.headers.getOrDefault("to", String.join(", ", rcptTo)),
                parsed.contentType,
                smime,
                parsed.htmlBody,
                parsed.textBody,
                parsed.rawHeaderBlock,
                rawBytes,
                savedFile);

        // Keep concurrent SMTP sessions and the inbox clear action from racing on the last index.
        synchronized (messages) {
            messages.add(0, email);
            while (messages.size() > Math.max(0, config.maxMessages())) {
                messages.remove(messages.size() - 1);
            }
        }
        System.out.printf("[SMTP ACCEPTED #%d] from=%s to=%s auth=%s subject=\"%s\" (%d bytes)%n",
                id, mailFrom, rcptTo, authUser == null ? "none" : authUser, email.subject(), rawBytes.length);
    }

    private record ParsedMime(
            Map<String, String> headers,
            String rawHeaderBlock,
            String contentType,
            String htmlBody,
            String textBody) {
    }

    private static ParsedMime parseMimeEntity(byte[] bytes) {
        int split = findHeaderBodySplit(bytes);
        int headerEnd = split >= 0 ? split : bytes.length;
        int bodyStart = split >= 0 ? skipLineBreak(bytes, split) : bytes.length;

        String rawHeaderBlock = new String(bytes, 0, headerEnd, StandardCharsets.UTF_8);
        Map<String, String> headers = parseHeaders(rawHeaderBlock);
        String contentType = headers.getOrDefault("content-type", "text/plain; charset=UTF-8");
        String transferEncoding = headers.getOrDefault("content-transfer-encoding", "");

        byte[] bodyBytes = new byte[Math.max(0, bytes.length - bodyStart)];
        if (bodyBytes.length > 0) {
            System.arraycopy(bytes, bodyStart, bodyBytes, 0, bodyBytes.length);
        }

        String lowerCt = contentType.toLowerCase(Locale.ROOT);
        if (lowerCt.startsWith("multipart/")) {
            String boundary = extractParam(contentType, "boundary");
            if (boundary != null && !boundary.isEmpty()) {
                String html = "";
                String text = "";
                for (byte[] part : splitMultipart(bodyBytes, boundary)) {
                    ParsedMime child = parseMimeEntity(part);
                    if (html.isEmpty() && !child.htmlBody.isEmpty()) {
                        html = child.htmlBody;
                    }
                    if (text.isEmpty() && !child.textBody.isEmpty()) {
                        text = child.textBody;
                    }
                }
                return new ParsedMime(headers, rawHeaderBlock, contentType, html, text);
            }
        }

        byte[] decoded = decodeTransferEncoding(bodyBytes, transferEncoding);
        Charset charset = resolveCharset(extractParam(contentType, "charset"));
        String bodyStr = new String(decoded, charset);

        if (lowerCt.startsWith("text/html")) {
            return new ParsedMime(headers, rawHeaderBlock, contentType, bodyStr, "");
        }
        if (lowerCt.startsWith("text/plain") || !lowerCt.contains("pkcs7")) {
            return new ParsedMime(headers, rawHeaderBlock, contentType, "", bodyStr);
        }
        return new ParsedMime(headers, rawHeaderBlock, contentType, "", "");
    }

    private static int findHeaderBodySplit(byte[] b) {
        for (int i = 0; i < b.length - 1; i++) {
            if (b[i] == '\r' && i + 3 < b.length && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') {
                return i;
            }
            if (b[i] == '\n' && b[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static int skipLineBreak(byte[] b, int pos) {
        if (pos + 3 < b.length && b[pos] == '\r' && b[pos + 1] == '\n' && b[pos + 2] == '\r' && b[pos + 3] == '\n') {
            return pos + 4;
        }
        return Math.min(b.length, pos + 2);
    }

    private static Map<String, String> parseHeaders(String headerBlock) {
        Map<String, String> map = new LinkedHashMap<>();
        String[] lines = headerBlock.split("\r?\n");
        String currentKey = null;
        StringBuilder currentVal = new StringBuilder();
        for (String line : lines) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && currentKey != null) {
                currentVal.append(' ').append(line.trim());
            } else {
                if (currentKey != null) {
                    map.putIfAbsent(currentKey, decodeRfc2047(currentVal.toString().trim()));
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    currentKey = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    currentVal.setLength(0);
                    currentVal.append(line.substring(colon + 1).trim());
                } else {
                    currentKey = null;
                }
            }
        }
        if (currentKey != null) {
            map.putIfAbsent(currentKey, decodeRfc2047(currentVal.toString().trim()));
        }
        return map;
    }

    private static String decodeRfc2047(String input) {
        Matcher matcher = ENCODED_WORD.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            Charset cs = resolveCharset(matcher.group(1));
            String enc = matcher.group(2);
            String payload = matcher.group(3);
            String decoded;
            try {
                if ("B".equalsIgnoreCase(enc)) {
                    decoded = new String(Base64.getMimeDecoder().decode(payload), cs);
                } else {
                    decoded = new String(decodeQuotedPrintable(payload.replace('_', ' ').getBytes(StandardCharsets.US_ASCII)), cs);
                }
            } catch (Exception ex) {
                decoded = matcher.group(0);
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(decoded));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String extractParam(String headerVal, String paramName) {
        Pattern p = Pattern.compile("(?i)" + Pattern.quote(paramName) + "\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))");
        Matcher m = p.matcher(headerVal);
        if (m.find()) {
            return m.group(1) != null ? m.group(1) : m.group(2);
        }
        return null;
    }

    private static List<byte[]> splitMultipart(byte[] body, String boundary) {
        String text = new String(body, StandardCharsets.ISO_8859_1);
        String delim = "--" + boundary;
        String[] chunks = text.split(Pattern.quote(delim));
        List<byte[]> parts = new ArrayList<>();
        for (int i = 1; i < chunks.length; i++) {
            String chunk = chunks[i];
            if (chunk.startsWith("--")) {
                break;
            }
            if (chunk.startsWith("\r\n")) {
                chunk = chunk.substring(2);
            } else if (chunk.startsWith("\n")) {
                chunk = chunk.substring(1);
            }
            if (chunk.endsWith("\r\n")) {
                chunk = chunk.substring(0, chunk.length() - 2);
            } else if (chunk.endsWith("\n")) {
                chunk = chunk.substring(0, chunk.length() - 1);
            }
            parts.add(chunk.getBytes(StandardCharsets.ISO_8859_1));
        }
        return parts;
    }

    private static byte[] decodeTransferEncoding(byte[] raw, String encoding) {
        String enc = encoding.trim().toLowerCase(Locale.ROOT);
        try {
            if ("base64".equals(enc)) {
                return Base64.getMimeDecoder().decode(raw);
            }
            if ("quoted-printable".equals(enc)) {
                return decodeQuotedPrintable(raw);
            }
        } catch (Exception ignored) {
        }
        return raw;
    }

    private static byte[] decodeQuotedPrintable(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            int b = raw[i] & 0xFF;
            if (b == '=') {
                if (i + 2 < raw.length && raw[i + 1] == '\r' && raw[i + 2] == '\n') {
                    i += 2;
                } else if (i + 1 < raw.length && raw[i + 1] == '\n') {
                    i += 1;
                } else if (i + 2 < raw.length) {
                    int hi = Character.digit((char) raw[i + 1], 16);
                    int lo = Character.digit((char) raw[i + 2], 16);
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi << 4) + lo);
                        i += 2;
                    } else {
                        out.write(b);
                    }
                } else {
                    out.write(b);
                }
            } else {
                out.write(b);
            }
        }
        return out.toByteArray();
    }

    private static Charset resolveCharset(String name) {
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name.trim());
        } catch (Exception ex) {
            return StandardCharsets.UTF_8;
        }
    }

    // -------------------- Web Inbox UI & JSON API --------------------

    private void registerHttpRoutes(HttpServer http) {
        http.createContext("/", exchange -> {
            if (!"/".equals(exchange.getRequestURI().getPath())) {
                sendText(exchange, 404, "text/plain; charset=UTF-8", "Not found");
                return;
            }
            sendText(exchange, 200, "text/html; charset=UTF-8", WEB_UI_HTML);
        });

        http.createContext("/api/messages", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("DELETE".equalsIgnoreCase(method) && "/api/messages".equals(path)) {
                synchronized (messages) {
                    messages.clear();
                }
                sendText(exchange, 200, "application/json; charset=UTF-8", "{\"cleared\":true}");
                return;
            }
            if ("GET".equalsIgnoreCase(method) && "/api/messages".equals(path)) {
                String emlDirLabel = config.outputDir() == null
                        ? "(disabled)"
                        : config.outputDir().toAbsolutePath().toString();
                StringBuilder json = new StringBuilder();
                json.append("{\"smtpPort\":").append(getBoundSmtpPort())
                        .append(",\"authMode\":").append(jsonQuote(config.authModeLabel()))
                        .append(",\"emlDir\":").append(jsonQuote(emlDirLabel))
                        .append(",\"messages\":[");
                boolean first = true;
                for (CapturedEmail m : messages) {
                    if (!first) json.append(',');
                    first = false;
                    json.append("{\"id\":").append(m.id())
                            .append(",\"receivedAtMs\":").append(m.receivedAtMs())
                            .append(",\"subject\":").append(jsonQuote(m.subject()))
                            .append(",\"from\":").append(jsonQuote(m.fromHeader()))
                            .append(",\"to\":").append(jsonQuote(m.toHeader()))
                            .append(",\"rcptTo\":").append(jsonQuote(String.join(", ", m.rcptTo())))
                            .append(",\"authUser\":").append(jsonQuote(m.authUser() == null ? "" : m.authUser()))
                            .append(",\"smimeSigned\":").append(m.smimeSigned())
                            .append(",\"size\":").append(m.rawBytes().length)
                            .append('}');
                }
                json.append("]}");
                sendText(exchange, 200, "application/json; charset=UTF-8", json.toString());
                return;
            }
            if ("GET".equalsIgnoreCase(method) && path.startsWith("/api/messages/")) {
                String suffix = path.substring("/api/messages/".length());
                boolean downloadRaw = suffix.endsWith("/raw");
                String idPart = downloadRaw ? suffix.substring(0, suffix.length() - 4) : suffix;
                long id;
                try {
                    id = Long.parseLong(idPart);
                } catch (NumberFormatException ex) {
                    sendText(exchange, 400, "application/json; charset=UTF-8", "{\"error\":\"Bad ID\"}");
                    return;
                }
                CapturedEmail found = messages.stream().filter(m -> m.id() == id).findFirst().orElse(null);
                if (found == null) {
                    sendText(exchange, 404, "application/json; charset=UTF-8", "{\"error\":\"Not found\"}");
                    return;
                }
                if (downloadRaw) {
                    exchange.getResponseHeaders().set("Content-Type", "message/rfc822");
                    exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"message-" + id + ".eml\"");
                    exchange.sendResponseHeaders(200, found.rawBytes().length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(found.rawBytes());
                    }
                    return;
                }
                String detailJson = "{\"id\":" + found.id()
                        + ",\"receivedAtMs\":" + found.receivedAtMs()
                        + ",\"subject\":" + jsonQuote(found.subject())
                        + ",\"from\":" + jsonQuote(found.fromHeader())
                        + ",\"mailFrom\":" + jsonQuote(found.mailFrom())
                        + ",\"to\":" + jsonQuote(found.toHeader())
                        + ",\"rcptTo\":" + jsonQuote(String.join(", ", found.rcptTo()))
                        + ",\"authUser\":" + jsonQuote(found.authUser() == null ? "" : found.authUser())
                        + ",\"contentType\":" + jsonQuote(found.contentType())
                        + ",\"smimeSigned\":" + found.smimeSigned()
                        + ",\"size\":" + found.rawBytes().length
                        + ",\"savedFile\":" + jsonQuote(found.savedFile() == null ? "" : found.savedFile())
                        + ",\"htmlBody\":" + jsonQuote(found.htmlBody())
                        + ",\"textBody\":" + jsonQuote(found.textBody())
                        + ",\"rawHeaders\":" + jsonQuote(found.rawHeaders())
                        + "}";
                sendText(exchange, 200, "application/json; charset=UTF-8", detailJson);
                return;
            }
            sendText(exchange, 405, "text/plain; charset=UTF-8", "Method not allowed");
        });
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String jsonQuote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 16).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static final String WEB_UI_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <title>Fake Mail Server - Fake SMTP Inbox</title>
              <style>
                * { box-sizing: border-box; }
                body { margin: 0; font-family: 'Segoe UI', system-ui, sans-serif; background: #f4f6f9; color: #1b2733; height: 100vh; display: flex; flex-direction: column; }
                header { background: #0f2942; color: #fff; padding: 12px 20px; display: flex; align-items: center; justify-content: space-between; gap: 16px; }
                header h1 { margin: 0; font-size: 1.05rem; }
                .meta-bar { display: flex; align-items: center; gap: 10px; font-size: .84rem; }
                .pill { background: #1e466e; padding: 4px 10px; border-radius: 14px; }
                button, a.btn { background: #fff; color: #0f2942; border: 1px solid #cbd5e1; border-radius: 6px; padding: 6px 12px; font: inherit; font-size: .83rem; font-weight: 600; cursor: pointer; text-decoration: none; }
                button:hover, a.btn:hover { background: #e2e8f0; }
                .layout { flex: 1; display: grid; grid-template-columns: 360px minmax(0, 1fr); min-height: 0; }
                .list { border-right: 1px solid #d8e1eb; background: #fff; overflow-y: auto; }
                .msg-item { padding: 12px 16px; border-bottom: 1px solid #edf2f7; cursor: pointer; }
                .msg-item:hover { background: #f8fafc; }
                .msg-item.active { background: #e6f0fa; border-left: 4px solid #0b5cab; padding-left: 12px; }
                .msg-subj { font-weight: 600; font-size: .92rem; margin-bottom: 4px; overflow-wrap: anywhere; }
                .msg-sub { font-size: .8rem; color: #526375; display: flex; justify-content: space-between; gap: 8px; }
                .tag { display: inline-block; font-size: .72rem; padding: 1px 6px; border-radius: 10px; background: #ddf1e6; color: #16543d; font-weight: 600; margin-left: 6px; }
                .detail { display: flex; flex-direction: column; min-height: 0; padding: 18px 22px; gap: 14px; }
                .card { background: #fff; border: 1px solid #d8e1eb; border-radius: 8px; padding: 14px 18px; }
                .kv { display: grid; grid-template-columns: 120px minmax(0, 1fr); gap: 4px 12px; font-size: .85rem; }
                .kv dt { color: #526375; font-weight: 600; }
                .kv dd { margin: 0; overflow-wrap: anywhere; }
                .tabs { display: flex; gap: 8px; }
                .tabs button.active { background: #0f2942; color: #fff; border-color: #0f2942; }
                .viewer { flex: 1; background: #fff; border: 1px solid #d8e1eb; border-radius: 8px; overflow: hidden; display: flex; min-height: 0; }
                iframe { border: 0; width: 100%; height: 100%; }
                pre { margin: 0; padding: 16px; overflow: auto; width: 100%; font-size: .83rem; white-space: pre-wrap; word-break: break-word; }
                .empty { padding: 32px; color: #64748b; text-align: center; }
              </style>
            </head>
            <body>
              <header>
                <div>
                  <h1>Fake Mail Server - Fake SMTP Inbox <span id="count-pill" class="pill">0</span></h1>
                </div>
                <div class="meta-bar">
                  <span id="eml-dir-info" class="pill">.eml dir</span>
                  <span id="smtp-info" class="pill">SMTP</span>
                  <button id="refresh-btn" type="button">Refresh</button>
                  <button id="clear-btn" type="button">Clear all</button>
                </div>
              </header>
              <div class="layout">
                <div class="list" id="msg-list"><div class="empty">Waiting for emails...</div></div>
                <div class="detail" id="detail-pane">
                  <div class="empty">Select a captured email on the left to inspect its HTML, headers, and auth metadata.</div>
                </div>
              </div>
              <script>
                let selectedId = null;
                let activeTab = 'html';
                let currentDetail = null;
                const fmt = new Intl.DateTimeFormat(undefined, {dateStyle: 'short', timeStyle: 'medium'});

                async function loadList() {
                  const r = await fetch('/api/messages');
                  const data = await r.json();
                  document.getElementById('count-pill').textContent = data.messages.length;
                  document.getElementById('smtp-info').textContent = `SMTP :${data.smtpPort} | ${data.authMode}`;
                  const emlEl = document.getElementById('eml-dir-info');
                  emlEl.textContent = `.eml: ${data.emlDir}`;
                  emlEl.title = `Saved .eml location: ${data.emlDir}`;
                  const list = document.getElementById('msg-list');
                  if (!data.messages.length) {
                    list.innerHTML = '<div class="empty">No emails captured yet.</div>';
                    return;
                  }
                  list.replaceChildren(...data.messages.map(m => {
                    const el = document.createElement('div');
                    el.className = 'msg-item' + (m.id === selectedId ? ' active' : '');
                    const subj = document.createElement('div');
                    subj.className = 'msg-subj';
                    subj.textContent = m.subject;
                    if (m.authUser) {
                      const t = document.createElement('span');
                      t.className = 'tag';
                      t.textContent = 'AUTH';
                      subj.appendChild(t);
                    }
                    if (m.smimeSigned) {
                      const s = document.createElement('span');
                      s.className = 'tag';
                      s.textContent = 'S/MIME';
                      subj.appendChild(s);
                    }
                    const sub = document.createElement('div');
                    sub.className = 'msg-sub';
                    const toSpan = document.createElement('span');
                    toSpan.textContent = `To: ${m.rcptTo}`;
                    const tsSpan = document.createElement('span');
                    tsSpan.textContent = fmt.format(m.receivedAtMs);
                    sub.append(toSpan, tsSpan);
                    el.append(subj, sub);
                    el.onclick = () => selectMessage(m.id);
                    return el;
                  }));
                }

                async function selectMessage(id) {
                  selectedId = id;
                  const r = await fetch(`/api/messages/${id}`);
                  if (!r.ok) return;
                  currentDetail = await r.json();
                  renderDetail();
                  loadList();
                }

                function renderDetail() {
                  const m = currentDetail;
                  if (!m) return;
                  const pane = document.getElementById('detail-pane');
                  pane.innerHTML = '';

                  const card = document.createElement('div');
                  card.className = 'card';
                  const h2 = document.createElement('h2');
                  h2.style.margin = '0 0 10px 0';
                  h2.style.fontSize = '1.1rem';
                  h2.textContent = m.subject;
                  const dl = document.createElement('dl');
                  dl.className = 'kv';
                  for (const [k, v] of [
                    ['From', `${m.from} (envelope: ${m.mailFrom})`],
                    ['Envelope To', m.rcptTo],
                    ['To header', m.to],
                    ['SMTP Auth', m.authUser ? `Authenticated as '${m.authUser}'` : 'Unauthenticated'],
                    ['Content-Type', m.contentType + (m.smimeSigned ? ' [S/MIME Signed]' : '')],
                    ['Saved .eml', m.savedFile || '(memory only)']
                  ]) {
                    const dt = document.createElement('dt'); dt.textContent = k;
                    const dd = document.createElement('dd'); dd.textContent = v;
                    dl.append(dt, dd);
                  }
                  card.append(h2, dl);

                  const tabs = document.createElement('div');
                  tabs.className = 'tabs';
                  for (const [id, label] of [['html', 'Rendered HTML'], ['source', 'HTML / Text Source'], ['headers', 'Raw Headers']]) {
                    const b = document.createElement('button');
                    b.textContent = label;
                    if (activeTab === id) b.className = 'active';
                    b.onclick = () => { activeTab = id; renderDetail(); };
                    tabs.appendChild(b);
                  }
                  const dlBtn = document.createElement('a');
                  dlBtn.className = 'btn';
                  dlBtn.href = `/api/messages/${m.id}/raw`;
                  dlBtn.textContent = 'Download .eml';
                  tabs.appendChild(dlBtn);

                  const viewer = document.createElement('div');
                  viewer.className = 'viewer';
                  if (activeTab === 'html') {
                    if (m.htmlBody) {
                      const iframe = document.createElement('iframe');
                      iframe.sandbox = '';
                      iframe.srcdoc = m.htmlBody;
                      viewer.appendChild(iframe);
                    } else {
                      const pre = document.createElement('pre');
                      pre.textContent = m.textBody || '(No HTML body)';
                      viewer.appendChild(pre);
                    }
                  } else if (activeTab === 'source') {
                    const pre = document.createElement('pre');
                    pre.textContent = m.htmlBody || m.textBody || '(Empty body)';
                    viewer.appendChild(pre);
                  } else {
                    const pre = document.createElement('pre');
                    pre.textContent = m.rawHeaders;
                    viewer.appendChild(pre);
                  }

                  pane.append(card, tabs, viewer);
                }

                document.getElementById('refresh-btn').onclick = loadList;
                document.getElementById('clear-btn').onclick = async () => {
                  await fetch('/api/messages', {method: 'DELETE'});
                  selectedId = null;
                  currentDetail = null;
                  document.getElementById('detail-pane').innerHTML = '<div class="empty">Cleared.</div>';
                  loadList();
                };
                setInterval(loadList, 2500);
                loadList();
              </script>
            </body>
            </html>
            """;
}

