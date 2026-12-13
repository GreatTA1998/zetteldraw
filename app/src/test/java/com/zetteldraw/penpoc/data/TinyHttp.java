package com.zetteldraw.penpoc.data;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Loopback HTTP fake. Handler may return a String, byte[], or Response. */
final class TinyHttp implements AutoCloseable {
    interface Handler {
        Object respond(String path, String body) throws Exception;
    }

    record Response(int code, String body) {}

    private final ServerSocket socket;

    TinyHttp(Handler handler) throws IOException {
        socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(() -> {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    BufferedInputStream in = new BufferedInputStream(client.getInputStream());
                    String requestLine = readLine(in);
                    int length = 0;
                    String line;
                    while (!(line = readLine(in)).isEmpty()) {
                        if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                            length = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    ByteArrayOutputStream raw = new ByteArrayOutputStream();
                    for (int i = 0; i < length; i++) {
                        raw.write(in.read());
                    }
                    Object res = handler.respond(requestLine.split(" ")[1], raw.toString(StandardCharsets.UTF_8));
                    int code = res instanceof Response ? ((Response) res).code : 200;
                    byte[] bytes = res instanceof byte[] ? (byte[]) res
                            : String.valueOf(res instanceof Response ? ((Response) res).body : res)
                            .getBytes(StandardCharsets.UTF_8);
                    OutputStream out = client.getOutputStream();
                    out.write(("HTTP/1.1 " + code + " X\r\nContent-Length: " + bytes.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(bytes);
                    out.flush();
                } catch (Exception e) {
                    if (!socket.isClosed()) {
                        e.printStackTrace();
                    }
                }
            }
        }, "tiny-http");
        thread.setDaemon(true);
        thread.start();
    }

    int port() {
        return socket.getLocalPort();
    }

    private static String readLine(InputStream in) throws IOException {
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
        } catch (IOException ignored) {
        }
    }
}
