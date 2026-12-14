package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Room 5 talking to a schema-4 sync: wire must drop to 4 (healthz and/or 409 retry).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = android.app.Application.class)
public class SyncClientNegotiateTest {
    private TinyServer server;

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void healthz4SendsSchemaHeader4OnClaim() throws Exception {
        List<String> schemaHeaders = new ArrayList<>();
        server = new TinyServer((path, headers) -> {
            if (path.startsWith("/healthz")) {
                return json(200, "{\"ok\":true,\"schema_version\":4}");
            }
            String schema = headers.stream()
                    .filter(h -> h.toLowerCase(Locale.ROOT).startsWith("x-zetteldraw-schema:"))
                    .map(h -> h.substring(h.indexOf(':') + 1).trim())
                    .findFirst()
                    .orElse("");
            schemaHeaders.add(schema);
            if (!"4".equals(schema)) {
                return json(409, "{\"error\":\"schema_mismatch\",\"server_schema\":4,\"client_schema\":"
                        + (schema.isEmpty() ? "null" : schema) + "}");
            }
            return json(200, "{\"ok\":true}");
        });
        SyncConfig config = new SyncConfig("http://127.0.0.1:" + server.port(), "t", "d");
        SyncClient client = new SyncClient(config, /* room */ 5);
        client.negotiateSchema();
        assertEquals(4, client.wireSchema());
        client.claimWriter("device-id-ok", "Boox", 0L);
        assertEquals(List.of("4"), schemaHeaders);
    }

    @Test
    public void schema409AdoptsWireAndRetries() throws Exception {
        AtomicInteger claims = new AtomicInteger();
        server = new TinyServer((path, headers) -> {
            if (path.startsWith("/healthz")) {
                // Pretend healthz is unreachable for this test — force 409 path.
                return json(503, "{\"error\":\"down\"}");
            }
            String schema = headers.stream()
                    .filter(h -> h.toLowerCase(Locale.ROOT).startsWith("x-zetteldraw-schema:"))
                    .map(h -> h.substring(h.indexOf(':') + 1).trim())
                    .findFirst()
                    .orElse("");
            int n = claims.incrementAndGet();
            if ("5".equals(schema)) {
                return json(409, "{\"error\":\"schema_mismatch\",\"server_schema\":4,\"client_schema\":5}");
            }
            assertEquals("retry must speak 4", "4", schema);
            assertTrue("first claim 409, second ok", n >= 2);
            return json(200, "{\"ok\":true,\"attempt\":" + n + "}");
        });
        SyncConfig config = new SyncConfig("http://127.0.0.1:" + server.port(), "t", "d");
        SyncClient client = new SyncClient(config, 5);
        // Skip negotiate (healthz 503); claim must 409→adopt→retry.
        client.claimWriter("device-id-ok", "Boox", 0L);
        assertEquals(4, client.wireSchema());
        assertEquals(2, claims.get());
    }

    private static TinyServer.Response json(int code, String body) {
        return new TinyServer.Response(code, body);
    }

    private static final class TinyServer implements AutoCloseable {
        interface Handler {
            Response respond(String path, List<String> headers) throws Exception;
        }

        record Response(int code, String body) {
        }

        private final ServerSocket socket;
        private final Thread thread;

        TinyServer(Handler handler) throws Exception {
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        var in = new java.io.BufferedInputStream(client.getInputStream());
                        String requestLine = readLine(in);
                        List<String> headers = new ArrayList<>();
                        int length = 0;
                        String line;
                        while (!(line = readLine(in)).isEmpty()) {
                            headers.add(line);
                            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                                length = Integer.parseInt(line.substring(15).trim());
                            }
                        }
                        for (int i = 0; i < length; i++) {
                            in.read();
                        }
                        String path = requestLine.split(" ")[1];
                        Response res = handler.respond(path, headers);
                        byte[] body = res.body.getBytes(StandardCharsets.UTF_8);
                        String status = res.code == 200 ? "OK"
                                : res.code == 409 ? "Conflict" : "Error";
                        OutputStream out = client.getOutputStream();
                        out.write(("HTTP/1.1 " + res.code + " " + status
                                + "\r\nContent-Type: application/json\r\nContent-Length: "
                                + body.length + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.write(body);
                        out.flush();
                    } catch (Exception e) {
                        if (!socket.isClosed()) {
                            e.printStackTrace();
                        }
                    }
                }
            }, "tiny-negotiate");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        private static String readLine(java.io.InputStream in) throws java.io.IOException {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1 && c != '\n') {
                if (c != '\r') {
                    line.append((char) c);
                }
            }
            return line.toString();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (java.io.IOException ignored) {
            }
        }
    }
}
