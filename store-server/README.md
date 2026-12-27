# Clothing Store Network – Server

Pure-Java TCP server: concurrent clients, single-session login, role/branch access control, live sync,
polymorphic customer pricing, sales reports (.txt export), pairing employees for direct inter-branch chats with a
queue, login lockout, audit logging.

## Build & run

Requires JDK 17+ and Maven.

The server's entry point is [`ServerMain`](src/main/java/com/store/server/ServerMain.java). It depends on the
rest of the project and on Gson, so always run it through the project (from an editor or as the built jar) —
not as a single file.

### Option A – from an editor

1. Open the `store-server` folder (the one containing `pom.xml`) in VS Code (with the *Extension Pack for Java*)
   or IntelliJ IDEA, and wait until it finishes loading the project and downloading its libraries.
2. Open `src/main/java/com/store/server/ServerMain.java` and click **Run** on the `main` method.

### Option B – from the command line

The `target/` folder (with the jar) is not stored in git, so after cloning you must build once before running.
Run these commands **inside `store-server/`**, the folder that contains `pom.xml`:

```
mvn package                                   # compiles, runs all unit tests, builds target/store-server.jar
java -jar target/store-server.jar             # starts the server
```

Wait for `BUILD SUCCESS` before starting the jar. Run `mvn package` again after changing the code — the jar does
not update by itself.

### Checking that it runs

When the server is ready it prints:

```
INFO: Store server listening on port 5050
```

Keep that window open while you use the server; stop it with `Ctrl+C` (or the editor's stop button).

The jar accepts three optional arguments, in this order:

| Argument | Default | Meaning |
|---|---|---|
| `port` | `5050` | TCP port clients connect to |
| `baseDir` | `.` | folder where `data/`, `logs/` and `reports/` are created |
| `maxClients` | `100` | connections accepted at the same time; extra clients get `SERVER_BUSY` |

Example: `java -jar target/store-server.jar 6000 . 50`

On first start the server creates demo data under `baseDir`:

| User | Password | Role |
|---|---|---|
| `admin` | `Admin1234` | ADMIN |
| `tlv.manager` / `tlv.cashier` / `tlv.sales` (also `hfa.*`, `jlm.*`) | `Store1234` | SHIFT_MANAGER / CASHIER / SALESPERSON |

Runtime folders: `data/` (JSON "database"), `logs/actions.log`, `logs/chats/<session>.txt`, `reports/*.txt`.

## Protocol

TCP, UTF-8, **one JSON object per line**. Three message kinds share the socket:

```jsonc
// client -> server
{"kind":"REQUEST","requestId":"c-1","type":"LOGIN","payload":{"username":"tlv.cashier","password":"Store1234"}}
// server -> client, matched by requestId
{"kind":"RESPONSE","requestId":"c-1","status":"OK","payload":{...}}
{"kind":"RESPONSE","requestId":"c-1","status":"ERROR","error":{"code":"ALREADY_LOGGED_IN","message":"..."}}
// server -> client, unsolicited
{"kind":"EVENT","event":"INVENTORY_UPDATED","payload":{...},"timestamp":"2026-10-27T10:15:00Z"}
```

The client should run one reader thread that hands RESPONSEs to the waiting call (by `requestId`)
and EVENTs to UI listeners.

- Routes: [`RequestType`](src/main/java/com/store/server/protocol/RequestType.java)
- Payload shapes (mirror these in the client): [`Dtos`](src/main/java/com/store/server/protocol/dto/Dtos.java)
- Events: [`EventType`](src/main/java/com/store/server/protocol/EventType.java), errors: [`ErrorCode`](src/main/java/com/store/server/protocol/ErrorCode.java)
- Who may call what: [`AuthorizationService`](src/main/java/com/store/server/service/AuthorizationService.java) + [`Role`](src/main/java/com/store/server/model/Role.java)

Branch-scoped routes (inventory, sales, shift-manager reports) always use the caller's own branch from the session.

## Architecture

```
net (sockets, sessions, dispatch) -> controller (thin, per route group) -> service (rules) -> dao (JSON files)
                                                      \-> event.EventBus (live push)   \-> logging.ActionLogger
```

| Concern | Pattern | Where |
|---|---|---|
| Customer purchasing route | Polymorphism + Template Method, Factory | `model/customer/*` – `Customer.purchase()` is fixed, each subclass supplies its discount/benefits; `CustomerFactory` creates and auto-upgrades (NEW → RETURNING → VIP) |
| Request routing | Command | `RequestDispatcher` + `RequestHandler` per route |
| Live sync | Observer / pub-sub | `EventBus` → user / branch / all scopes |
| Chat queue & reception | Observer + Command + Mediator + State | `ChatQueueManager`, `ChatRequest`, `ChatSession`, `AvailabilityStatus` |
| Single login | Atomic `putIfAbsent` | `SessionManager` |
| Failed-login limit | Counter per username and per address | `LoginThrottle`, used by `AuthService` |
| Wiring | Composition root (no static singletons) | `ServerContext` |

### Employees
`EMPLOYEE_CREATE` needs `username, password, nationalId, fullName, bankAccount, role` (+ `branchId` unless ADMIN; `phone` optional).
The ID number must pass the Israeli check digit and be unique; the server assigns a sequential `employeeNumber` (from 1001).

### Reports
`REPORT_SALES` / `REPORT_EXPORT` payload: `{groupBy: BRANCH|PRODUCT|CATEGORY, branchId?, skus?: [...], categories?: [...], date? | from?/to?}`.
`date` gives a daily report; `from`/`to` an inclusive range. Shift managers are limited to their own branch.

### Logs (admin)
`LOG_LIST {type?, from?, to?, limit?}` returns action-log entries, newest first.
`CHAT_TRANSCRIPT_LIST` lists saved chats; `CHAT_TRANSCRIPT_GET {sessionId}` returns one transcript.

### Customers
Each customer in JSON carries `type` and `track` (a description of that type's purchasing track).

### Login protection
- **Failed logins:** 5 wrong passwords for a username within 15 minutes lock that username for 5 minutes, even for the
  right password; 20 failures from one address lock the address. Either way the answer is `TOO_MANY_ATTEMPTS`, and the
  attempt is logged as `LOGIN_REJECTED`. Unknown usernames behave the same, so a lock does not reveal who exists.
- **Expired password:** login succeeds with `passwordExpired: true`, but until the password is changed every route except
  `PASSWORD_CHANGE` and `LOGOUT` answers `PASSWORD_EXPIRED`, and no branch or customer updates are pushed.

### Chat flow
The server introduces employees to each other and knows who is free or busy. **Messages go directly from client to
client and never pass through the server** – there is no route for them.

1. After login each client opens a port of its own and reports it with `CHAT_ONLINE {port}`. From then on the employee
   counts as free. Everyone gets `CHAT_PRESENCE`: who is online, and who of them is busy (`IN_CHAT`).
2. `CHAT_REQUEST {targetBranchId}` → connected right away if someone there is free, otherwise `QUEUED` (FIFO per branch,
   persisted in `data/pending_chats.json`). The branch sees its waiting requests in `CHAT_WAITING_LIST`.
3. When an employee of that branch becomes free (logs in / ends a chat) they are told who tried to reach them:
   `CHAT_PENDING_REQUEST` for the oldest request that can be answered now, which is reserved for them, and
   `CHAT_MISSED_REQUESTS` for the others.
4. `CHAT_ACCEPT {requestId}` calls back and starts the chat; `CHAT_DECLINE` passes a reserved request to a colleague. If
   the requester is offline or busy the answer is `CONFLICT` and the request is kept.
5. `CHAT_STARTED` gives each side the other's address, port and a secret for that pair (`ChatPeer`). One side connects
   and presents the secret; the other one checks it.
6. Shift managers can `CHAT_LIST_ACTIVE` and `CHAT_JOIN` any chat. `CHAT_PARTICIPANT_JOINED` introduces the manager to
   everyone in it, and the manager's client connects directly to each of them.
7. `CHAT_LEAVE {sessionId, messageCount, transcript?}` – the chat's details are always logged. The conversation is sent
   only when the leaver chooses to save it, and is written to `logs/chats/<session>.txt` when the chat ends.

The line format between clients is described in the client's
[`PeerMessage`](../store-client/src/main/java/com/store/client/peer/PeerMessage.java).
