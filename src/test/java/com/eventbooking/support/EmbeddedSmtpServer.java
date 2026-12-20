package com.eventbooking.support;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal real TCP RFC-5321 SMTP capture server for integration tests and local stress testing.
 * Lets tests verify genuine JavaMailSender MIME transmission over TCP without external mail dependencies.
 */
public class EmbeddedSmtpServer implements AutoCloseable {

    public record ReceivedEmail(String from, List<String> recipients, String rawData) {}

    private final ServerSocket serverSocket;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<ReceivedEmail> received = new CopyOnWriteArrayList<>();
    private volatile boolean running = true;

    public EmbeddedSmtpServer() throws IOException {
        this.serverSocket = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        executor.submit(this::acceptLoop);
    }

    public int getPort() {
        return serverSocket.getLocalPort();
    }

    public List<ReceivedEmail> getReceived() {
        return List.copyOf(received);
    }

    public void clear() {
        received.clear();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                executor.submit(() -> handleClient(socket));
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {

            writeLine(out, "220 localhost EmbeddedSMTP ready");
            String from = "";
            List<String> rcpts = new ArrayList<>();
            boolean inData = false;
            StringBuilder data = new StringBuilder();

            String line;
            while ((line = in.readLine()) != null) {
                if (inData) {
                    if (".".equals(line)) {
                        inData = false;
                        received.add(new ReceivedEmail(from, new ArrayList<>(rcpts), data.toString()));
                        from = "";
                        rcpts.clear();
                        data.setLength(0);
                        writeLine(out, "250 2.0.0 OK queued");
                    } else {
                        data.append(line.startsWith("..") ? line.substring(1) : line).append("\n");
                    }
                    continue;
                }

                String upper = line.toUpperCase();
                if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                    writeLine(out, "250-localhost");
                    writeLine(out, "250 SIZE 10485760");
                } else if (upper.startsWith("MAIL FROM:")) {
                    from = line.substring(10).trim();
                    writeLine(out, "250 2.1.0 OK");
                } else if (upper.startsWith("RCPT TO:")) {
                    rcpts.add(line.substring(8).trim());
                    writeLine(out, "250 2.1.5 OK");
                } else if (upper.equals("DATA")) {
                    inData = true;
                    writeLine(out, "354 End data with <CR><LF>.<CR><LF>");
                } else if (upper.equals("RSET")) {
                    from = "";
                    rcpts.clear();
                    data.setLength(0);
                    writeLine(out, "250 2.0.0 OK");
                } else if (upper.equals("NOOP")) {
                    writeLine(out, "250 2.0.0 OK");
                } else if (upper.equals("QUIT")) {
                    writeLine(out, "221 2.0.0 Bye");
                    break;
                } else {
                    writeLine(out, "250 2.0.0 OK");
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void writeLine(BufferedWriter out, String msg) throws IOException {
        out.write(msg);
        out.write("\r\n");
        out.flush();
    }

    @Override
    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        executor.shutdownNow();
    }
}
