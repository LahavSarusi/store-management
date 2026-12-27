package com.store.client.peer;

import com.google.gson.JsonParseException;
import com.store.client.net.JsonCodec;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * One direct TCP connection to another client: one {@link PeerMessage} per line.
 * Reading blocks the calling thread. Writing never does - a thread of its own sends the lines in order, so a slow
 * colleague cannot freeze the window or hold up messages to the others.
 */
final class PeerLink {

    /** Far above the longest message; stops a stranger from filling the memory with an endless line. */
    private static final int MAX_LINE = 16_384;

    private final Socket socket;
    private final BufferedReader in;
    private final BufferedWriter out;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> daemon(r, "peer-writer"));

    PeerLink(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    /** @param timeoutMs how long {@link #read} waits for a line; 0 waits for ever */
    void setReadTimeout(int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
    }

    /** The next message, or null when the other side closed the connection. */
    PeerMessage read() throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') {
            if (c == -1) {
                return null;
            }
            if (line.length() == MAX_LINE) {
                throw new IOException("Line too long");
            }
            line.append((char) c);
        }
        try {
            PeerMessage m = JsonCodec.gson().fromJson(line.toString(), PeerMessage.class);
            if (m == null || m.type() == null) {
                throw new IOException("Not a chat message");
            }
            return m;
        } catch (JsonParseException e) {
            throw new IOException("Malformed line", e);
        }
    }

    void send(PeerMessage message) {
        try {
            writer.execute(() -> {
                try {
                    out.write(JsonCodec.encode(message));
                    out.write('\n');
                    out.flush();
                } catch (IOException e) {
                    closeSocket();   // the reading side notices and reports it
                }
            });
        } catch (RejectedExecutionException ignored) {
            // the link is closing
        }
    }

    /** Closes the connection after the messages already handed over have been written. */
    void close() {
        try {
            writer.execute(this::closeSocket);
        } catch (RejectedExecutionException ignored) {
            // already closing
        }
        writer.shutdown();
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
