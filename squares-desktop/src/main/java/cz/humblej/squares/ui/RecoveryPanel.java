package cz.humblej.squares.ui;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.util.UUID;
import java.util.function.Consumer;

final class RecoveryPanel extends JPanel {
    final JButton proceed = new JButton(text("CHECK"));
    final JButton cancel = new JButton(text("CANCEL"));
    final JButton copy = new JButton(text("COPY"));
    final JButton logout = new JButton(text("LOGOUT"));
    final JButton close = new JButton(Messages.ONLINE_CLOSE);
    final JTextField installation;
    final JLabel feedback = new JLabel(" ");
    final JScrollPane scroll;

    static String text(String key) {
        return Messages.text("SYNC_RECOVERY_" + key);
    }

    static void clipboard(String id) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(id), null);
    }

    RecoveryPanel(UUID player, UUID device, boolean confirm, String notice, Consumer<String> clipboard) {
        super(new BorderLayout(0, 12));
        JPanel body = new JPanel(new GridBagLayout());
        body.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.insets = new Insets(3, 0, 3, 0);
        JLabel title = new JLabel(text(confirm ? "CONFIRM" : "TITLE"));
        title.setFont(title.getFont().deriveFont(Font.BOLD, 16f));
        body.add(title, c);
        paragraph(body, c, text(confirm ? "SEND" : "ABOUT"), false);
        if (notice != null && !notice.isEmpty()) {
            paragraph(body, c, notice, true);
        }
        id(body, c, text("PLAYER"), player);
        installation = id(body, c, text("DEVICE"), device);
        scroll = new JScrollPane(body) {
            @Override public Dimension getPreferredSize() {
                Dimension size = super.getPreferredSize();
                // Leave room for the bar even when height is capped after pack().
                size.width = Math.max(486, size.width + getVerticalScrollBar().getPreferredSize().width);
                return size;
            }
        };
        JPanel actions = new JPanel(new GridLayout(0, 2, 8, 6));
        if (confirm) {
            actions.add(cancel);
            actions.add(proceed);
        } else {
            body.add(feedback, c);
            actions.add(copy);
            actions.add(proceed);
            actions.add(logout);
            actions.add(close);
            copy.addActionListener(event -> {
                try {
                    clipboard.accept(device.toString());
                    feedback.setText(text("COPIED"));
                } catch (RuntimeException unavailable) {
                    installation.requestFocusInWindow();
                    installation.selectAll();
                    feedback.setText(text("SELECT"));
                }
                feedback.scrollRectToVisible(new Rectangle(feedback.getSize()));
            });
        }
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        add(scroll, BorderLayout.CENTER);
        add(actions, BorderLayout.SOUTH);
    }

    int verticalOverflow() {
        JViewport viewport = scroll.getViewport();
        return Math.max(0, viewport.getViewSize().height - viewport.getExtentSize().height);
    }

    private static void paragraph(JPanel panel, GridBagConstraints c, String text, boolean warning) {
        JTextArea area = new JTextArea(text) {
            @Override public Dimension getPreferredSize() {
                // Keep the wrapping width stable, but remeasure height with current font metrics.
                return new Dimension(420, super.getPreferredSize().height);
            }
        };
        area.setEditable(false);
        area.setFocusable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(UIManager.getFont("Label.font").deriveFont(Font.PLAIN, 14f));
        area.setOpaque(warning);
        if (warning) {
            area.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
            area.setBackground(new Color(255, 242, 211));
            area.setForeground(new Color(94, 55, 0));
        }
        area.setSize(420, Short.MAX_VALUE);
        panel.add(area, c);
    }

    private static JTextField id(JPanel panel, GridBagConstraints c, String label, UUID value) {
        JLabel caption = new JLabel(label);
        JTextField field = new JTextField(value.toString());
        field.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 15));
        field.setEditable(false);
        field.setCaretPosition(0);
        caption.setLabelFor(field);
        panel.add(caption, c);
        panel.add(field, c);
        return field;
    }

    java.awt.event.WindowAdapter confirmationWindow() {
        return new java.awt.event.WindowAdapter() {
            @Override public void windowOpened(java.awt.event.WindowEvent event) {
                cancel.requestFocusInWindow();
            }

            @Override public void windowClosing(java.awt.event.WindowEvent event) {
                cancel.doClick(0);
            }
        };
    }

    void bindConfirmation(JRootPane root, Runnable accept, Runnable dismiss) {
        root.setDefaultButton(cancel);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancel");
        root.getActionMap().put("cancel", new AbstractAction() {
            public void actionPerformed(ActionEvent event) { cancel.doClick(0); }
        });
        cancel.addActionListener(event -> dismiss.run());
        proceed.addActionListener(event -> accept.run());
    }
}
