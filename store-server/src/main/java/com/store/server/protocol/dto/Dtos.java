package com.store.server.protocol.dto;

import com.store.server.chat.AvailabilityStatus;
import com.store.server.chat.ChatMessage;
import com.store.server.logging.ActionType;
import com.store.server.model.Branch;
import com.store.server.model.Category;
import com.store.server.model.Employee;
import com.store.server.model.InventoryItem;
import com.store.server.model.Permission;
import com.store.server.model.PurchaseResult;
import com.store.server.model.Role;
import com.store.server.model.Sale;
import com.store.server.model.SaleLine;
import com.store.server.model.customer.Customer;
import com.store.server.model.customer.CustomerType;
import com.store.server.report.GroupBy;
import com.store.server.report.SalesReport;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * Request/response payload shapes of the wire protocol, grouped by route.
 * Field names here are exactly the JSON keys; the client project should mirror these records.
 */
public final class Dtos {

    private Dtos() { }

    // ---------------------------------------------------------------- auth
    public record LoginRequest(String username, String password) { }

    public record LoginResult(EmployeeView employee, Branch branch, Set<Permission> permissions,
                              boolean passwordExpired) { }

    public record PasswordChangeRequest(String currentPassword, String newPassword) { }

    // ---------------------------------------------------------------- admin
    /** Employee without the password hash. */
    public record EmployeeView(String username, int employeeNumber, String nationalId, String fullName,
                               String phone, String bankAccount, String branchId, Role role) {
        public static EmployeeView of(Employee e) {
            return new EmployeeView(e.getUsername(), e.getEmployeeNumber(), e.getNationalId(), e.getFullName(),
                    e.getPhone(), e.getBankAccount(), e.getBranchId(), e.getRole());
        }
    }

    /**
     * For create, everything except {@code phone} is required ({@code branchId} not for ADMIN);
     * for update, null means "unchanged". The employee number is assigned by the server.
     */
    public record EmployeeRequest(String username, String password, String nationalId, String fullName,
                                  String phone, String bankAccount, String branchId, Role role) { }

    public record UsernameRequest(String username) { }

    // ---------------------------------------------------------------- customers
    /** For update null means "unchanged"; {@code type} defaults to NEW on create. */
    public record CustomerRequest(String id, String fullName, String phone, CustomerType type) { }

    public record CustomerEvent(Customer customer) { }

    // ---------------------------------------------------------------- inventory
    /** Adds stock. {@code name/category/price} are required only for a SKU the branch doesn't carry yet. */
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
    /**
     * Every filter is optional; empty lists mean "all". Dates are ISO (yyyy-MM-dd): either {@code date}
     * for a daily report, or an inclusive {@code from/to} range - not both.
     */
    public record ReportRequest(GroupBy groupBy, String branchId, List<String> skus, List<Category> categories,
                                String date, String from, String to) { }

    public record ReportResult(SalesReport report, String text) { }

    public record ReportExport(String fileName, String text) { }

    // ---------------------------------------------------------------- chat
    public record ChatTargetRequest(String targetBranchId) { }

    public record ChatRequestIdRequest(String requestId) { }

    public record ChatSessionRequest(String sessionId) { }

    /** The client is ready for chats: it accepts direct connections from other clients on {@code port}. */
    public record ChatOnlineRequest(int port) { }

    /**
     * {@code messageCount} goes to the log. {@code transcript} is the leaver's own copy of the conversation when
     * they chose to save it, otherwise null - the server never sees the messages in any other way.
     */
    public record ChatLeaveRequest(String sessionId, int messageCount, List<ChatMessage> transcript) { }

    /** CHAT_ACCEPT response. */
    public record ChatSessionRef(String sessionId) { }

    /**
     * How to reach another participant directly. {@code key} is a secret known only to the two of them;
     * {@code connect} is true on the side that opens the connection.
     */
    public record ChatPeer(String username, String host, int port, String key, boolean connect) { }

    /** CHAT_STARTED event payload. */
    public record ChatStarted(String sessionId, List<String> participants, List<ChatPeer> peers) { }

    /**
     * CHAT_PARTICIPANT_JOINED / CHAT_PARTICIPANT_LEFT event payload. On a join, {@code peers} holds the newcomer
     * for those already in the chat, and everyone else for the newcomer.
     */
    public record ChatParticipant(String sessionId, String user, List<String> participants, List<ChatPeer> peers) { }

    /** CHAT_ENDED event payload. */
    public record ChatEnded(String sessionId) { }

    /** CHAT_PENDING_REQUEST event payload: this attempt is reserved for the receiver to call back. */
    public record ChatPending(String requestId, String from, String fromBranch, long requestedAt) { }

    /** An unanswered attempt to reach a branch. {@code offeredTo} is the employee it is reserved for, if any. */
    public record WaitingRequest(String requestId, String from, String fromBranch, long requestedAt,
                                 AvailabilityStatus requesterStatus, String offeredTo) { }

    /** CHAT_WAITING_LIST and CHAT_MISSED_REQUESTS event payload. */
    public record ChatWaitingList(List<WaitingRequest> requests) { }

    public record EmployeePresence(String username, String fullName, String branchId, AvailabilityStatus status) { }

    /** CHAT_PRESENCE event payload: everyone who can chat right now, and who of them is busy. */
    public record ChatPresence(List<EmployeePresence> employees) { }

    // ---------------------------------------------------------------- session
    /** FORCED_LOGOUT event payload. */
    public record ForcedLogout(String reason) { }

    // ---------------------------------------------------------------- logs
    /** Every field optional: {@code type} = one action type, ISO {@code from/to} dates, {@code limit} (default 200). */
    public record LogQueryRequest(ActionType type, String from, String to, Integer limit) { }

    public record TranscriptView(String sessionId, String text) { }
}
