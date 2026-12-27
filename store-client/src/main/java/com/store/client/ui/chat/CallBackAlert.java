package com.store.client.ui.chat;

import com.store.client.dto.Dtos.WaitingRequest;
import com.store.client.ui.Ui;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * "X tried to reach you" with a Call Back button, one line per attempt. It appears over whatever the user is doing,
 * but does not take the keyboard or block the main window, so a sale in progress can be finished first.
 */
final class CallBackAlert extends JDialog {

    private final MissedRequests requests;
    private final UnaryOperator<String> branchName;
    private final Consumer<WaitingRequest> onCallBack;
    private final Consumer<WaitingRequest> onNotNow;
    private final JPanel lines = new JPanel();

    CallBackAlert(Window owner, MissedRequests requests, UnaryOperator<String> branchName,
                  Consumer<WaitingRequest> onCallBack, Consumer<WaitingRequest> onNotNow) {
        super(owner, "Missed chat", ModalityType.MODELESS);
        this.requests = requests;
        this.branchName = branchName;
        this.onCallBack = onCallBack;
        this.onNotNow = onNotNow;
        setAutoRequestFocus(false);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                requests.list().forEach(onNotNow);
            }
        });
        lines.setLayout(new BoxLayout(lines, BoxLayout.Y_AXIS));
        lines.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
        add(lines, BorderLayout.CENTER);
    }

    /** Shows the current alerts, or hides the window when there are none left. */
    void update(boolean isNew) {
        List<WaitingRequest> list = requests.list();
        if (list.isEmpty()) {
            setVisible(false);
            return;
        }
        lines.removeAll();
        list.forEach(r -> lines.add(line(r)));
        pack();
        if (!isVisible()) {
            Window owner = getOwner();
            setLocation(owner.getX() + owner.getWidth() - getWidth() - 24,
                    owner.getY() + owner.getHeight() - getHeight() - 24);
            setVisible(true);
        }
        if (isNew) {
            Toolkit.getDefaultToolkit().beep();
        }
    }

    private JPanel line(WaitingRequest r) {
        JLabel title = new JLabel(headline(r));
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        JLabel detail = new JLabel("From " + branchName.apply(r.fromBranch()) + " at " + Ui.time(r.requestedAt())
                + " - " + requests.state(r));
        detail.setForeground(Color.DARK_GRAY);

        JButton callBack = Ui.button("Call Back", e -> onCallBack.accept(r));
        callBack.setEnabled(requests.canCallBack(r));
        JPanel text = new JPanel(new BorderLayout());
        text.add(title, BorderLayout.NORTH);
        text.add(detail, BorderLayout.SOUTH);
        JPanel line = new JPanel(new BorderLayout(16, 0));
        line.setBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0));
        line.add(text, BorderLayout.CENTER);
        line.add(Ui.row(callBack, Ui.button("Not Now", e -> onNotNow.accept(r))), BorderLayout.EAST);
        return line;
    }

    static String headline(WaitingRequest r) {
        return r.from() + " tried to reach you";
    }
}
