package com.store.client.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * Payload shapes of the wire protocol. Field names are exactly the JSON keys and match
 * {@code com.store.server.protocol.dto.Dtos} plus the server model records that travel on the wire.
 * When the server protocol changes, change these in the same commit.
 */
public final class Dtos {

    private Dtos() { }

    // ================================================================ wire models

    public record Branch(String id, String name, String city) { }

    /**
     * A customer as the server sends it. The server has one class per type; the client only needs the data,
     * including {@code track}, the server's description of that type's purchasing track.
     */
    public record Customer(String id, String fullName, String phone, CustomerType type, String track,
                           int purchaseCount, BigDecimal totalSpent) { }

    public record InventoryItem(String sku, String name, Category category, BigDecimal price, int quantity) { }

    public record SaleLine(String sku, String productName, Category category, BigDecimal unitPrice, int quantity) {
        public BigDecimal lineTotal() {
            return unitPrice.multiply(BigDecimal.valueOf(quantity));
        }
    }

    public record PurchaseResult(BigDecimal subtotal, BigDecimal discount, BigDecimal total, List<String> benefits) { }

    public record Sale(String id, String branchId, String employeeUsername, String customerId,
                       CustomerType customerType, List<SaleLine> lines, BigDecimal subtotal, BigDecimal discount,
                       BigDecimal total, long timestamp) { }

    public record SalesReport(GroupBy groupBy, String filters, String day, String generatedAt, List<Row> rows,
                              int totalUnits, int totalSales, BigDecimal totalGross, BigDecimal totalNet) {
        public record Row(String key, String label, int units, int sales, BigDecimal grossRevenue,
                          BigDecimal netRevenue) { }
    }

    /** {@code expiryDays == 0} means passwords never expire. */
    public record PasswordPolicy(int minLength, boolean requireDigit, boolean requireUppercase,
                                 boolean requireSpecial, int expiryDays) { }

    public record LogEntry(String timestamp, ActionType action, String actor, String details) { }

    // ---------------------------------------------------------------- auth
    public record LoginRequest(String username, String password) { }

    public record LoginResult(EmployeeView employee, Branch branch, Set<Permission> permissions,
                              boolean passwordExpired) { }

    public record PasswordChangeRequest(String currentPassword, String newPassword) { }

    // ---------------------------------------------------------------- admin
    public record EmployeeView(String username, int employeeNumber, String nationalId, String fullName,
                               String phone, String bankAccount, String branchId, Role role) { }

    /** For update, null means "unchanged". The employee number is assigned by the server. */
    public record EmployeeRequest(String username, String password, String nationalId, String fullName,
                                  String phone, String bankAccount, String branchId, Role role) { }

    public record UsernameRequest(String username) { }

    // ---------------------------------------------------------------- customers
    /** For update null means "unchanged"; {@code type} defaults to NEW on create. */
    public record CustomerRequest(String id, String fullName, String phone, CustomerType type) { }

    public record CustomerEvent(Customer customer) { }

    // ---------------------------------------------------------------- inventory
    /** {@code name/category/price} are required only for a SKU the branch doesn't carry yet. */
    public record RestockRequest(String sku, int quantity, String name, Category category, BigDecimal price) { }

    /** INVENTORY_LIST response and INVENTORY_UPDATED event payload. */
    public record InventoryView(String branchId, List<InventoryItem> items) { }

    // ---------------------------------------------------------------- sales
    public record SaleLineRequest(String sku, int quantity) { }

    public record SaleRequest(String customerId, List<SaleLineRequest> lines) { }

    public record SaleQuote(String customerId, CustomerType customerType, List<SaleLine> lines,
                            PurchaseResult result) { }

    /** {@code customer} is the state after the sale (it may have been upgraded). */
    public record SaleResult(Sale sale, List<String> benefits, Customer customer) { }

    // ---------------------------------------------------------------- reports
    /** Every filter is optional; dates are yyyy-MM-dd, either {@code date} or {@code from/to}. */
    public record ReportRequest(GroupBy groupBy, String branchId, List<String> skus, List<Category> categories,
                                String date, String from, String to) { }

    public record ReportResult(SalesReport report, String text) { }

    public record ReportExport(String fileName, String text) { }

    // ---------------------------------------------------------------- chat
    public record ChatTargetRequest(String targetBranchId) { }

    public record ChatRequestIdRequest(String requestId) { }

    public record ChatSessionRequest(String sessionId) { }

    /** This client is ready for chats: it accepts direct connections from other clients on {@code port}. */
    public record ChatOnlineRequest(int port) { }

    /** {@code transcript} is this client's copy of the conversation when the user saves it, otherwise null. */
    public record ChatLeaveRequest(String sessionId, int messageCount, List<ChatMessage> transcript) { }

    /** CHAT_REQUEST response: connected right away, or waiting in the target branch's queue. */
    public record ChatRequestResult(Status status, String sessionId, String requestId, int position) {
        public enum Status { CONNECTED, QUEUED }
    }

    /** CHAT_ACCEPT response. */
    public record ChatSessionRef(String sessionId) { }

    /** One line of a conversation. The server sees it only as part of a saved transcript. */
    public record ChatMessage(String from, String text, long timestamp) { }

    public record ChatSummary(String sessionId, List<String> participants, long startedAt) { }

    /**
     * How to reach another participant directly. {@code key} is a secret known only to the two of them;
     * {@code connect} is true on the side that opens the connection.
     */
    public record ChatPeer(String username, String host, int port, String key, boolean connect) { }

    /** CHAT_PENDING_REQUEST event payload: this attempt is reserved for this user to call back. */
    public record ChatPending(String requestId, String from, String fromBranch, long requestedAt) { }

    /** An unanswered attempt to reach a branch. {@code offeredTo} is the employee it is reserved for, if any. */
    public record WaitingRequest(String requestId, String from, String fromBranch, long requestedAt,
                                 AvailabilityStatus requesterStatus, String offeredTo) { }

    /** CHAT_WAITING_LIST and CHAT_MISSED_REQUESTS event payload. */
    public record ChatWaitingList(List<WaitingRequest> requests) { }

    public record EmployeePresence(String username, String fullName, String branchId, AvailabilityStatus status) { }

    /** CHAT_PRESENCE event payload: everyone who can chat right now, and who of them is busy. */
    public record ChatPresence(List<EmployeePresence> employees) { }

    /** CHAT_STARTED event payload. */
    public record ChatStarted(String sessionId, List<String> participants, List<ChatPeer> peers) { }

    /**
     * CHAT_PARTICIPANT_JOINED / CHAT_PARTICIPANT_LEFT event payload. On a join, {@code peers} holds the newcomer
     * for those already in the chat, and everyone else for the newcomer.
     */
    public record ChatParticipant(String sessionId, String user, List<String> participants, List<ChatPeer> peers) { }

    /** CHAT_ENDED event payload. */
    public record ChatEnded(String sessionId) { }

    /** FORCED_LOGOUT event payload. */
    public record ForcedLogout(String reason) { }

    // ---------------------------------------------------------------- logs
    /** Every field optional: one action type, yyyy-MM-dd {@code from/to}, {@code limit} (default 200). */
    public record LogQueryRequest(ActionType type, String from, String to, Integer limit) { }

    public record TranscriptView(String sessionId, String text) { }
}
