# How the clothing-store project works

This guide describes the source as of 27 December 2026. There are two programs: the **server** (`store-server`), which owns the data and all business rules, and the **desktop client** (`store-client`, Swing), which every employee runs. Both target Java 17, use Gson for JSON, Maven for building, and JUnit 5 for tests. They use plain TCP sockets, and the server keeps its data in JSON files; there is no web framework or database server.

## 1. The whole system

```mermaid
flowchart TD
    Client["Desktop client\nSwing screens, ServerApi, Connection"]
    Other["Other desktop clients"]
    TCP["StoreServer + ClientHandler\nTCP connections and JSON lines"]
    Dispatch["RequestDispatcher\nLogin and permission checks"]
    Controllers["Controllers\nRead payload and choose operation"]
    Logic["Services + ChatQueueManager + ReportService\nBusiness rules"]
    Models["Models\nEmployees, customers, stock, sales"]
    DAO["DAO interfaces + JSON implementations\nLoad and save data"]
    Files[("data/*.json")]
    Events["SessionEventBus\nNotify a user, a branch, or everyone"]
    Outputs["FileActionLogger + TxtReportExporter"]
    Text[("logs/ and reports/")]
    Client <-->|"Chat messages, directly"| Other
    Client -->|Request| TCP
    TCP --> Dispatch --> Controllers --> Logic
    Logic --> Models
    Logic --> DAO --> Files
    Logic --> Events
    Events -->|Pushed event through existing connections| Client
    Controllers -->|Response through ClientHandler| Client
    Logic --> Outputs --> Text
```

Read this from top to bottom for an incoming action. Read the response and event arrows back toward the client for the result. The one thing that does not pass through the server is the text of a chat: section 9 explains how two clients find each other.

The responsibilities are separated so changing a discount does not require changing socket code, and changing storage does not require changing how clients send requests. The usual path is `net → controller → service → dao`. There are small exceptions: `AuthController` and `ChatController` use `BranchDao` directly for branch lookup, and `LogController` calls the logger directly.

**Vocabulary:** a DTO is a small object describing a message payload; a DAO is an interface for loading/saving data; a service implements business rules; a controller connects a request to those rules; an event is a server notification that was not requested by the recipient.

## 2. Where each responsibility lives

### Server

Package names are under `store-server/src/main/java/com/store/server/`.

| Package or file | Responsibility | Start with |
|---|---|---|
| `ServerMain` | Read startup arguments, seed, start, arrange shutdown | `main()` |
| `ServerContext` | Construct shared objects and connect their dependencies | Constructor |
| `DataSeeder` | Create demonstration branches, employees, inventory and customers | `seedIfEmpty()` |
| `net` | Accept sockets, read/write messages, track logged-in connections, route requests | `ClientHandler`, `RequestDispatcher` |
| `protocol` | Request/response/event envelopes, operation names, errors, Gson configuration | `RequestType`, `JsonCodec`, `dto/Dtos` |
| `controller` | Parse payloads, obtain current employee, invoke operations, wrap responses | `SalesController` is a small example |
| `service` | Authentication and login lockout, authorization, employee/customer management, stock and sales | `SalesService`, `InventoryService` |
| `model` | Business data and role permissions | `Role`, `Employee`, `InventoryItem`, `Sale` |
| `model/customer` | Customer-specific discounts, benefits, upgrades, JSON conversion | `Customer`, `CustomerFactory` |
| `dao` and `dao/json` | Storage contracts and implementations | `JsonCollectionDao`, `JsonFileStore` |
| `event` | Send live updates to online sessions | `SessionEventBus` |
| `chat` | Who is free or busy, waiting requests, who is in which chat | `ChatQueueManager` |
| `report` | Filter and aggregate historical sales, format/export text | `ReportService` |
| `logging` | Audit entries and optional chat transcripts | `FileActionLogger` |
| `util` | Validation, password hashing, generated identifiers | `Validation`, `PasswordHasher` |

### Client

Package names are under `store-client/src/main/java/com/store/client/`.

| Package | Responsibility | Start with |
|---|---|---|
| `net` | The connection to the server: match responses to requests, deliver events | `Connection`, `ServerApi`, `ClientEventBus` |
| `dto` | The client's copy of the message types | `Dtos`, `RequestType`, `EventType` |
| `peer` | Direct chat connections to other clients | `PeerChat` |
| `app` | Who is logged in, which screens they get, opening a report in Notepad | `Session`, `Screen`, `ReportOpener` |
| `ui` | The windows: login, main window, one panel per tab | `LoginFrame`, `MainFrame`, `chat/ChatPanel` |

The two projects share no code. Every message type therefore exists twice, and `ProtocolSyncTest` in the client compares its copies with the server's source code, so a change made on one side only fails the build.

## 3. What happens on startup

```mermaid
flowchart LR
    Main[ServerMain.main] --> Args["Read port, baseDir, maxClients"]
    Args --> Context["Construct ServerContext"]
    Context --> Load["Load JSON data and saved chat requests\nWire services and register routes"]
    Load --> Seed{"Employee store empty?"}
    Seed -->|Yes| Demo[Create demonstration data]
    Seed -->|No| Open[Open ServerSocket]
    Demo --> Open
    Open --> Accept["Accept connections\nOne ClientHandler per socket"]
```

Defaults are port `5050`, base directory `.`, and `100` simultaneous connections. The cap counts connections, including ones that have not logged in. Excess connections receive `SERVER_BUSY` and are closed.

`ServerContext` is the **composition root**: it constructs the DAOs, logger, event bus, services and controllers. Passing these objects through constructors is manual dependency injection. Most objects are shared across clients, so shared mutable state needs concurrency protection.

The seed condition is specifically an empty employee store; it is not an independent repair check for every missing data file. Demo branches are TLV, HFA and JLM.

## 4. Following one request

```mermaid
sequenceDiagram
    participant C as Client
    participant H as ClientHandler
    participant D as RequestDispatcher
    participant A as AuthorizationService
    participant R as Controller
    participant S as Service
    participant P as DAO
    C->>H: One JSON request followed by newline
    H->>H: JsonCodec.decodeRequest
    H->>D: dispatch(request, this)
    D->>D: Find route; require login except LOGIN
    D->>D: Password expired? Only PASSWORD_CHANGE and LOGOUT pass
    D->>A: Does the employee have permission?
    A-->>D: Allowed or forbidden
    D->>R: Execute registered handler if allowed
    R->>R: Decode DTO; get employee from connection
    R->>S: Invoke operation
    S->>P: Read or save as needed
    P-->>S: Data
    S-->>R: Result
    R-->>D: Response.ok(requestId, result)
    D-->>H: Response
    H-->>C: One JSON response followed by newline
```

The protocol carries three kinds of message on the same socket:

| Kind | Meaning | Correlation |
|---|---|---|
| `REQUEST` | Client asks for an operation | Client supplies `requestId` |
| `RESPONSE` | Success or failure of that request | Same `requestId` |
| `EVENT` | Server announces a change | Identified by `event`, not a pending request |

For example, a sale request looks like this. The identifier and product are from the seeded data; the request ID is illustrative.

```json
{"kind":"REQUEST","requestId":"sale-1","type":"SALE_CREATE","payload":{"customerId":"314159260","lines":[{"sku":"SH-001","quantity":2}]}}
```

Notice that it does not contain a branch, a price, or an employee username. The server obtains the branch and employee from the logged-in connection, and prices from inventory. `Dtos.java` is the reference for these payload fields.

`DomainException` becomes an error response with its domain error code, such as `OUT_OF_STOCK`. Unexpected runtime exceptions inside a route become `INTERNAL`. Invalid JSON and unknown request types are handled as bad requests.

Events can arrive before the response to a business operation: for example, the sale service broadcasts updates before returning its result. The client therefore never assumes that the next line is its answer. One reader thread in `Connection` looks at the kind of each line: a response completes the `CompletableFuture` waiting under its `requestId`, and an event goes to `ClientEventBus`, which hands it to the screens on the Swing thread. On the server, `ClientHandler.send()` uses a write lock so simultaneous responses and events do not interleave their JSON text.

## 5. Login, identity and permissions

```mermaid
flowchart TD
    Login[LOGIN] --> Locked{"Too many recent failures\nfor this user or address?"}
    Locked -->|Yes| Wait[TOO_MANY_ATTEMPTS]
    Locked -->|No| Auth["AuthService.authenticate\nFind employee and verify password hash"]
    Auth --> Valid{"Credentials valid?"}
    Valid -->|No| Fail["INVALID_CREDENTIALS\nThe failure stays counted"]
    Valid -->|Yes| Register["ClientHandler.login\nSessionManager.register"]
    Register --> Unique{"Username already connected?"}
    Unique -->|Yes| Duplicate[ALREADY_LOGGED_IN]
    Unique -->|No| Bind[Bind Employee to this connection]
    Bind --> Reply["Send employee view, branch, permissions, passwordExpired"]
    Reply --> Expired{"passwordExpired?"}
    Expired -->|Yes| Change["Client asks for a new password\nPASSWORD_CHANGE"]
    Expired -->|No| Main[Client opens the main window]
    Change --> Main
```

`AuthService` answers **who are you?** `AuthorizationService` answers **may you perform this operation?** `SessionManager` answers **which connection belongs to this logged-in username?** These are different jobs.

Passwords are stored as salted PBKDF2 hashes. Responses use `EmployeeView`, which excludes the password hash. Single login uses an atomic `putIfAbsent` with a lowercased username, preventing two simultaneous successful registrations. There is no session token: the connection itself carries the logged-in identity.

Logging in does not yet make an employee available for chat. The client does that itself, with `CHAT_ONLINE`, once its main window is open and it can accept connections (section 9). Logout unregisters the employee while keeping the socket open; disconnect also cleans up the session and chat presence.

| Capability | Admin | Shift manager | Cashier | Salesperson |
|---|---|---|---|---|
| Manage employees/password policy | Yes | No | No | No |
| View customers | Yes | Yes | Yes | Yes |
| Create/update customers | No | Yes | Yes | Yes |
| View own branch inventory / quote | No | Yes | Yes | Yes |
| Restock | No | Yes | No | No |
| Complete sale | No | Yes | Yes | No |
| Reports | Any branch | Own branch | No | No |
| Chat | No | Yes | Yes | Yes |
| Join/list active chats as supervisor | No | Yes | No | No |
| Read audit logs/transcripts | Yes | No | No | No |

Admin is a distinct administrative role, not a superset of every permission. All logged-in roles can list branches, log out and change their own password. Changing an employee's role/branch or deleting their account forces an online session out.

**Expired passwords.** `passwordExpired` in the login reply tells the client to ask for a new password, but the rule is enforced on the server. `RequestDispatcher` checks the expiry on every request, and while the password is expired it allows only `PASSWORD_CHANGE` and `LOGOUT`; everything else gets `PASSWORD_EXPIRED`. `SessionEventBus` does not push branch or customer updates to that user either. Because the check is repeated each time, changing the password lifts the block immediately, and a password that expires in the middle of a session is caught too.

**Guessing passwords.** `LoginThrottle` counts failed logins. Five failures for one username within 15 minutes lock that username for five minutes, and during that time even the right password is refused. Twenty failures from one address lock the address, which stops someone from trying many usernames. The attempt is counted before the password is checked and taken back if it succeeds, so sending many guesses at the same moment does not help. Usernames that do not exist are counted in the same way, so a lock does not reveal which names are real. The counters are in memory and start again when the server restarts.

## 6. Data relationships

```mermaid
classDiagram
    Branch "0..1" <-- "many" Employee : assigned branch
    Branch "1" --> "many" InventoryItem : stock by SKU
    Branch "1" <-- "many" Sale : branchId
    Employee "1" <-- "many" Sale : employeeUsername
    Customer "1" <-- "many" Sale : customerId
    Sale "1" *-- "many" SaleLine : lines
    Customer <|-- NewCustomer
    Customer <|-- ReturningCustomer
    Customer <|-- VipCustomer
```

These are logical relationships; many links are stored as string IDs rather than Java object references or database foreign keys. An admin has no branch. Customers are global across the network; inventory is branch-specific. There is no separate global product catalogue class: `InventoryItem` combines SKU, name, category, price and branch stock quantity.

`SaleLine` freezes the product description, price and quantity at sale time. Later inventory price changes therefore do not rewrite historical sale amounts. `Sale` also captures the customer's type at the time of the purchase.

## 7. The central business flow: selling items

```mermaid
flowchart TD
    Request[SALE_CREATE] --> Merge[Validate quantities and merge duplicate SKUs]
    Merge --> CLock[Acquire this customer's lock]
    CLock --> Customer[Load customer]
    Customer --> Lock[Acquire branch inventory lock]
    Lock --> Stock[Load stock copies and check availability]
    Stock --> Price["customer.purchase(lines)\nCalculate type-specific price"]
    Price --> Reduce[Reduce stock in working copies]
    Reduce --> Inventory[Save updated inventory.json]
    Inventory --> PushStock[INVENTORY_UPDATED to own branch]
    PushStock --> Unlock[Release branch lock]
    Unlock --> Sale{"Save Sale to sales.json"}
    Sale -->|Failed| Back[Put the stock back and report the error]
    Sale -->|Saved| Stats[Record customer spend and purchase count]
    Stats --> Upgrade[Upgrade customer type if eligible and save]
    Upgrade --> PushCustomer[CUSTOMER_UPDATED to all logged-in users]
    PushCustomer --> Log[Queue SALE audit entry]
    Log --> Reply[Release customer lock and return sale, benefits, updated customer]
```

`SalesService.sell()` coordinates this process. `InventoryService.modify()` provides the lock around stock reading, validation, mutation, saving and announcing. Two clients selling the final item in the same branch cannot both pass the stock check against the same old quantity.

The customer lock covers the whole sale, in any branch. Without it, two branches selling to the same new customer at the same moment could both give the first-purchase discount.

`SALE_QUOTE` calculates a preview and checks stock without saving a sale, reducing stock or updating the customer. It does not reserve inventory. `SALE_CREATE` calculates again against the then-current data.

`INVENTORY_RESTOCK` uses the same stock modification mechanism. It increases the quantity of an existing SKU, optionally changes its price, or creates a new product line when name, category and price are supplied.

### Worked example with seeded data

The new customer Noa buys two `SH-001` shirts at `59.90` each from TLV:

1. Subtotal: `2 × 59.90 = 119.80`.
2. First-purchase discount: `5% = 5.99`.
3. Total: `113.81`, with the welcome gift benefit.
4. TLV stock changes from `40` shirts to `38`.
5. Noa's count becomes `1`; cumulative paid amount becomes `113.81`.
6. The factory replaces the NEW customer instance with a RETURNING instance, keeping identity and statistics.
7. The saved sale still records customer type NEW; the returned updated customer is RETURNING.

The upgrade affects subsequent purchases, not the price already calculated for this sale.

## 8. How customer polymorphism works

```mermaid
flowchart TD
    Purchase["Customer.purchase — final template method"] --> Sum[Calculate subtotal]
    Sum --> Discount["calculateDiscount — dispatched to subclass"]
    Discount --> Round[Cap discount at subtotal and round money]
    Round --> Result[Return subtotal, discount, total and benefits]
    New[NewCustomer] -. supplies rule .-> Discount
    Returning[ReturningCustomer] -. supplies rule .-> Discount
    VIP[VipCustomer] -. supplies rule .-> Discount
```

`SalesService` calls the same method regardless of type. Java selects the subclass implementation of `calculateDiscount()` and `extraBenefits()`. `purchase()` is a pure calculation; statistics are updated separately after the stock/sale work.

| Type | Actual pricing rule | Benefits |
|---|---|---|
| NEW | 5% on the first purchase only | Welcome gift bag on that purchase |
| RETURNING | 10%; becomes 15% when subtotal is at least 500 | None configured |
| VIP | 20%; with at least 3 units, first remove the price of one cheapest unit, then take 20% off the remainder | Free alterations and priority fitting room |

For a VIP basket of three units priced `100`, `80`, `60`, subtotal is `240`; remove the cheapest unit (`60`), then discount `180` by 20% (`36`). Total is `144`.

`CustomerFactory.upgradeIfEligible()` promotes NEW after at least one purchase and RETURNING when cumulative **paid amount** reaches `2000`. Its recursive check allows a sufficiently large first purchase to result directly in VIP. `changeType()` constructs the appropriate subclass while preserving the customer fields. `CustomerJsonAdapter` uses the JSON `type` field to rebuild that subclass and adds an output-only `track` description.

## 9. Chat: the server introduces, the clients talk

The server answers three questions: who is free, who is waiting, and who is in which chat. It never sees what people write to each other. There is no request type for a message; the clients open a connection between themselves.

### From a request to a conversation

```mermaid
flowchart TD
    Req[CHAT_REQUEST for another branch] --> Free{"Free employee with no outstanding offer?"}
    Free -->|Yes| Start["Create ChatSession\nBoth users become IN_CHAT"]
    Free -->|No| Queue["Append request to target branch FIFO\nPersist pending_chats.json"]
    Queue --> Available[An employee there logs in or becomes free]
    Available --> Offer["'X tried to reach you'\nCHAT_PENDING_REQUEST and CHAT_MISSED_REQUESTS"]
    Offer --> Choice{"Reply"}
    Choice -->|"Call Back (CHAT_ACCEPT), requester is free"| Delete[Delete persisted pending request]
    Delete --> Start
    Choice -->|"Not Now (CHAT_DECLINE)"| Requeue[Return request to front and try a colleague]
    Choice -->|Requester is offline or busy| Retry[Keep the request until they are free]
    Start --> Direct["CHAT_STARTED to both\nClients connect to each other"]
    Direct --> Leave["A participant leaves (CHAT_LEAVE) or disconnects"]
    Leave --> Count{"Fewer than two remain?"}
    Count -->|No| Direct
    Count -->|Yes| End["End session, log the details, save transcripts\nFree the last participant"]
```

### How two clients find each other

```mermaid
sequenceDiagram
    participant A as tlv.cashier
    participant S as Server
    participant B as hfa.sales
    A->>S: CHAT_ONLINE {port}
    B->>S: CHAT_ONLINE {port}
    A->>S: CHAT_REQUEST {HFA}
    S-->>A: CHAT_STARTED: B's address, port, key, connect=true
    S-->>B: CHAT_STARTED: A's address, port, key, connect=false
    A->>B: HELLO {sessionId, from, key}
    B->>B: Is this the key the server gave me for A?
    B-->>A: WELCOME
    A->>B: MESSAGE {text}
    B->>A: MESSAGE {text}
    A->>S: CHAT_LEAVE {messageCount, transcript only if saved}
    S-->>B: CHAT_ENDED
```

- **The address** is the one the server sees on the employee's own connection. The client only reports its port.
- **The key** is random, different for each pair of participants, and known only to them and the server. Someone who finds the open port, or a participant pretending to be another one, cannot present it and is disconnected.
- **`connect`** decides which side opens the connection, so the two never cross.

In the client, `PeerChat` does all this. Messages written before the connection is ready wait and are sent when it opens, and a connection that breaks is opened again. If two computers cannot reach each other at all, the chat window says so. There is deliberately no fallback through the server.

**A shift manager joins** with `CHAT_JOIN`. The server introduces the manager to each participant, with a new key per pair, and the manager's client opens a direct connection to each of them. From then on everyone sends each message to everyone else. The manager sees the conversation from the moment of joining.

### Who is busy, and who tried to reach me

`ChatQueueManager` owns the online employees, their availability (`OFFLINE`, `AVAILABLE`, `IN_CHAT`), a queue per branch, outstanding offers and active sessions. Its entry points are synchronized, so one operation updates those structures at a time. After each operation it sends the lists that changed: `CHAT_PRESENCE` (who is online, and who of them is busy) to everyone who can chat, and `CHAT_WAITING_LIST` to the branch whose queue changed.

When an employee becomes free, the oldest request whose author is also free is **reserved** for them, one at a time, so two colleagues do not call the same person. They are told about the other attempts too, including those of people who have since logged out. The client shows all of them in the "tried to reach you" window with a Call Back button, and in a table on the Chat tab. Each employee is alerted about an attempt once; it stays in the table until somebody answers it.

### The design patterns

| Pattern | Where | What it does here |
|---|---|---|
| Observer | `AvailabilityListener` | Becoming AVAILABLE triggers the queue and the alerts |
| Command | `ChatRequest` | "Connect X with branch B", stored now and carried out later |
| Mediator | `ChatSession` | Participants do not need to know each other: the session introduces them and holds each pair's key |
| State | `AvailabilityStatus` | An enum-driven state per employee, not separate state classes |

### What is saved

Active chats are in memory; pending requests are persisted. Every chat's details (participants, start, end, number of messages) are logged when it ends. The number comes from the participant who left; if the chat ended because a connection dropped, the log says `messages=unknown`.

Each client keeps its own copy of the conversation. When leaving, the user chooses whether to save it, and only then is it sent to the server as part of `CHAT_LEAVE`. The server accepts it only from someone in that chat, checks that every line is by someone who really took part, and writes it to a file when the chat ends. In a three-person chat, whoever leaves first can also save their copy.

## 10. Persistence, live events, reports and logs

| Data/output | Location under `baseDir` | Lifetime |
|---|---|---|
| Employees and branches | `data/employees.json`, `data/branches.json` | Persisted |
| Global customers | `data/customers.json` | Persisted |
| Branch inventories | `data/inventory.json` | Persisted in one file keyed by branch |
| Historical sales | `data/sales.json` | Persisted |
| Password policy | `data/config.json` | Persisted when saved |
| Pending chat requests | `data/pending_chats.json` | Persisted and reloaded |
| Logged-in sessions, active chats, failed-login counters | Java maps/objects | Memory only |
| Audit history | `logs/actions.log` | Appended asynchronously |
| Selected chat transcripts | `logs/chats/<sessionId>.txt` | Saved when a leaving participant asks for it |
| Exported reports | `reports/*.txt` | Generated files |

Most collection DAOs load a map into memory, return its data on reads, and rewrite the full JSON file on saves. `JsonFileStore` writes a temporary file, then replaces the destination, requesting an atomic move where supported. `JsonInventoryDao` returns copies to support controlled stock updates. Other collection DAOs can return references to live mutable objects.

Live update scopes are intentional: `INVENTORY_UPDATED` goes to the relevant branch, `CUSTOMER_UPDATED` to every logged-in session whose password has not expired, and chat events to selected users. `SessionEventBus` finds those connections through `SessionManager`; the services do not serialize socket messages themselves.

Reports read historical `Sale` records, apply branch/date filters and SKU/category filters, then group by branch, product or category. Gross revenue is the original line amount. Net revenue assigns each line a proportional share of the paid sale total: `lineTotal × sale.total / sale.subtotal`, rounded to two decimals. This is a reporting allocation, even when a VIP promotion conceptually made one item free. Per-line rounding can create small differences from the original sale total.

`REPORT_SALES` returns report data and formatted text. `REPORT_EXPORT` also saves a server-side text file and returns its filename and text. The client saves its own copy of the text and opens it in Notepad (`ReportOpener`; TextEdit on macOS).

`FileActionLogger` uses one background writer to serialize audit writes. Reads are submitted to the same executor and wait for completion, so they follow prior queued writes. Admin log queries support type/date filters and return newest entries first. Transcript reads validate the session ID format before accessing files.

## 11. Concurrency and implementation boundaries

Understanding the lock scope is more useful than assuming the whole application is one transaction:

- On the server, each connected client has its own handler thread; each socket has a write lock.
- In the client, a reader thread receives, and the Swing thread draws. Calls to the server return a `CompletableFuture`, so the window never freezes while waiting. Each direct chat connection has its own reading and writing threads, so one slow colleague does not hold up the others.
- Session registration is atomic across login attempts.
- Inventory business operations use per-branch locks. Different branches can perform their business work concurrently, but inventory persistence still shares one synchronized DAO and one file.
- Customer writes and employee writes are synchronized within their respective services; chat coordination uses one manager monitor.
- A sale holds a lock for its customer from pricing to the upgrade, so sales to the same customer run one after the other, also across branches.
- Sale persistence, inventory persistence and customer persistence are separate writes. If the sale cannot be recorded, the stock is put back. There is still **no transaction across files**: a failure while saving the customer's statistics leaves a recorded sale with old statistics.
- Ordinary TCP sockets carry the protocol, and the chat between clients; neither is encrypted (no TLS). The chat keys prove who is connecting, but do not hide the text from someone who can read the network traffic.
- Clients must be able to reach each other for a chat: the same network or VPN, and a firewall that allows Java.

These observations describe the code's boundaries. They are not changes made by this guide.

## 12. Tests as executable examples

Run `mvn test` in each project. The server has 110 tests and the client 122 (about half of them are one comparison per message type).

| Test | What to learn from it |
|---|---|
| `ServerIntegrationTest` | Real socket login, permission failures, branch/customer events, queued chat, saved transcript, expired password, lockout |
| `SalesServiceTest` | Sale effects, quote purity, repeated SKUs, out-of-stock behavior and concurrent sales |
| `CustomerPurchaseTest` | Exact discount arithmetic and type upgrades |
| `ChatQueueManagerTest` | Introductions and keys, who is busy, missed attempts, call back, a manager joining, unavailable requesters |
| `AuthServiceTest`, `LoginThrottleTest` | When a login is locked, and when it opens again |
| `SessionManagerTest` | Single login, case normalization and stale-session cleanup |
| `AuthorizationServiceTest` | Role-to-operation rules |
| `EmployeeServiceTest` | Employee validation, numbering, password policy and forced logout |
| `ReportServiceTest` | Grouping, date/product/category filters and export |
| `JsonCodecTest` | Message shape and customer subclass serialization |
| `FileActionLoggerTest` | Audit querying and transcript storage |
| `SecurityAndValidationTest` | Hash verification, ID/phone validation and password policy |
| `PeerChatTest` (client) | Direct chat between two and three clients with no server, wrong keys, broken connections |
| `ProtocolSyncTest` (client) | That both projects describe the same messages |
| `ConnectionTest` (client) | Matching responses to requests, events, errors and a lost connection |
| `MissedRequestsTest` (client) | What the "tried to reach you" window offers |

`TestSupport` provides recording event/log implementations and an in-memory pending-chat DAO. These let tests observe effects without needing a GUI. Integration tests start the actual TCP server on a dynamically assigned port.

## 13. Recommended reading order

1. **Understand the business objects:** `model/Role.java`, `InventoryItem.java`, `Sale.java`, `SaleLine.java`, and `model/customer/Customer.java`.
2. **See how the program is assembled:** `ServerMain.java`, then `ServerContext.java`.
3. **Follow a request:** `protocol/dto/Dtos.java`, `net/ClientHandler.java`, `net/RequestDispatcher.java`, then `controller/SalesController.java`.
4. **Follow the worked sale:** `service/SalesService.java`, `InventoryService.java`, customer subclasses, `CustomerService.java`, `CustomerFactory.java`.
5. **Understand identity:** `AuthController.java`, `AuthService.java`, `SessionManager.java`, `AuthorizationService.java`.
6. **Follow data to disk and other clients:** `JsonInventoryDao.java`, `JsonCollectionDao.java`, `JsonFileStore.java`, `SessionEventBus.java`.
7. **See the other side:** in the client, `Connection.java`, `ServerApi.java`, `ClientEventBus.java`, then `LoginFrame.java`, `MainFrame.java` and one panel, such as `inventory/InventoryPanel.java`.
8. **Study chat after the simpler flows:** `ChatQueueManager.java` and `ChatSession.java` on the server, `PeerChat.java` and `ChatPanel.java` in the client, then `ChatQueueManagerTest.java` and `PeerChatTest.java`.
9. **Finish the surrounding features:** employee management, password policy, reports and logging, followed by `ServerIntegrationTest.java`.

For each method, ask: What input enters? Who is allowed to call it? Which objects change? What gets saved? Which event is sent? What happens on failure?

Useful checks of your understanding: Why can a salesperson quote but not sell? Why does a TLV sale notify Haifa about the customer but not stock? Why can the sale contain NEW while its returned customer is RETURNING? Why must a client handle an event while waiting for a response? Why does the branch lock prevent overselling but not provide a transaction across all data files? How does `hfa.sales` know that the incoming connection really is `tlv.cashier`? Why is an employee not available for chat right after `LOGIN`?
