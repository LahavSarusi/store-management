package com.store.client.peer;

import com.store.client.dto.Dtos.ChatMessage;
import com.store.client.dto.Dtos.ChatPeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Real sockets on this computer and no store server at all: the test itself introduces the clients. */
class PeerChatTest {

    private static final String CHAT = "CHAT-0000000a";
    private static final int SHORT_PATIENCE_MS = 700;

    private final List<AutoCloseable> open = new ArrayList<>();

    /** One employee's client, recording what it is told. */
    private final class Client implements PeerChat.Listener {
        final String name;
        final PeerChat chat;
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<String> connected = new LinkedBlockingQueue<>();
        final BlockingQueue<String> unreachable = new LinkedBlockingQueue<>();

        Client(String name) throws IOException {
            this(name, 15_000);
        }

        Client(String name, int patienceMs) throws IOException {
            this.name = name;
            this.chat = new PeerChat(name, "localhost", this, patienceMs);
            open.add(chat);
        }

        @Override public void onMessage(ChatMessage m) { messages.add(m.from() + ": " + m.text()); }
        @Override public void onConnected(String username) { connected.add(username); }
        @Override public void onUnreachable(String username) { unreachable.add(username); }

        /** How another client is told to reach this one. */
        ChatPeer as(String key, boolean connect) {
            return new ChatPeer(name, "127.0.0.1", chat.port(), key, connect);
        }

        List<String> transcript() {
            return chat.transcript().stream().map(m -> m.from() + ": " + m.text()).toList();
        }
    }

    private final Client cashier = new Client("tlv.cashier");
    private final Client sales = new Client("hfa.sales");
    private final Client manager = new Client("tlv.manager");

    PeerChatTest() throws IOException { }

    @AfterEach
    void closeAll() throws Exception {
        for (AutoCloseable c : open) {
            c.close();
        }
    }

    @Test
    void messagesGoDirectlyBothWaysInOrder() throws Exception {
        connectCashierAndSales();

        cashier.chat.send("Do you have SH-002?");
        cashier.chat.send("In size M");
        assertEquals("tlv.cashier: Do you have SH-002?", next(sales.messages));
        assertEquals("tlv.cashier: In size M", next(sales.messages));
        sales.chat.send("כן, נשארו 3");   // any language
        assertEquals("hfa.sales: כן, נשארו 3", next(cashier.messages));

        List<String> expected = List.of("tlv.cashier: Do you have SH-002?", "tlv.cashier: In size M", "hfa.sales: כן, נשארו 3");
        assertEquals(expected, cashier.transcript(), "each side keeps its own copy");
        assertEquals(expected, sales.transcript());
    }

    @Test
    void messagesWrittenBeforeTheConnectionIsReadyAreDelivered() throws Exception {
        sales.chat.start(CHAT, List.of(cashier.as("k1", false)));
        sales.chat.send("Hello?");   // the cashier has not connected yet

        cashier.chat.start(CHAT, List.of(sales.as("k1", true)));

        assertEquals("hfa.sales: Hello?", next(cashier.messages));
    }

    @Test
    void aConnectionMayArriveBeforeTheServersEvent() throws Exception {
        cashier.chat.start(CHAT, List.of(sales.as("k1", true)));
        cashier.chat.send("Early bird");
        Thread.sleep(300);   // hfa.sales has not heard about the chat yet

        sales.chat.start(CHAT, List.of(cashier.as("k1", false)));

        assertEquals("tlv.cashier: Early bird", next(sales.messages));
    }

    @Test
    void aShiftManagerJoinsWithADirectConnectionToEveryone() throws Exception {
        connectCashierAndSales();
        cashier.chat.send("Before the manager came");
        next(sales.messages);

        joinManager();

        manager.chat.send("Need help?");
        assertEquals("tlv.manager: Need help?", next(cashier.messages));
        assertEquals("tlv.manager: Need help?", next(sales.messages));
        sales.chat.send("All good");
        assertEquals("hfa.sales: All good", next(cashier.messages));
        assertEquals("hfa.sales: All good", next(manager.messages));
        assertEquals(List.of("tlv.manager: Need help?", "hfa.sales: All good"), manager.transcript(),
                "the manager sees the chat from the moment of joining");
    }

    @Test
    void theOthersKeepTalkingWhenOneLeaves() throws Exception {
        connectCashierAndSales();
        joinManager();

        cashier.chat.stop();
        sales.chat.remove("tlv.cashier");
        manager.chat.remove("tlv.cashier");

        sales.chat.send("Just us now");
        assertEquals("hfa.sales: Just us now", next(manager.messages));
        assertNull(cashier.messages.poll(200, TimeUnit.MILLISECONDS));
        assertThrows(IllegalStateException.class, () -> cashier.chat.send("still there?"));
    }

    @Test
    void aWrongSecretIsTurnedAway() throws Exception {
        sales.chat.start(CHAT, List.of(cashier.as("the real secret", false)));
        sales.chat.send("Only for the cashier");

        manager.chat.start(CHAT, List.of(sales.as("a guess", true)));
        Client impostor = new Client("tlv.cashier");
        impostor.chat.start(CHAT, List.of(sales.as("another guess", true)));

        assertEquals("hfa.sales", next(impostor.unreachable));
        assertTrue(impostor.messages.isEmpty());
        assertTrue(sales.connected.isEmpty());
    }

    @Test
    void aStrangerWhoFindsThePortGetsNothing() throws Exception {
        connectCashierAndSales();
        try (Socket stranger = new Socket("localhost", sales.chat.port())) {
            stranger.getOutputStream().write("{\"type\":\"MESSAGE\",\"text\":\"free shoes\"}\n".getBytes(StandardCharsets.UTF_8));
            stranger.setSoTimeout(3_000);
            assertEquals(-1, stranger.getInputStream().read(), "the connection is closed without an answer");
        }
        assertTrue(sales.messages.isEmpty());
        cashier.chat.send("Still working");
        assertEquals("tlv.cashier: Still working", next(sales.messages));
    }

    @Test
    void aBrokenConnectionIsOpenedAgainAndWaitingMessagesArrive() throws Exception {
        // A cable between the two that the test can cut.
        try (Cable cable = new Cable(sales.chat.port())) {
            sales.chat.start(CHAT, List.of(cashier.as("k1", false)));
            cashier.chat.start(CHAT, List.of(new ChatPeer("hfa.sales", "127.0.0.1", cable.port(), "k1", true)));
            assertEquals("hfa.sales", next(cashier.connected));
            assertEquals("tlv.cashier", next(sales.connected));

            cable.cut();

            assertEquals("hfa.sales", next(cashier.connected));
            assertEquals("tlv.cashier", next(sales.connected));
            cashier.chat.send("Back again");
            assertEquals("tlv.cashier: Back again", next(sales.messages));
        }
    }

    @Test
    void bothSidesAreToldWhenThereIsNoDirectConnection() throws Exception {
        int nobodyListens;
        try (ServerSocket s = new ServerSocket(0)) {
            nobodyListens = s.getLocalPort();
        }
        cashier.chat.start(CHAT, List.of(new ChatPeer("hfa.sales", "127.0.0.1", nobodyListens, "k1", true)));
        Client waiting = new Client("hfa.cashier", SHORT_PATIENCE_MS);
        waiting.chat.start(CHAT, List.of(cashier.as("k1", false)));

        assertEquals("tlv.cashier", next(waiting.unreachable));
        assertEquals("hfa.sales", poll(cashier.unreachable, 15));
    }

    @Test
    void nobodyIsReportedMissingAfterTheChatEnded() throws Exception {
        Client waiting = new Client("hfa.cashier", SHORT_PATIENCE_MS);
        waiting.chat.start(CHAT, List.of(cashier.as("k1", false)));
        waiting.chat.stop();
        assertNull(waiting.unreachable.poll(SHORT_PATIENCE_MS + 300, TimeUnit.MILLISECONDS));
    }

    @Test
    void theNextChatStartsWithAnEmptyTranscriptAndTheOldOneIsKeptUntilThen() throws Exception {
        connectCashierAndSales();
        cashier.chat.send("First chat");
        cashier.chat.stop();
        assertEquals(1, cashier.chat.transcript().size(), "it can still be saved after the chat ended");

        cashier.chat.start("CHAT-0000000b", List.of(manager.as("k9", true)));
        assertTrue(cashier.chat.transcript().isEmpty());
    }

    @Test
    void emptyAndOversizedMessagesAreRefused() {
        cashier.chat.start(CHAT, List.of());
        assertThrows(IllegalArgumentException.class, () -> cashier.chat.send("  "));
        assertThrows(IllegalArgumentException.class,
                () -> cashier.chat.send("x".repeat(PeerChat.MAX_MESSAGE_LENGTH + 1)));
        assertTrue(cashier.chat.transcript().isEmpty());
    }

    @Test
    void theLongestMessageGetsThroughEvenWhenJsonMakesItLonger() throws Exception {
        connectCashierAndSales();
        String quotes = "\"".repeat(PeerChat.MAX_MESSAGE_LENGTH);
        cashier.chat.send(quotes);
        assertEquals("tlv.cashier: " + quotes, next(sales.messages));
        String controls = "\u0001".repeat(PeerChat.MAX_MESSAGE_LENGTH);   // six characters each in JSON
        cashier.chat.send("a" + controls.substring(1));
        assertEquals("tlv.cashier: a" + controls.substring(1), next(sales.messages));
    }

    @Test
    void aColleagueOnTheServersComputerIsReachedThroughTheServersAddress() throws Exception {
        assertEquals("192.168.1.10", PeerChat.reachableHost("127.0.0.1", "192.168.1.10"));
        assertEquals("192.168.1.10", PeerChat.reachableHost("0:0:0:0:0:0:0:1", "192.168.1.10"));
        assertEquals("192.168.1.23", PeerChat.reachableHost("192.168.1.23", "192.168.1.10"));
    }

    // ------------------------------------------------------------------ helpers

    /** What the server does when it pairs two employees: the requester connects, the other one waits. */
    private void connectCashierAndSales() throws InterruptedException {
        sales.chat.start(CHAT, List.of(cashier.as("k1", false)));
        cashier.chat.start(CHAT, List.of(sales.as("k1", true)));
        assertEquals("hfa.sales", next(cashier.connected));
        assertEquals("tlv.cashier", next(sales.connected));
    }

    private void joinManager() throws InterruptedException {
        cashier.chat.add(manager.as("k2", false));
        sales.chat.add(manager.as("k3", false));
        manager.chat.start(CHAT, List.of(cashier.as("k2", true), sales.as("k3", true)));
        assertEquals("tlv.manager", next(cashier.connected));
        assertEquals("tlv.manager", next(sales.connected));
        next(manager.connected);
        next(manager.connected);
    }

    private static String next(BlockingQueue<String> queue) throws InterruptedException {
        return poll(queue, 5);
    }

    private static String poll(BlockingQueue<String> queue, int seconds) throws InterruptedException {
        String s = queue.poll(seconds, TimeUnit.SECONDS);
        assertNotNull(s, "nothing arrived");
        return s;
    }

    /** Passes bytes between a local port and {@code target}. */
    private static final class Cable implements AutoCloseable {
        private final ServerSocket entry = new ServerSocket(0);
        private final int target;
        private volatile Socket a;
        private volatile Socket b;

        Cable(int target) throws IOException {
            this.target = target;
            PeerLink.daemon(this::run, "cable").start();
        }

        int port() {
            return entry.getLocalPort();
        }

        void cut() throws IOException {
            a.close();
            b.close();
        }

        private void run() {
            try {
                while (true) {
                    Socket in = entry.accept();
                    Socket out = new Socket("localhost", target);
                    a = in;
                    b = out;
                    copy(in, out);
                    copy(out, in);
                }
            } catch (IOException closed) {
                // the test is over
            }
        }

        private static void copy(Socket from, Socket to) {
            PeerLink.daemon(() -> {
                try {
                    from.getInputStream().transferTo(to.getOutputStream());
                } catch (IOException cut) {
                    // expected
                }
            }, "cable-copy").start();
        }

        @Override
        public void close() throws IOException {
            entry.close();
            if (a != null) {
                cut();
            }
        }
    }
}
