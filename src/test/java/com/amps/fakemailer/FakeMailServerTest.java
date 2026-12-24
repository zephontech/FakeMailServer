package com.amps.fakemailer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FakeMailServerTest {

    @TempDir
    Path tempDir;

    @Test
    void acceptsUnauthenticatedHtmlEmailInOpenRelayModeAndServesWebUi() throws Exception {
        var config = new FakeMailServer.Config("127.0.0.1", 0, 0, "", "", false, tempDir, 50);
        try (var server = new FakeMailServer(config)) {
            server.start();
            try (Socket sock = new Socket("127.0.0.1", server.getBoundSmtpPort());
                 BufferedReader r = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                 PrintWriter w = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true)) {

                assertTrue(r.readLine().startsWith("220 "));
                w.print("EHLO localhost\r\n"); w.flush();
                readEhlo(r);
                w.print("MAIL FROM:<amps-noreply@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("RCPT TO:<user1@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("DATA\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("354 "));
                w.print("From: amps-noreply@dla.mil\r\n");
                w.print("To: user1@dla.mil\r\n");
                w.print("Subject: Open Relay Test\r\n");
                w.print("Content-Type: text/html; charset=UTF-8\r\n\r\n");
                w.print("<h1>Hello Open Relay</h1>\r\n.\r\n");
                w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("QUIT\r\n"); w.flush();
            }

            assertEquals(1, server.getMessages().size());
            assertEquals("Open Relay Test", server.getMessages().get(0).subject());
            assertTrue(server.getMessages().get(0).htmlBody().contains("<h1>Hello Open Relay</h1>"));

            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> ui = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getBoundHttpPort() + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ui.statusCode());
            assertTrue(ui.body().contains("Fake Mail Server - Fake SMTP Inbox"));

            HttpResponse<String> api = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getBoundHttpPort() + "/api/messages")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, api.statusCode());
            assertTrue(api.body().contains("Open Relay Test"));
            assertTrue(api.body().contains("\"emlDir\":"));
        }
    }

    @Test
    void enforcesAuthPlainAndRejectsUnauthenticatedOrWrongCredentials() throws Exception {
        var config = new FakeMailServer.Config("127.0.0.1", 0, 0, "smtpuser", "smtppass", false, null, 50);
        try (var server = new FakeMailServer(config)) {
            server.start();
            try (Socket sock = new Socket("127.0.0.1", server.getBoundSmtpPort());
                 BufferedReader r = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                 PrintWriter w = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true)) {

                assertTrue(r.readLine().startsWith("220 "));
                w.print("EHLO localhost\r\n"); w.flush();
                readEhlo(r);

                // 1. Unauthenticated MAIL FROM -> 530
                w.print("MAIL FROM:<amps@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("530 "));

                // 2. Wrong password -> 535
                String badPlain = Base64.getEncoder().encodeToString("\0smtpuser\0wrong".getBytes(StandardCharsets.UTF_8));
                w.print("AUTH PLAIN " + badPlain + "\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("535 "));

                // 3. Valid AUTH PLAIN -> 235
                String goodPlain = Base64.getEncoder().encodeToString("\0smtpuser\0smtppass".getBytes(StandardCharsets.UTF_8));
                w.print("AUTH PLAIN " + goodPlain + "\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("235 "));

                w.print("MAIL FROM:<amps@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("RCPT TO:<target@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("DATA\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("354 "));
                w.print("Subject: Auth Success\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n<p>Authenticated</p>\r\n.\r\n");
                w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("QUIT\r\n"); w.flush();
            }

            assertEquals(1, server.getMessages().size());
            assertEquals("smtpuser", server.getMessages().get(0).authUser());
        }
    }

    @Test
    void supportsCustomEmlDirectoryOnStartupViaCliAndSystemPropertyAndPreloadsExistingEmlFiles() throws Exception {
        Path customEmlDir = tempDir.resolve("custom-inbox").resolve("emls");

        // 1. Verify CLI --eml-dir, inline --eml-dir=..., none, and -Deml.dir system property
        var parsedCli = FakeMailServer.parseArgs(new String[]{
            "--smtp-port", "0", "--http-port=0", "--eml-dir", customEmlDir.toString()
        });
        assertEquals(customEmlDir, parsedCli.outputDir());
        assertTrue(parsedCli.loadExisting());

        var parsedNone = FakeMailServer.parseArgs(new String[]{"--eml-dir=none", "--no-load-existing"});
        assertNull(parsedNone.outputDir());
        assertFalse(parsedNone.loadExisting());

        System.setProperty("eml.dir", customEmlDir.toString());
        try {
            var parsedSysProp = FakeMailServer.parseArgs(new String[]{});
            assertEquals(customEmlDir, parsedSysProp.outputDir());
        } finally {
            System.clearProperty("eml.dir");
        }

        // 2. Start server with custom --eml-dir (auto-creates nested folder and writes .eml)
        try (var server1 = new FakeMailServer(parsedCli)) {
            server1.start();
            assertTrue(Files.isDirectory(customEmlDir));
            try (Socket sock = new Socket("127.0.0.1", server1.getBoundSmtpPort());
                 BufferedReader r = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                 PrintWriter w = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true)) {
                assertTrue(r.readLine().startsWith("220 "));
                w.print("EHLO localhost\r\n"); w.flush();
                readEhlo(r);
                w.print("MAIL FROM:<sender@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("RCPT TO:<recipient@dla.mil>\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("DATA\r\n"); w.flush();
                assertTrue(r.readLine().startsWith("354 "));
                w.print("From: sender@dla.mil\r\nTo: recipient@dla.mil\r\nSubject: Persisted EML\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n<p>Saved to custom dir</p>\r\n.\r\n");
                w.flush();
                assertTrue(r.readLine().startsWith("250 "));
                w.print("QUIT\r\n"); w.flush();
            }
        }

        List<Path> savedFiles;
        try (Stream<Path> s = Files.list(customEmlDir)) {
            savedFiles = s.toList();
        }
        assertEquals(1, savedFiles.size());
        assertTrue(savedFiles.get(0).getFileName().toString().endsWith("-msg-1.eml"));

        // 3. Start a new server instance pointed at the same --eml-dir -> preloads existing .eml on startup
        try (var server2 = new FakeMailServer(parsedCli)) {
            server2.start();
            assertEquals(1, server2.getMessages().size());
            assertEquals("Persisted EML", server2.getMessages().get(0).subject());
            assertTrue(server2.getMessages().get(0).htmlBody().contains("<p>Saved to custom dir</p>"));
        }
    }

    @Test
    void acknowledgesConcurrentDeliveriesWhenInboxIsFull() throws Exception {
        var config = new FakeMailServer.Config("127.0.0.1", 0, 0, "", "", false, null, 3);
        try (var server = new FakeMailServer(config)) {
            server.start();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(5);
            var barrier = new java.util.concurrent.CyclicBarrier(5);
            try {
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<Void>>();
                for (int i = 0; i < 5; i++) {
                    tasks.add(pool.submit(() -> {
                        try (var socket = new Socket("127.0.0.1", server.getBoundSmtpPort())) {
                            socket.setSoTimeout(5000);
                            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                            var out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
                            assertTrue(in.readLine().startsWith("220 "));
                            for (int n = 0; n < 20; n++) {
                                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                                out.print("MAIL FROM:<test@example.test>\r\nRCPT TO:<user@example.test>\r\nDATA\r\n"
                                        + "Subject: Concurrent\r\n\r\nBody\r\n.\r\n");
                                out.flush();
                                for (String code : List.of("250 ", "250 ", "354 ", "250 ")) {
                                    assertTrue(in.readLine().startsWith(code));
                                }
                            }
                        }
                        return null;
                    }));
                }
                for (var task : tasks) task.get(20, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(3, server.getMessages().size());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void readEhlo(BufferedReader r) throws Exception {
        String line;
        while ((line = r.readLine()) != null) {
            if (line.startsWith("250 ")) {
                return;
            }
        }
    }
}

