# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository

Course final project ("פרוייקט סיכום"): a management system for a chain of clothing stores, built as a pure-Java client-server application. Two independent Maven projects that share **only the JSON-over-TCP protocol** — no shared code module:

| Folder | What | Status | Details |
|---|---|---|---|
| `store-server/` | TCP server: all business rules, data, permissions, chat pairing and queue, logs | Done, 110 tests | `store-server/CLAUDE.md`, `store-server/README.md` |
| `store-client/` | Swing desktop GUI used by employees and the admin | Done, 122 tests | `store-client/CLAUDE.md`, `store-client/README.md` |

The protocol is defined by the server: `store-server/src/main/java/com/store/server/protocol/` (`RequestType`, `EventType`, `ErrorCode`, `dto/Dtos.java`). Any protocol change must be applied to both projects; the client's `ProtocolSyncTest` compares them. Chat messages are the exception: they go directly from client to client (`store-client` `peer/`), and the server only introduces the clients to each other.

## Course requirements (from the spec PDF) → where they live

| # | Requirement | Server | Client |
|---|---|---|---|
| 1 | Client-server system | TCP server | `net.Connection` |
| 2 | Login screen with authentication; no double login | `LOGIN`, `SessionManager`; lockout in `LoginThrottle`, expired passwords blocked in `RequestDispatcher` | `LoginFrame`, `ChangePasswordDialog` |
| 3 | Admin screen: employee accounts, password policy | `EMPLOYEE_*`, `PASSWORD_POLICY_*` | `admin.EmployeesPanel`, `admin.PasswordPolicyPanel` |
| 4 | Data shown by user type and branch | permissions + branch from session | `app.Screen` tabs + buttons by `permissions` |
| 5 | Branch inventory: view, buy, sell; live for the branch | `INVENTORY_*`, `SALE_*`, `INVENTORY_UPDATED` | `inventory.InventoryPanel`, `inventory.SalePanel` |
| 6 | Customers (name, ID, phone, type New/Returning/VIP); **one class per type**, each with its own promotion; live for all | `model/customer/*`, `CUSTOMER_*`, `CUSTOMER_UPDATED` | `customers.CustomersPanel` |
| 7 | Reports by branch / products / categories, daily; open in **Notepad** | `REPORT_SALES`, `REPORT_EXPORT` (.txt) | `reports.ReportsPanel`, `app.ReportOpener` (Notepad on Windows) |
| 8 | Employees: name, ID, phone, bank account, branch, employee number, role | `Employee`, `EmployeeService` | `admin.EmployeeDialog` |
| 9 | Inter-branch 1-on-1 chat **directly between clients**, busy employees shown, shift manager can join, queue for a free employee, saved pending requests + "X tried to reach you" call back; **must use a design pattern** | `chat/ChatQueueManager` (Observer, Command, Mediator, State) | `chat.ChatPanel`, `chat.CallBackAlert`, `peer.PeerChat` |
| 10 | Logs by action type: employee/customer registration, buy/sell, chat details + optional transcript | `logging/*`, `LOG_LIST`, `CHAT_TRANSCRIPT_*` | `admin.LogsPanel` |

The spec also requires clean, well-documented code and unit tests in both projects.

## Environment

- **macOS:** Homebrew `openjdk@17` and `maven`. `openjdk@17` is keg-only, so set `export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` before `mvn` (otherwise Maven uses Homebrew's newer `openjdk`). The plain `/usr/bin/java` stub finds no JDK; use `$JAVA_HOME/bin/java -jar ...`.
- **Windows:** JDK 25 (Eclipse Adoptium) at `C:\Program Files\Eclipse Adoptium\jdk-25.0.5.8-hotspot`; Maven is not on the PATH — use IntelliJ's bundled Maven (`plugins\maven\lib\maven3\bin\mvn.cmd` in the IntelliJ folder). If the repo is under a path with Hebrew characters, passing that path to `java.exe` from Git Bash gets mangled ("Unable to access jarfile") — `cd` into the folder and use relative paths.
- Projects target Java 17. The tests need a JDK, not only a JRE (`ProtocolSyncTest` uses the compiler).
- `.gitignore` (root) excludes `target/`, `dependency-reduced-pom.xml`, the server's runtime `store-server/data/`, `logs/`, `reports/` (anchored to `store-server/` — a bare `reports/` once hid the client's `ui/reports` package from git), and IDE folders.

## Git & Commit Rules

These rules are permanent and apply to every commit, branch and pull request in this repository.

1. **Never** add `Co-Authored-By: Claude` or any other AI attribution or trailer to commit messages.
2. **Never** mention Claude, Anthropic, AI, or automated generation in commit messages, branch names, PR descriptions, or code comments.
3. Write clean, concise, human-style commit messages that describe only the technical change (e.g. "Fix login validation logic", "Add user profile endpoint").
4. Before committing, verify that `git config user.name` and `git config user.email` are set to the repository owner's personal Git identity, not an AI or bot identity.
