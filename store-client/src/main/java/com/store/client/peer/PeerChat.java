package com.store.client.peer;

import com.store.client.dto.Dtos.ChatMessage;
import com.store.client.dto.Dtos.ChatPeer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * This client's end of a chat. Everyone in the chat is connected directly to everyone else, and a message is sent
 * to each of them; the store server only says who takes part and how to reach them, and never sees a message.
 * <p>
 * For every pair, the server names the side that connects ({@link ChatPeer#connect()}) and gives both the same
 * secret. The connecting side presents it in its first line, so an outsider who finds the open port, or one
 * participant posing as another, is turned away.
 * <p>
 * Thread-safe. {@link Listener} methods are called on background threads.
 */
public final class PeerChat implements AutoCloseable {

    /** What the chat reports back. */
    public interface Listener {
        /** Another participant wrote something. */
        void onMessage(ChatMessage message);

        /** The direct connection to {@code username} is open. */
        void onConnected(String username);

        /** There is no direct connection to {@code username}, so messages do not reach them. */
        void onUnreachable(String username);
    }

    public static final int MAX_MESSAGE_LENGTH = 2_000;

    private static final Logger LOG = Logger.getLogger(PeerChat.class.getName());
    private static final int CONNECT_ATTEMPTS = 3;
    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int RETRY_DELAY_MS = 400;
    private static final int HELLO_TIMEOUT_MS = 5_000;
    /** The other side may connect a moment before the server's event tells this side to expect it. */
    private static final int EXPECT_TIMEOUT_MS = 8_000;
    /** Longer than the other side may take to answer. */
    private static final int WELCOME_TIMEOUT_MS = HELLO_TIMEOUT_MS + EXPECT_TIMEOUT_MS;
    /** How long the waiting side gives the other one to connect before it reports a problem. */
    private static final int PATIENCE_MS = 15_000;

    /** Another participant. {@code link} is null while there is no connection; messages wait in the outbox. */
    private static final class Contact {
        final ChatPeer peer;
        final Deque<PeerMessage> outbox = new ArrayDeque<>();
        PeerLink link;
        /** A connection that is still being set up, so that it can be cancelled. */
        PeerLink opening;

        Contact(ChatPeer peer) {
            this.peer = peer;
        }
    }

    private final String self;
    private final String serverHost;
    private final Listener listener;
    private final int patienceMs;
    private final ServerSocket serverSocket;

    private final Map<String, Contact> contacts = new HashMap<>();
    private final List<ChatMessage> transcript = new ArrayList<>();
    /** Null when not in a chat. */
    private String sessionId;

    /**
     * Starts accepting direct connections on a free port.
     * @param serverHost the address this client uses for the store server
     */
    public static PeerChat open(String self, String serverHost, Listener listener) throws IOException {
        return new PeerChat(self, serverHost, listener, PATIENCE_MS);
    }

    PeerChat(String self, String serverHost, Listener listener, int patienceMs) throws IOException {
        this.self = self;
        this.serverHost = serverHost;
        this.listener = listener;
        this.patienceMs = patienceMs;
        this.serverSocket = new ServerSocket(0);
        PeerLink.daemon(this::acceptLoop, "peer-accept").start();
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    // ------------------------------------------------------------------ the chat

    /** Begins a new chat with an empty transcript and connects to {@code peers}. */
    public synchronized void start(String newSessionId, List<ChatPeer> peers) {
        stop();
        transcript.clear();
        sessionId = newSessionId;
        peers.forEach(this::add);
    }

    /** Someone joined the chat. */
    public synchronized void add(ChatPeer peer) {
        if (sessionId == null) {
            return;
        }
        remove(peer.username());
        Contact c = new Contact(peer);
        contacts.put(peer.username(), c);
        establish(c, 0);
        notifyAll();   // a connection from this peer may already be waiting
    }

    /** Someone left the chat. */
    public synchronized void remove(String username) {
        disconnect(contacts.remove(username));
    }

    /** Ends this side of the chat. The transcript is kept until the next one starts. */
    public synchronized void stop() {
        sessionId = null;
        contacts.values().forEach(PeerChat::disconnect);
        contacts.clear();
        notifyAll();
    }

    /** Sends {@code text} to everyone in the chat; those still being connected get it as soon as they are. */
    public synchronized ChatMessage send(String text) {
        if (sessionId == null) {
            throw new IllegalStateException("Not in a chat");
        }
        if (text.isBlank() || text.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("A message must have 1-" + MAX_MESSAGE_LENGTH + " characters");
        }
        ChatMessage m = new ChatMessage(self, text, System.currentTimeMillis());
        transcript.add(m);
        PeerMessage line = PeerMessage.message(text);
        for (Contact c : contacts.values()) {
            if (c.link != null) {
                c.link.send(line);
            } else {
                c.outbox.add(line);
            }
        }
        return m;
    }

    /** Everything written since this client entered the current (or last) chat. */
    public synchronized List<ChatMessage> transcript() {
        return List.copyOf(transcript);
    }

    /** Leaves any chat and stops accepting connections. */
    @Override
    public void close() {
        stop();
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    // ------------------------------------------------------------------ opening a connection

    /** Connects to this participant, or waits for them to connect, whichever the server decided. */
    private void establish(Contact c, int delayMs) {
        String session = sessionId;
        Runnable task = c.peer.connect() ? () -> connect(session, c, delayMs) : () -> awaitConnection(c);
        PeerLink.daemon(task, "peer-connect-" + c.peer.username()).start();
    }

    private void awaitConnection(Contact c) {
        if (pause(patienceMs) && isMissing(c)) {
            listener.onUnreachable(c.peer.username());
        }
    }

    private void connect(String session, Contact c, int delayMs) {
        int delay = delayMs;
        for (int attempt = 1; attempt <= CONNECT_ATTEMPTS; attempt++) {
            if (!pause(delay) || !isCurrent(c)) {
                return;
            }
            delay = RETRY_DELAY_MS;
            try {
                PeerLink link = open(c);
                if (link == null) {
                    return;
                }
                link.setReadTimeout(WELCOME_TIMEOUT_MS);
                link.send(PeerMessage.hello(session, self, c.peer.key()));
                PeerMessage answer = link.read();
                if (answer != null && answer.type() == PeerMessage.Type.WELCOME) {
                    talk(c, link);
                    return;
                }
                link.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "Attempt " + attempt + " to reach " + c.peer.username() + " failed", e);
            }
        }
        if (isCurrent(c)) {
            listener.onUnreachable(c.peer.username());
        }
    }

    /** @return null when the chat moved on meanwhile */
    private PeerLink open(Contact c) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(reachableHost(c.peer.host(), serverHost), c.peer.port()),
                    CONNECT_TIMEOUT_MS);
            PeerLink link = new PeerLink(socket);
            synchronized (this) {
                if (isCurrent(c)) {
                    c.opening = link;
                    return link;
                }
            }
            link.close();
            return null;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * A colleague who runs the client on the server's own computer is known to the server by a loopback address,
     * which means nothing on another computer. This client can reach them where it reaches the server.
     */
    static String reachableHost(String host, String serverHost) throws IOException {
        return InetAddress.getByName(host).isLoopbackAddress() ? serverHost : host;
    }

    // ------------------------------------------------------------------ accepting a connection

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                PeerLink.daemon(() -> welcome(socket), "peer-reader").start();
            } catch (IOException e) {
                if (!serverSocket.isClosed()) {
                    LOG.log(Level.WARNING, "Could not accept a direct chat connection", e);
                }
            }
        }
    }

    private void welcome(Socket socket) {
        PeerLink link;
        try {
            link = new PeerLink(socket);
        } catch (IOException e) {
            return;
        }
        try {
            link.setReadTimeout(HELLO_TIMEOUT_MS);
            PeerMessage hello = link.read();
            Contact c = hello == null || hello.type() != PeerMessage.Type.HELLO ? null : expected(hello);
            if (c == null) {
                link.close();
                return;
            }
            link.send(PeerMessage.welcome());
            talk(c, link);
        } catch (IOException e) {
            link.close();
        }
    }

    /** The participant {@code hello} proves to come from, or null for anyone else. */
    private synchronized Contact expected(PeerMessage hello) {
        if (hello.sessionId() == null || hello.from() == null || hello.key() == null) {
            return null;
        }
        long deadline = System.currentTimeMillis() + EXPECT_TIMEOUT_MS;
        while (!hello.sessionId().equals(sessionId) || !contacts.containsKey(hello.from())) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0 || serverSocket.isClosed()) {
                return null;
            }
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        Contact c = contacts.get(hello.from());
        boolean valid = !c.peer.connect() && MessageDigest.isEqual(
                c.peer.key().getBytes(StandardCharsets.UTF_8), hello.key().getBytes(StandardCharsets.UTF_8));
        return valid ? c : null;
    }

    // ------------------------------------------------------------------ an open connection

    /** Uses {@code link} for this participant and delivers what they write, until it closes. */
    private void talk(Contact c, PeerLink link) throws IOException {
        link.setReadTimeout(0);
        synchronized (this) {
            if (!isCurrent(c)) {
                link.close();
                return;
            }
            if (c.link != null) {
                c.link.close();   // they connected again before this side noticed the old connection was gone
            }
            c.opening = null;
            c.link = link;
            c.outbox.forEach(link::send);
            c.outbox.clear();
        }
        listener.onConnected(c.peer.username());
        try {
            PeerMessage m;
            while ((m = link.read()) != null) {
                receive(c, m);
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "Connection to " + c.peer.username() + " lost", e);
        } finally {
            link.close();
            connectionClosed(c, link);
        }
    }

    private void receive(Contact c, PeerMessage m) {
        if (m.type() != PeerMessage.Type.MESSAGE || m.text() == null || m.text().isBlank()
                || m.text().length() > MAX_MESSAGE_LENGTH) {
            return;
        }
        ChatMessage message = new ChatMessage(c.peer.username(), m.text(), System.currentTimeMillis());
        synchronized (this) {
            if (!isCurrent(c)) {
                return;
            }
            transcript.add(message);
        }
        listener.onMessage(message);
    }

    /**
     * Normally the other side left, and the server's event follows in a moment. If it does not, the connection
     * really broke, and it is set up again the same way.
     */
    private synchronized void connectionClosed(Contact c, PeerLink link) {
        if (isCurrent(c) && c.link == link) {
            c.link = null;
            establish(c, RETRY_DELAY_MS);
        }
    }

    // ------------------------------------------------------------------ internals

    /** False once this participant left, joined anew, or the chat ended. */
    private synchronized boolean isCurrent(Contact c) {
        return contacts.get(c.peer.username()) == c;
    }

    private synchronized boolean isMissing(Contact c) {
        return isCurrent(c) && c.link == null;
    }

    private static void disconnect(Contact c) {
        if (c == null) {
            return;
        }
        if (c.link != null) {
            c.link.close();
        }
        if (c.opening != null) {
            c.opening.close();
        }
    }

    private static boolean pause(int ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
