package cz.humblej.squares.ui;

import cz.humblej.squares.persistence.SyncSummary;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.text.NumberFormat;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.UIManager;

/** The account form scrolls independently of the keyboard-accessible action bar. */
final class AccountPanel extends JPanel {
    final JTextField handle;
    final JTextField displayName;
    final JButton save;
    final JButton link;
    final JButton sync = new JButton(Messages.ONLINE_SYNC_NOW);
    final JButton logout = new JButton(Messages.ONLINE_LOGOUT);
    final JButton close = new JButton(Messages.ONLINE_CLOSE);
    final JScrollPane scroll;
    final JPanel actions = new JPanel(new GridLayout(0, 3, 6, 5));

    AccountPanel(String username, String name, String local, String playerId, String installationId,
                 boolean onboarding, boolean linked, boolean here, SyncSummary summary) {
        super(new BorderLayout(8, 8));
        JLabel title = new JLabel(onboarding ? Messages.ONLINE_ONBOARDING_REQUIRED
                : Messages.onlineSignedIn(name, username), SwingConstants.CENTER);
        title.putClientProperty("html.disable", Boolean.TRUE);
        add(title, BorderLayout.NORTH);
        handle = new JTextField(username, 24);
        displayName = new JTextField(name, 24);
        JPanel form = new JPanel(new GridBagLayout());
        field(form, Messages.ONLINE_HANDLE, handle);
        field(form, Messages.ONLINE_DISPLAY_NAME, displayName);
        JLabel profile = new JLabel(local);
        profile.putClientProperty("html.disable", Boolean.TRUE);
        field(form, Messages.ONLINE_LOCAL_PROFILE, profile);
        field(form, Messages.ONLINE_PLAYER_ID, new JLabel(playerId));
        field(form, Messages.ONLINE_INSTALLATION_ID, new JLabel(installationId));
        line(form, new JLabel(!linked ? Messages.ONLINE_PROFILE_NOT_LINKED
                : here ? Messages.ONLINE_PROFILE_LINKED : Messages.ONLINE_PROFILE_LINKED_ELSEWHERE));

        JPanel content = new JPanel(new BorderLayout(0, 6));
        content.add(form, BorderLayout.NORTH);
        content.add(results(summary), BorderLayout.CENTER);
        scroll = new JScrollPane(content);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(20);
        Dimension size = content.getPreferredSize();
        scroll.setPreferredSize(new Dimension(Math.max(590, size.width + 24), size.height + 2));
        add(scroll, BorderLayout.CENTER);

        save = new JButton(onboarding ? Messages.ONLINE_CREATE_PROFILE : Messages.ONLINE_SAVE_PROFILE);
        link = new JButton(linked ? Messages.ONLINE_UNLINK_PROFILE : Messages.ONLINE_LINK_PROFILE);
        sync.setEnabled(here);
        actions.add(save);
        actions.add(link);
        actions.add(sync);
        actions.add(Box.createHorizontalGlue());
        actions.add(logout);
        actions.add(close);
        add(actions, BorderLayout.SOUTH);
    }

    void showSyncWarning(String message) {
        JPanel header = new JPanel(new BorderLayout(0, 4));
        header.add(((BorderLayout) getLayout()).getLayoutComponent(BorderLayout.NORTH), BorderLayout.NORTH);
        header.add(new JLabel(message, UIManager.getIcon("OptionPane.warningIcon"), SwingConstants.CENTER),
                BorderLayout.SOUTH);
        add(header, BorderLayout.NORTH);
    }

    private static GridBagConstraints cell(int x, int y) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = x;
        c.gridy = y;
        c.anchor = GridBagConstraints.LINE_START;
        c.insets = new Insets(3, 6, 3, 6);
        c.fill = GridBagConstraints.HORIZONTAL;
        return c;
    }

    private static void field(JPanel panel, String label, JComponent value) {
        int row = panel.getComponentCount();
        JLabel text = new JLabel(label);
        text.setLabelFor(value);
        text.setFont(text.getFont().deriveFont(Font.PLAIN));
        panel.add(text, cell(0, row));
        GridBagConstraints c = cell(1, row);
        c.weightx = 1;
        panel.add(value, c);
    }

    private static void line(JPanel panel, JComponent item) {
        GridBagConstraints c = cell(0, panel.getComponentCount());
        c.gridwidth = GridBagConstraints.REMAINDER;
        c.weightx = 1;
        panel.add(item, c);
    }

    private static void heading(JPanel panel, String key) {
        JLabel title = new JLabel(Messages.text("ONLINE_SYNC_" + key));
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        title.setBorder(BorderFactory.createEmptyBorder(5, 0, 0, 0));
        line(panel, title);
    }

    private static void count(JPanel panel, String key, long count, boolean always) {
        if (!always && count == 0) {
            return;
        }
        String label = Messages.text("ONLINE_SYNC_" + key);
        JLabel number = new JLabel(NumberFormat.getIntegerInstance(Messages.language().locale()).format(count),
                SwingConstants.RIGHT);
        number.setName(key);
        number.getAccessibleContext().setAccessibleName(label + " " + number.getText());
        field(panel, label, number);
    }

    private static void note(JPanel panel, String key, boolean visible, boolean warning) {
        if (!visible) {
            return;
        }
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setName(key);
        JLabel icon = new JLabel(UIManager.getIcon(warning ? "OptionPane.warningIcon" : "OptionPane.informationIcon"));
        row.add(icon, BorderLayout.WEST);
        JTextArea text = new JTextArea(Messages.text(key));
        text.setFont(UIManager.getFont("Label.font").deriveFont(Font.PLAIN));
        text.setForeground(UIManager.getColor("Label.foreground"));
        text.setEditable(false);
        text.setFocusable(false);
        text.setOpaque(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setSize(450, Short.MAX_VALUE);
        text.setPreferredSize(new Dimension(450, text.getPreferredSize().height));
        row.add(text, BorderLayout.CENTER);
        line(panel, row);
    }

    static JPanel results(SyncSummary s) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createTitledBorder(Messages.ONLINE_SYNC_STATUS));
        JPanel totals = new JPanel(new GridLayout(1, 2, 12, 0));
        JPanel left = new JPanel(new GridBagLayout());
        JPanel right = new JPanel(new GridBagLayout());
        count(left, "PENDING", s.pending(), true);
        count(left, "SENT", s.sent(), true);
        count(right, "SENDING", s.sending(), true);
        count(right, "FAILED", s.failed(), true);
        totals.add(left);
        totals.add(right);
        line(panel, totals);
        if (s.timeIssues() > 0) {
            heading(panel, "WAITING_DETAILS");
            count(panel, "DEFERRED", s.deferred(), false);
            count(panel, "CLOCK", s.clockSkew(), false);
        }
        if (s.pendingPeer() + s.manualPeer() + s.matched() + s.conflicted() + s.ineligible() > 0) {
            heading(panel, "SENT_DETAILS");
            count(panel, "PEER", s.pendingPeer(), false);
            count(panel, "EXPIRED", s.manualPeer(), false);
            count(panel, "MATCHED", s.matched(), false);
            count(panel, "CONFLICT", s.conflicted(), false);
            count(panel, "EXCLUDED", s.ineligible(), false);
        }
        note(panel, "SYNC_REVIEW", s.needsReview(), true);
        note(panel, "ONLINE_SYNC_CLOCK_NOTE", s.clockSkew() > 0, true);
        note(panel, "ONLINE_SYNC_DEFERRED_NOTE", s.deferred() > 0, false);
        note(panel, "ONLINE_SYNC_PEER_NOTE", s.pendingPeer() > 0, false);
        note(panel, "ONLINE_SYNC_EXPIRED_NOTE", s.manualPeer() > 0, false);
        note(panel, "ONLINE_SYNC_LIMIT_NOTE", s.pendingPeer() + s.manualPeer() > 25, false);
        note(panel, "ONLINE_SYNC_CONFLICT_NOTE", s.conflicted() > 0, true);
        note(panel, "ONLINE_SYNC_EXCLUDED_NOTE", s.ineligible() > 0, false);
        return panel;
    }
}
