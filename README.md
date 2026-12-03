# Clothing Store Network – Management System

A client-server management system for a chain of clothing stores, written in pure Java 17.

- **`store-server/`** – a TCP server that owns all business rules and data: login and permissions, branch
  inventory, sales and customer pricing, reports, the inter-branch chat queue and the action logs.
- **`store-client/`** – a Swing desktop application used by employees and the administrator. It holds no business
  rules; it sends requests to the server and shows the results and the live updates the server pushes.

The two projects are independent Maven projects. They share only the protocol: newline-delimited JSON over TCP
(port `5050` by default).

## Quick start

Requirements:

| Tool | Version | Notes |
|---|---|---|
| JDK | 17 or newer | found through `JAVA_HOME`, `PATH`, or `C:\Program Files\Eclipse Adoptium` |
| Maven | 3.x | found on `PATH`, or the copy bundled with IntelliJ IDEA |
| Node.js | 18 or newer | only for the launcher scripts below; no packages are installed |

From the repository root:

```
npm run dev
```

This builds whichever project changed since its last build, starts the server, waits until it is listening, and
opens a client window. Server and client output appear in the same terminal, tagged `[server]` and `[client]`.
Closing the last client window stops the server; `Ctrl+C` stops everything.

To try the live features (stock updates, chat), open several clients at once:

```
npm run dev -- --clients 3
```

### All commands

| Command | What it does |
|---|---|
| `npm run dev` | build if needed, start the server, open one client (`-- --clients N` for more) |
| `npm run server` | build if needed and run only the server |
| `npm run client` | build if needed and open one more client against a running server |
| `npm run build` | rebuild both jars (tests skipped) |
| `npm test` | run the unit tests of both projects |
| `npm run reset-data` | delete the server's `data/`, `logs/` and `reports/`; demo data is created again on the next start |

If a server is already listening on the port, `dev` and `server` reuse it instead of starting a second one.

Environment variables: `STORE_PORT` (default `5050`), `MVN` (full path to `mvn` / `mvn.cmd` if it is not found
automatically), `JAVA_HOME`.

> On Windows a running jar is locked. Stop the server and close all clients before `npm run build`.

### Without Node.js

```
cd store-server
mvn package
java -jar target/store-server.jar          # optional args: [port=5050] [baseDir=.] [maxClients=100]
```

In a second terminal:

```
cd store-client
mvn package
java -jar target/store-client.jar          # optional args: [host=localhost] [port=5050]
```

## Demo accounts

Created automatically the first time the server starts.

| User | Password | Role | Tabs |
|---|---|---|---|
| `admin` | `Admin1234` | ADMIN | Customers, Reports (all branches), Employees, Password Policy, Logs |
| `tlv.manager` (also `hfa.`, `jlm.`) | `Store1234` | SHIFT_MANAGER | Inventory (+ restock), Sell, Customers, Reports (own branch), Chat (+ join chats) |
| `tlv.cashier` (also `hfa.`, `jlm.`) | `Store1234` | CASHIER | Inventory, Sell, Customers, Chat |
| `tlv.sales` (also `hfa.`, `jlm.`) | `Store1234` | SALESPERSON | Inventory, Sell (quotes only), Customers, Chat |

Branches: `TLV` (Tel Aviv), `HFA` (Haifa), `JLM` (Jerusalem).

## Things to try

1. **No double login** – log in as `tlv.cashier` in two windows; the second is refused.
2. **Live inventory** – `tlv.cashier` and `tlv.manager` side by side; sell in one and watch the stock change in the
   other.
3. **Customer types** – quote the same cart for a NEW, a RETURNING and a VIP customer; each type has its own
   discount and purchasing track.
4. **Reports** – as `tlv.manager` or `admin`, open Reports, pick a grouping and dates, then *Open in Notepad*.
5. **Chat** – `tlv.cashier` requests a chat with Haifa; `hfa.sales` accepts it. `tlv.manager` can join. If every
   Haifa employee is busy, the request waits in the branch queue.
6. **Forced logout** – as `admin`, change the role of a logged-in employee; their window returns to the login screen.
7. **Logs** – as `admin`, open Logs to see registrations, sales and chats, and saved chat transcripts.

## Architecture

```mermaid
flowchart LR
    subgraph Client["store-client (Swing)"]
        UI["Screens\nlogin, inventory, sell, customers,\nreports, chat, admin"]
        API["ServerApi + Connection\nrequests by id, event listener"]
    end
    subgraph Server["store-server"]
        NET["StoreServer / ClientHandler\none thread per connection"]
        DISP["RequestDispatcher\nlogin + permission check"]
        CTRL["Controllers"]
        SVC["Services\ninventory, sales, customers,\nemployees, reports"]
        CHAT["ChatQueueManager"]
        BUS["EventBus\nuser / branch / everyone"]
        DAO["JSON DAOs"]
    end
    FILES[("data/*.json\nlogs/ reports/")]

    UI --> API -- "REQUEST (JSON line)" --> NET --> DISP --> CTRL --> SVC
    CTRL --> CHAT
    SVC --> DAO --> FILES
    SVC --> BUS
    CHAT --> BUS
    BUS -- "EVENT" --> API
    NET -- "RESPONSE" --> API
```

- **Server layering:** `net → controller → service → dao`. Controllers never touch storage; services never touch
  sockets and publish changes through the event bus.
- **Access control:** each request type maps to a permission; each role has a fixed set of permissions. Branch-scoped
  operations always use the branch of the logged-in employee.
- **Live updates:** inventory changes are pushed to the branch, customer changes to everyone, chat events to the
  participants.
- **Concurrency:** stock changes run under a per-branch lock; a sale holds a per-customer lock so pricing always
  uses the customer's current purchase history.
- **Customers:** one class per customer type (`NewCustomer`, `ReturningCustomer`, `VipCustomer`), each with its own
  discount, created and upgraded through `CustomerFactory`.
- **Chat:** a FIFO queue per branch with saved pending requests, built on the Observer, Command, Mediator and State
  patterns.
- **Storage:** JSON files written atomically (temp file + move). Action logs are written on a background thread.

More detail: [`store-server/README.md`](store-server/README.md) (protocol and server) and
[`store-client/README.md`](store-client/README.md) (client).

## Repository layout

```
store-management/
├── package.json          npm launcher scripts
├── scripts/dev.mjs       the launcher (Node standard library only)
├── store-server/         server Maven project
│   ├── src/main/java/com/store/server/
│   │   ├── net/          TCP server, connection handler, dispatcher
│   │   ├── controller/   request handlers per area
│   │   ├── service/      business rules
│   │   ├── chat/         chat queue and sessions
│   │   ├── model/        employees, customers, inventory, sales
│   │   ├── dao/          storage interfaces and JSON implementations
│   │   ├── report/       sales reports and .txt export
│   │   ├── logging/      action log
│   │   ├── event/        event bus (user / branch / everyone)
│   │   ├── util/         validation, ids, password hashing
│   │   └── protocol/     request/event types, error codes, DTOs
│   └── src/test/java/    unit and integration tests
└── store-client/         client Maven project
    ├── src/main/java/com/store/client/
    │   ├── net/          connection, typed API, event bus
    │   ├── ui/           Swing screens
    │   ├── app/          session, tab list, report opener
    │   └── dto/          protocol mirror
    └── src/test/java/    unit tests (run headless)
```

## Tests

```
npm test
```

or `mvn test` inside each project. The server tests include an integration test that starts a real server on a
free port. Swing screens have no automated tests.
