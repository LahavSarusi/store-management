package com.store.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.store.server.chat.ChatMessage;
import com.store.server.logging.ActionType;
import com.store.server.net.StoreServer;
import com.store.server.protocol.EventType;
import com.store.server.protocol.JsonCodec;
import com.store.server.protocol.Request;
import com.store.server.protocol.RequestType;
import com.store.server.protocol.dto.Dtos.ChatLeaveRequest;
import com.store.server.protocol.dto.Dtos.ChatOnlineRequest;
import com.store.server.protocol.dto.Dtos.ChatRequestIdRequest;
import com.store.server.protocol.dto.Dtos.ChatSessionRequest;
import com.store.server.protocol.dto.Dtos.ChatTargetRequest;
import com.store.server.protocol.dto.Dtos.CustomerRequest;
import com.store.server.protocol.dto.Dtos.LogQueryRequest;
import com.store.server.protocol.dto.Dtos.LoginRequest;
import com.store.server.protocol.dto.Dtos.PasswordChangeRequest;
import com.store.server.protocol.dto.Dtos.RestockRequest;
import com.store.server.protocol.dto.Dtos.SaleLineRequest;
import com.store.server.protocol.dto.Dtos.SaleRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real server on a random port and talks to it over TCP, like the client application will. */
class ServerIntegrationTest {

    @TempDir
    Path dir;

    private ServerContext context;
    private StoreServer server;
    private int port;
    private final List<TestClient> clients = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        context = new ServerContext(dir);
        context.seedIfEmpty();
        server = context.createServer(0, 20);
        port = server.open();
        Thread t = new Thread(server::serve, "test-server");
        t.setDaemon(true);
        t.start();
    }

    @AfterEach
    void stop() {
        clients.forEach(TestClient::close);
        server.close();
        context.close();
    }

    private TestClient connect() throws IOException {
        TestClient c = new TestClient(port);
        clients.add(c);
        return c;
    }

    /** Logged in and ready to chat, like the client application right after login. */
    private TestClient readyToChat(String username, int port) throws Exception {
        TestClient c = loggedIn(username);
        ok(c.call(RequestType.CHAT_ONLINE, new ChatOnlineRequest(port)));
        return c;
    }

    private static JsonObject ok(JsonObject response) {
        assertEquals("OK", response.get("status").getAsString(), response.toString());
        return response;
    }

    private TestClient loggedIn(String username) throws Exception {
        TestClient c = connect();
        JsonObject r = c.call(RequestType.LOGIN, new LoginRequest(username, DataSeeder.STAFF_PASSWORD));
        assertEquals("OK", r.get("status").getAsString(), r.toString());
        return c;
    }

    @Test
    void preventsDoubleLoginFromAnotherComputer() throws Exception {
        TestClient first = loggedIn("tlv.cashier");

        TestClient second = connect();
        JsonObject rejected = second.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", DataSeeder.STAFF_PASSWORD));
        assertEquals("ALREADY_LOGGED_IN", errorCode(rejected));

        first.call(RequestType.LOGOUT, null);
        JsonObject retry = second.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", DataSeeder.STAFF_PASSWORD));
        assertEquals("OK", retry.get("status").getAsString());
    }

    @Test
    void droppedConnectionReleasesTheLogin() throws Exception {
        TestClient first = loggedIn("tlv.cashier");
        first.close();
        // the server notices the closed socket asynchronously
        long deadline = System.currentTimeMillis() + 5000;
        while (context.sessions().isOnline("tlv.cashier") && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        loggedIn("tlv.cashier");
    }

    @Test
    void rejectsBadCredentialsUnauthenticatedAndForbiddenCalls() throws Exception {
        TestClient c = connect();
        assertEquals("UNAUTHENTICATED", errorCode(c.call(RequestType.INVENTORY_LIST, null)));
        assertEquals("INVALID_CREDENTIALS",
                errorCode(c.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", "nope"))));

        c.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", DataSeeder.STAFF_PASSWORD));
        assertEquals("FORBIDDEN", errorCode(c.call(RequestType.INVENTORY_RESTOCK,
                new RestockRequest("SH-001", 5, null, null, null))));
        assertEquals("BAD_REQUEST", errorCode(c.rawCall("{\"requestId\":\"x\",\"type\":\"NO_SUCH_ROUTE\"}", "x")));
    }

    @Test
    void saleSyncsInventoryToSameBranchAndCustomersToEveryone() throws Exception {
        TestClient cashier = loggedIn("tlv.cashier");
        TestClient sameBranch = loggedIn("tlv.manager");
        TestClient otherBranch = loggedIn("hfa.manager");

        JsonObject r = cashier.call(RequestType.SALE_CREATE,
                new SaleRequest("314159260", List.of(new SaleLineRequest("SH-001", 2))));
        assertEquals("OK", r.get("status").getAsString(), r.toString());

        JsonObject inv = sameBranch.awaitEvent(EventType.INVENTORY_UPDATED);
        assertEquals("TLV", inv.getAsJsonObject("payload").get("branchId").getAsString());
        assertNotNull(otherBranch.awaitEvent(EventType.CUSTOMER_UPDATED));
        assertFalse(otherBranch.receivedEvent(EventType.INVENTORY_UPDATED, 300));
    }

    @Test
    void queuedChatRequestIsDeliveredWhenTargetLogsIn() throws Exception {
        TestClient tlv = readyToChat("tlv.cashier", 41_001);
        JsonObject queued = tlv.call(RequestType.CHAT_REQUEST, new ChatTargetRequest("HFA"));
        assertEquals("QUEUED", queued.getAsJsonObject("payload").get("status").getAsString());

        TestClient hfa = readyToChat("hfa.sales", 41_002);
        JsonObject offer = hfa.awaitEvent(EventType.CHAT_PENDING_REQUEST);
        String requestId = offer.getAsJsonObject("payload").get("requestId").getAsString();

        ok(hfa.call(RequestType.CHAT_ACCEPT, new ChatRequestIdRequest(requestId)));

        JsonObject peer = tlv.awaitEvent(EventType.CHAT_STARTED).getAsJsonObject("payload")
                .getAsJsonArray("peers").get(0).getAsJsonObject();
        assertEquals("hfa.sales", peer.get("username").getAsString());
        assertEquals(41_002, peer.get("port").getAsInt());
        assertTrue(InetAddress.getByName(peer.get("host").getAsString()).isLoopbackAddress(),
                "the address is the one the server sees");
    }

    @Test
    void theServerHasNoRouteForChatMessages() throws Exception {
        TestClient c = readyToChat("tlv.cashier", 41_001);
        assertEquals("BAD_REQUEST", errorCode(c.rawCall("{\"requestId\":\"x\",\"type\":\"CHAT_SEND\","
                + "\"payload\":{\"sessionId\":\"CHAT-00000000\",\"text\":\"hi\"}}", "x")));
        assertEquals("BAD_REQUEST", errorCode(c.call(RequestType.CHAT_ONLINE, new ChatOnlineRequest(70_000))));
    }

    @Test
    void aChatSavedByTheLeaverCanBeReadByTheAdmin() throws Exception {
        TestClient hfa = readyToChat("hfa.sales", 41_002);
        TestClient tlv = readyToChat("tlv.cashier", 41_001);
        String sessionId = ok(tlv.call(RequestType.CHAT_REQUEST, new ChatTargetRequest("HFA")))
                .getAsJsonObject("payload").get("sessionId").getAsString();

        ok(tlv.call(RequestType.CHAT_LEAVE, new ChatLeaveRequest(sessionId, 2, List.of(
                new ChatMessage("tlv.cashier", "Do you have SH-002?", 1_700_000_000_000L),
                new ChatMessage("hfa.sales", "Yes, three left", 1_700_000_001_000L)))));
        hfa.awaitEvent(EventType.CHAT_ENDED);

        TestClient admin = connect();
        ok(admin.call(RequestType.LOGIN, new LoginRequest("admin", DataSeeder.ADMIN_PASSWORD)));
        String text = ok(admin.call(RequestType.CHAT_TRANSCRIPT_GET, new ChatSessionRequest(sessionId)))
                .getAsJsonObject("payload").get("text").getAsString();
        assertTrue(text.contains("hfa.sales: Yes, three left"), text);
        JsonObject log = ok(admin.call(RequestType.LOG_LIST, new LogQueryRequest(ActionType.CHAT_ENDED, null, null, 1)));
        assertTrue(log.toString().contains("messages=2 transcriptSaved=true"), log.toString());
    }

    @Test
    void anExpiredPasswordBlocksEverythingUntilItIsChanged() throws Exception {
        TestClient admin = connect();
        ok(admin.call(RequestType.LOGIN, new LoginRequest("admin", DataSeeder.ADMIN_PASSWORD)));
        TestClient cashier = loggedIn("hfa.cashier");
        expirePassword("tlv.cashier");

        TestClient c = connect();
        JsonObject login = ok(c.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", DataSeeder.STAFF_PASSWORD)));
        assertTrue(login.getAsJsonObject("payload").get("passwordExpired").getAsBoolean());

        for (RequestType type : RequestType.values()) {
            if (type != RequestType.PASSWORD_CHANGE && type != RequestType.LOGOUT) {
                assertEquals("PASSWORD_EXPIRED", errorCode(c.call(type, null)), type.name());
            }
        }
        // Customer data is not pushed either.
        ok(cashier.call(RequestType.CUSTOMER_UPDATE, new CustomerRequest("314159260", null, "0521234567", null)));
        cashier.awaitEvent(EventType.CUSTOMER_UPDATED);
        assertFalse(c.receivedEvent(EventType.CUSTOMER_UPDATED, 200));

        ok(c.call(RequestType.PASSWORD_CHANGE, new PasswordChangeRequest(DataSeeder.STAFF_PASSWORD, "Fresh1234")));
        ok(c.call(RequestType.INVENTORY_LIST, null));
        ok(c.call(RequestType.CHAT_ONLINE, new ChatOnlineRequest(41_001)));
    }

    @Test
    void anExpiredPasswordStillAllowsLoggingOut() throws Exception {
        expirePassword("tlv.cashier");
        TestClient c = loggedIn("tlv.cashier");
        ok(c.call(RequestType.LOGOUT, null));
        assertFalse(context.sessions().isOnline("tlv.cashier"));
    }

    @Test
    void repeatedWrongPasswordsLockTheLoginEvenForTheRightPassword() throws Exception {
        TestClient c = connect();
        for (int i = 0; i < 5; i++) {
            assertEquals("INVALID_CREDENTIALS",
                    errorCode(c.call(RequestType.LOGIN, new LoginRequest("tlv.cashier", "guess" + i))));
        }
        TestClient other = connect();
        assertEquals("TOO_MANY_ATTEMPTS", errorCode(other.call(RequestType.LOGIN,
                new LoginRequest("TLV.cashier", DataSeeder.STAFF_PASSWORD))), "a new connection does not help");
        loggedIn("tlv.sales");   // other users are not affected
    }

    /** Moves the last password change of a user a year back. */
    private void expirePassword(String username) {
        context.employees().findByUsername(username).orElseThrow()
                .setPasswordChangedAt(System.currentTimeMillis() - 365L * 86_400_000);
    }

    private static String errorCode(JsonObject response) {
        return response.getAsJsonObject("error").get("code").getAsString();
    }

    /** Minimal protocol client: one reader thread splits responses from events. */
    private static final class TestClient implements AutoCloseable {
        private final Socket socket;
        private final BufferedWriter out;
        private final BlockingQueue<JsonObject> responses = new LinkedBlockingQueue<>();
        private final BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        /** Every event ever received, including ones awaitEvent skipped. */
        private final List<JsonObject> history = java.util.Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger seq = new AtomicInteger();

        TestClient(int port) throws IOException {
            socket = new Socket("localhost", port);
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            Thread reader = new Thread(() -> {
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        JsonObject msg = JsonParser.parseString(line).getAsJsonObject();
                        if ("EVENT".equals(msg.get("kind").getAsString())) {
                            history.add(msg);
                            events.add(msg);
                        } else {
                            responses.add(msg);
                        }
                    }
                } catch (IOException ignored) {
                    // closed
                }
            });
            reader.setDaemon(true);
            reader.start();
        }

        JsonObject call(RequestType type, Object payload) throws Exception {
            String id = "c-" + seq.incrementAndGet();
            JsonObject body = payload == null ? null : JsonCodec.toJsonObject(payload);
            return rawCall(JsonCodec.encode(Request.of(id, type, body)), id);
        }

        JsonObject rawCall(String json, String id) throws Exception {
            out.write(json);
            out.newLine();
            out.flush();
            while (true) {
                JsonObject r = responses.poll(5, TimeUnit.SECONDS);
                assertNotNull(r, "no response to " + id);
                if (r.has("requestId") && id.equals(r.get("requestId").getAsString())) {
                    return r;
                }
            }
        }

        JsonObject awaitEvent(EventType type) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                JsonObject e = events.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
                if (e != null && type.name().equals(e.get("event").getAsString())) {
                    return e;
                }
            }
            fail("event " + type + " not received");
            return null;
        }

        boolean receivedEvent(EventType type, long waitMillis) throws InterruptedException {
            Thread.sleep(waitMillis);
            synchronized (history) {
                return history.stream().anyMatch(e -> type.name().equals(e.get("event").getAsString()));
            }
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}
