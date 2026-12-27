package com.store.client.ui.chat;

import com.store.client.app.Session;
import com.store.client.dto.AvailabilityStatus;
import com.store.client.dto.Dtos.Branch;
import com.store.client.dto.Dtos.ChatEnded;
import com.store.client.dto.Dtos.ChatMessage;
import com.store.client.dto.Dtos.ChatParticipant;
import com.store.client.dto.Dtos.ChatPending;
import com.store.client.dto.Dtos.ChatPresence;
import com.store.client.dto.Dtos.ChatRequestResult;
import com.store.client.dto.Dtos.ChatStarted;
import com.store.client.dto.Dtos.ChatSummary;
import com.store.client.dto.Dtos.ChatWaitingList;
import com.store.client.dto.Dtos.EmployeePresence;
import com.store.client.dto.Dtos.WaitingRequest;
import com.store.client.dto.EventType;
import com.store.client.dto.Permission;
import com.store.client.net.ClientEventBus;
import com.store.client.net.ServerApi;
import com.store.client.peer.PeerChat;
import com.store.client.ui.Async;
import com.store.client.ui.ListTableModel;
import com.store.client.ui.Ui;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static com.store.client.ui.ListTableModel.col;

/**
 * Inter-branch one-on-one chat (req 9). The server pairs employees, keeps the queue and says who is busy (the
 * CHAT_* events); the conversation itself runs directly between the clients through {@link PeerChat}.
 * <ul>
 *   <li>Request a chat with another branch: connected right away, or queued until someone there is free.</li>
 *   <li>The table of employees shows who is free and who is busy, live.</li>
 *   <li>Attempts to reach this branch raise a {@link CallBackAlert} and stay listed until somebody calls back.</li>
 *   <li>On leaving, the user chooses whether to save the conversation; only then is it sent to the server.</li>
 *   <li>Shift managers (SUPERVISE_CHAT) see the active chats and can join one.</li>
 * </ul>
 */
public final class ChatPanel extends JPanel {

    private final ServerApi api;
    private final Session session;
    private final Map<String, String> branchNames = new HashMap<>();

    private final JComboBox<Branch> target = new JComboBox<>();
    private final JButton requestButton = new JButton("Request chat");
    private final JLabel status = new JLabel("Not in a chat.");

    private final JLabel participants = new JLabel(" ");
    private final JTextArea conversation = Ui.readOnlyText(18, 40, false);
    private final JTextField message = new JTextField(32);
    private final JButton sendButton = new JButton("Send");
    private final JButton leaveButton = new JButton("Leave chat");

    private final ListTableModel<EmployeePresence> employees = new ListTableModel<>(
            col("Employee", EmployeePresence::username),
            col("Name", EmployeePresence::fullName),
            col("Branch", e -> branchName(e.branchId())),
            col("Status", e -> e.status() == AvailabilityStatus.IN_CHAT ? "Busy" : "Free"));

    private final MissedRequests alerts;
    private final ListTableModel<WaitingRequest> waiting;
    private final JTable waitingTable;
    private final JButton callBackButton = new JButton("Call Back");
    private CallBackAlert alertWindow;

    private final ListTableModel<ChatSummary> active = new ListTableModel<>(
            col("Participants", s -> String.join(", ", s.participants())),
            col("Started", s -> Ui.time(s.startedAt())));
    private final JTable activeTable = Ui.table(active);

    /** This client's direct connections, or null when no port could be opened (then the user cannot chat). */
    private final PeerChat peers;
    /** Participants this client could not connect to; messages do not reach them. */
    private final Set<String> unreachable = new HashSet<>();
    /** The chat this user is in, or null. */
    private String sessionId;
    private List<String> currentParticipants = List.of();

    /** @param serverHost the address this client uses for the server */
    public ChatPanel(ServerApi api, ClientEventBus bus, Session session, String serverHost) {
        super(new BorderLayout());
        this.api = api;
        this.session = session;
        this.alerts = new MissedRequests(session.username());
        this.waiting = new ListTableModel<>(
                col("From", WaitingRequest::from),
                col("Branch", r -> branchName(r.fromBranch())),
                col("At", r -> Ui.time(r.requestedAt())),
                col("Now", alerts::state));
        this.waitingTable = Ui.table(waiting);

        target.setRenderer(Ui.renderer((Branch b) -> b.name(), "Choose a branch"));
        requestButton.addActionListener(e -> requestChat());
        JPanel newChat = new JPanel(new BorderLayout());
        newChat.add(Ui.row(new JLabel("Chat with an employee of branch:"), target, requestButton), BorderLayout.NORTH);
        newChat.add(Ui.row(status), BorderLayout.SOUTH);
        add(Ui.titled(newChat, "New chat"), BorderLayout.NORTH);
        add(conversationArea(), BorderLayout.CENTER);
        add(sideArea(), BorderLayout.EAST);

        bus.on(EventType.CHAT_PRESENCE, ChatPresence.class, this::onPresence);
        bus.on(EventType.CHAT_WAITING_LIST, ChatWaitingList.class, this::onWaitingList);
        bus.on(EventType.CHAT_PENDING_REQUEST, ChatPending.class, this::onPending);
        bus.on(EventType.CHAT_MISSED_REQUESTS, ChatWaitingList.class, this::onMissed);
        bus.on(EventType.CHAT_STARTED, ChatStarted.class, this::onStarted);
        bus.on(EventType.CHAT_PARTICIPANT_JOINED, ChatParticipant.class, this::onJoined);
        bus.on(EventType.CHAT_PARTICIPANT_LEFT, ChatParticipant.class, this::onLeft);
        bus.on(EventType.CHAT_ENDED, ChatEnded.class, this::onEnded);

        Async.then(this, api.branches(), this::showBranches);
        updateControls();
        peers = openPeerChat(serverHost);
        if (peers != null) {
            // Only now can colleagues reach this client, so only now does the server count the user as free.
            Async.then(this, api.chatOnline(peers.port()), v -> { });
        }
    }

    // ---------------------------------------------------------------- layout

    private JComponent conversationArea() {
        sendButton.addActionListener(e -> send());
        message.addActionListener(e -> send());
        leaveButton.addActionListener(e -> leave());
        JPanel chat = new JPanel(new BorderLayout());
        chat.add(Ui.row(participants), BorderLayout.NORTH);
        chat.add(Ui.scroll(conversation), BorderLayout.CENTER);
        chat.add(Ui.row(message, sendButton, leaveButton), BorderLayout.SOUTH);
        return Ui.titled(chat, "Conversation");
    }

    private JComponent sideArea() {
        JPanel side = new JPanel(new GridLayout(0, 1));
        side.setPreferredSize(new Dimension(460, 0));

        JTable employeeTable = Ui.table(employees);
        int[] widths = {90, 140, 140, 50};
        for (int i = 0; i < widths.length; i++) {
            employeeTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        JPanel who = new JPanel(new BorderLayout());
        who.add(Ui.scroll(employeeTable), BorderLayout.CENTER);
        side.add(Ui.titled(who, "Employees online"));

        callBackButton.addActionListener(e -> Ui.selected(waitingTable, waiting).ifPresentOrElse(this::callBack,
                () -> Ui.showError(this, "Select who to call back.")));
        JPanel missed = new JPanel(new BorderLayout());
        missed.add(Ui.scroll(waitingTable), BorderLayout.CENTER);
        missed.add(Ui.row(callBackButton), BorderLayout.SOUTH);
        side.add(Ui.titled(missed, "Tried to reach your branch"));

        if (session.has(Permission.SUPERVISE_CHAT)) {
            JPanel supervise = new JPanel(new BorderLayout());
            supervise.add(Ui.scroll(activeTable), BorderLayout.CENTER);
            supervise.add(Ui.row(Ui.button("Join selected", e -> join())), BorderLayout.SOUTH);
            side.add(Ui.titled(supervise, "Active chats (shift manager)"));
        }
        return side;
    }

    private void showBranches(List<Branch> branches) {
        branches.forEach(b -> branchNames.put(b.id(), b.name()));
        List<Branch> others = branches.stream().filter(b -> !b.id().equals(session.branchId())).toList();
        Ui.setItems(target, others, Branch::id);
        employees.fireTableDataChanged();
        waiting.fireTableDataChanged();
        showAlerts(false);
    }

    // ---------------------------------------------------------------- user actions

    private void requestChat() {
        Branch b = (Branch) target.getSelectedItem();
        if (b == null) {
            Ui.showError(this, "Choose the branch you want to chat with.");
            return;
        }
        requestButton.setEnabled(false);
        Async.then(api.requestChat(b.id()), (ChatRequestResult r) -> {
            updateControls();
            if (r.status() == ChatRequestResult.Status.QUEUED) {
                status.setText("Nobody at " + b.name() + " can answer right now. You are number " + r.position()
                        + " in line; they will be told you tried to reach them.");
            }
        }, error -> {
            updateControls();
            Ui.showError(this, error);
        });
    }

    private void callBack(WaitingRequest r) {
        Async.then(this, api.acceptChat(r.requestId()), ref -> { });   // CHAT_STARTED opens the chat
    }

    private void notNow(WaitingRequest r) {
        alerts.dismiss(r.requestId());
        showAlerts(false);
        if (alerts.isReservedForMe(r)) {
            // Somebody else may answer. An error only means the attempt is no longer waiting, which is fine too.
            api.declineChat(r.requestId());
        }
    }

    private void send() {
        String text = message.getText().trim();
        if (sessionId == null || text.isEmpty()) {
            return;
        }
        if (text.length() > PeerChat.MAX_MESSAGE_LENGTH) {
            Ui.showError(this, "A message can have up to " + PeerChat.MAX_MESSAGE_LENGTH + " characters.");
            return;
        }
        message.setText("");
        show(peers.send(text));
        if (!unreachable.isEmpty()) {
            append("Not delivered to " + String.join(", ", unreachable) + ": there is no direct connection.");
        }
    }

    private void leave() {
        if (sessionId == null) {
            return;
        }
        String leaving = sessionId;
        String effect = currentParticipants.size() > 2
                ? "The chat continues for the other participants." : "Leaving ends the chat.";
        askToSave(effect + " Save your copy of the conversation?").ifPresent(save ->
                Async.then(this, sendLeave(leaving, save), v -> {
                    if (leaving.equals(sessionId)) {
                        append("You left the chat.");
                        endLocalChat("Not in a chat.");
                    }
                }));
    }

    /** Leaves the current chat, if any, before the user logs out. @return false when the user changed their mind */
    public boolean leaveBeforeLogout() {
        if (sessionId != null) {
            Optional<Boolean> save = askToSave("You are in a chat. Save the conversation before you go?");
            if (save.isEmpty()) {
                return false;
            }
            if (sessionId != null) {   // the chat may have ended while the question was open
                sendLeave(sessionId, save.get());   // handled by the server before the logout that follows it
            }
        }
        close();
        return true;
    }

    /** Closes the direct connections. */
    public void close() {
        if (peers != null) {
            peers.close();
        }
        if (alertWindow != null) {
            alertWindow.dispose();
        }
    }

    private void join() {
        if (sessionId != null) {
            Ui.showError(this, "Leave your current chat first.");
            return;
        }
        Ui.selected(activeTable, active).ifPresentOrElse(
                s -> Async.then(this, api.joinChat(s.sessionId()), v -> { }),
                () -> Ui.showError(this, "Select a chat to join."));
    }

    // ---------------------------------------------------------------- server events

    private void onPresence(ChatPresence p) {
        employees.setRows(p.employees().stream().filter(e -> !e.username().equals(session.username())).toList());
        if (session.has(Permission.SUPERVISE_CHAT)) {
            // Somebody became free or busy, so a chat probably started or ended.
            Async.then(api.activeChats(), active::setRows, error -> { });
        }
    }

    private void onWaitingList(ChatWaitingList w) {
        waiting.setRows(w.requests());
        alerts.refresh(w.requests());
        showAlerts(false);
    }

    private void onPending(ChatPending p) {
        alerts.offered(p);
        showAlerts(true);
    }

    private void onMissed(ChatWaitingList w) {
        alerts.missed(w.requests());
        showAlerts(true);
    }

    private void onStarted(ChatStarted s) {
        openChat(s.sessionId(), s.participants(), "Chat started with " + others(s.participants()) + ".");
        peers.start(s.sessionId(), s.peers());
        status.setText("In a chat.");
    }

    private void onJoined(ChatParticipant p) {
        if (p.user().equals(session.username())) {
            // A shift manager joining gets no CHAT_STARTED; this event opens the chat for them.
            openChat(p.sessionId(), p.participants(), "You joined the chat of " + others(p.participants()) + ".");
            peers.start(p.sessionId(), p.peers());
            status.setText("In a chat (joined as shift manager).");
        } else if (p.sessionId().equals(sessionId)) {
            append(p.user() + " (shift manager) joined the chat.");
            showParticipants(p.participants());
            p.peers().forEach(peers::add);
        }
    }

    private void onLeft(ChatParticipant p) {
        if (p.sessionId().equals(sessionId)) {
            append(p.user() + " left the chat.");
            showParticipants(p.participants());
            peers.remove(p.user());
            unreachable.remove(p.user());
        }
    }

    private void onEnded(ChatEnded e) {
        if (e.sessionId().equals(sessionId)) {
            append("The chat has ended.");
            endLocalChat("The last chat has ended.");
        }
    }

    // ---------------------------------------------------------------- direct connections

    private PeerChat openPeerChat(String serverHost) {
        try {
            return PeerChat.open(session.username(), serverHost, new PeerChat.Listener() {
                @Override
                public void onMessage(ChatMessage m) {
                    SwingUtilities.invokeLater(() -> show(m));
                }

                @Override
                public void onConnected(String username) {
                    SwingUtilities.invokeLater(() -> connected(username));
                }

                @Override
                public void onUnreachable(String username) {
                    SwingUtilities.invokeLater(() -> notConnected(username));
                }
            });
        } catch (IOException e) {
            requestButton.setEnabled(false);
            status.setText("Chat is not available: " + e.getMessage());
            return null;
        }
    }

    private void connected(String username) {
        if (currentParticipants.contains(username)) {
            unreachable.remove(username);
            append("Connected directly to " + username + ".");
        }
    }

    private void notConnected(String username) {
        if (currentParticipants.contains(username) && unreachable.add(username)) {
            append("Could not connect to " + username + "'s computer, so your messages do not reach them. "
                    + "Both computers must be on the same network, and the firewall must allow this program.");
        }
    }

    // ---------------------------------------------------------------- helpers

    private void openChat(String id, List<String> users, String firstLine) {
        sessionId = id;
        unreachable.clear();
        alerts.clear();   // whatever is still waiting stays in the table
        showAlerts(false);
        conversation.setText("");
        append(firstLine);
        showParticipants(users);
        updateControls();
        bringToFront();
        message.requestFocusInWindow();
    }

    private void endLocalChat(String statusText) {
        peers.stop();
        sessionId = null;
        currentParticipants = List.of();
        participants.setText(" ");
        status.setText(statusText);
        updateControls();
    }

    private CompletableFuture<Void> sendLeave(String id, boolean save) {
        List<ChatMessage> transcript = peers.transcript();
        return api.leaveChat(id, transcript.size(), save ? transcript : null);
    }

    /** @return empty when the user cancelled */
    private Optional<Boolean> askToSave(String question) {
        int answer = JOptionPane.showConfirmDialog(this, question, "Leave chat", JOptionPane.YES_NO_CANCEL_OPTION);
        return switch (answer) {
            case JOptionPane.YES_OPTION -> Optional.of(true);
            case JOptionPane.NO_OPTION -> Optional.of(false);
            default -> Optional.empty();
        };
    }

    private void showAlerts(boolean isNew) {
        if (alertWindow == null) {
            if (alerts.list().isEmpty()) {
                return;
            }
            alertWindow = new CallBackAlert(SwingUtilities.getWindowAncestor(this), alerts, this::branchName,
                    this::callBack, this::notNow);
        }
        alertWindow.update(isNew);
    }

    private void updateControls() {
        boolean inChat = sessionId != null;
        requestButton.setEnabled(!inChat);
        callBackButton.setEnabled(!inChat);
        target.setEnabled(!inChat);
        message.setEnabled(inChat);
        sendButton.setEnabled(inChat);
        leaveButton.setEnabled(inChat);
    }

    private void showParticipants(List<String> users) {
        currentParticipants = List.copyOf(users);
        participants.setText("Participants: " + String.join(", ", users));
    }

    private String others(List<String> users) {
        List<String> rest = users.stream().filter(u -> !u.equals(session.username())).toList();
        return rest.isEmpty() ? "nobody" : String.join(", ", rest);
    }

    private String branchName(String branchId) {
        return branchNames.getOrDefault(branchId, branchId);
    }

    private void show(ChatMessage m) {
        String who = m.from().equals(session.username()) ? "You" : m.from();
        append("[" + Ui.time(m.timestamp()) + "] " + who + ": " + m.text());
    }

    private void append(String line) {
        conversation.append(line + "\n");
        conversation.setCaretPosition(conversation.getDocument().getLength());
    }

    private void bringToFront() {
        JTabbedPane tabs = (JTabbedPane) SwingUtilities.getAncestorOfClass(JTabbedPane.class, this);
        if (tabs != null) {
            tabs.setSelectedComponent(this);
        }
    }
}
