# Clothing Store Network – Client

Swing desktop application for the employees and the administrator of the store network. It talks to the
server (`../store-server`) over TCP; all business rules live on the server. Chat messages are the one thing that does
not go through the server: they travel directly between the clients.

## Build & run

Requires JDK 17+ and Maven. **Start the server first** (see `../store-server/README.md`).

Run these commands inside `store-client/`, the folder that contains `pom.xml`:

```
mvn package                               # compiles, runs the unit tests, builds target/store-client.jar
java -jar target/store-client.jar         # connects to localhost:5050
java -jar target/store-client.jar 192.168.1.20 5050    # another host / port
```

From an editor: open `store-client` as a Maven project and run `com.store.client.ClientMain`.

### Chat between different computers

Each client accepts chat connections on a free port that it picks at login, so the computers must be able to reach
**each other**, not only the server: the same network or VPN, with the firewall allowing Java. The first time, Windows
may ask whether to allow Java on the network – choose *Allow*. If two clients cannot connect, the chat says so instead
of losing messages silently. Several clients on one computer need no setup.

## Demo accounts

| User | Password | Role | Tabs |
|---|---|---|---|
| `admin` | `Admin1234` | ADMIN | Customers, Reports (all branches), Employees, Password Policy, Logs |
| `tlv.manager` (also `hfa.`, `jlm.`) | `Store1234` | SHIFT_MANAGER | Inventory (+ restock), Sell, Customers, Reports (own branch), Chat (+ join chats) |
| `tlv.cashier` | `Store1234` | CASHIER | Inventory, Sell, Customers, Chat |
| `tlv.sales` | `Store1234` | SALESPERSON | Inventory, Sell (quotes only), Customers, Chat |

## Things to try (open two or more clients)

1. **No double login:** log in as `tlv.cashier` twice — the second window is refused.
2. **Live inventory:** `tlv.cashier` and `tlv.manager` side by side; sell from one and watch the stock change in the other.
3. **Live customers:** edit a customer in Tel Aviv while `hfa.sales` is on the Customers tab.
4. **Customer types:** quote the same cart for a NEW, a RETURNING and a VIP customer; the discount and the track differ.
5. **Reports:** as `tlv.manager` or `admin`, Reports → *Open in Notepad* (TextEdit on macOS).
6. **Direct chat:** log in as `tlv.cashier` and `hfa.sales`; the cashier requests a chat with Haifa. Both windows say
   *Connected directly to…*, and *Employees online* shows both as busy in every other window.
7. **Shift manager joins:** log in as `jlm.manager`, pick the chat under *Active chats* and press *Join selected*.
8. **Call back:** while `hfa.sales` is still busy, request a chat with Haifa from a third user; the request waits. When
   `hfa.sales` leaves the chat, a window says *… tried to reach you* with a **Call Back** button.
9. **Transcript:** when leaving, choose whether to save the conversation; the admin sees it under Logs → Chat transcripts.
10. **Forced logout:** as `admin`, change the role of a logged-in user — their window returns to the login screen.
11. **Login lockout:** enter a wrong password five times; the right one is refused for five minutes too.

## Structure

```
com.store.client
  ClientMain            entry point
  net/                  Connection (socket + reader thread), ServerApi, ClientEventBus, JsonCodec
  dto/                  mirror of the server protocol (Dtos + enums)
  peer/                 direct client-to-client chat connections (PeerChat, PeerLink, PeerMessage)
  app/                  Session, Screen (tab per permission), ReportOpener
  ui/                   LoginFrame, MainFrame, one panel per area (inventory, customers, reports, chat, admin)
```

## Tests

`mvn test` runs without opening windows. `ProtocolSyncTest` compares the message types in `dto/` with the source code of
the server, so `store-server` must be next to `store-client`, as it is in the repository. It fails when a message, a
field or a constant was changed in only one of the two projects.
