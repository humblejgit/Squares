package cz.humblej.squares.app;

import cz.humblej.squares.ui.ChatPanel;
import cz.humblej.squares.ui.Messages;
import cz.humblej.squares.ui.SquaresPanel;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import javax.swing.Timer;
import javax.swing.UIManager;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.GraphicsConfiguration;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.WindowFocusListener;

public final class AppWindowSupport {
    private static final String CLOCK_PAUSE_LISTENER_PROPERTY = "squares.clockPauseListener";

    private AppWindowSupport() {
    }

    public static void growForInfo(SquaresPanel panel, int requiredHeight) {
        Window window = SwingUtilities.getWindowAncestor(panel);
        if (window == null || !window.isShowing()
                || (window instanceof JFrame && ((JFrame) window).getExtendedState() != JFrame.NORMAL)) {
            return;
        }
        int extra = requiredHeight - panel.getHeight();
        Rectangle work = workArea(window);
        int room = work.y + work.height - window.getY();
        int height = Math.min(window.getHeight() + extra, room);
        if (height > window.getHeight()) {
            window.setSize(window.getWidth(), height);
            // Another update on this EDT turn must see the new panel height.
            window.validate();
        }
    }

    private static Rectangle workArea(Window window) {
        GraphicsConfiguration screen = window.getGraphicsConfiguration();
        Rectangle bounds = screen.getBounds();
        Insets bars = window.getToolkit().getScreenInsets(screen);
        return new Rectangle(bounds.x + bars.left, bounds.y + bars.top,
                bounds.width - bars.left - bars.right, bounds.height - bars.top - bars.bottom);
    }

    static Rectangle constrainedBounds(Rectangle current, Rectangle work, Dimension minimum) {
        int width = Math.max(minimum.width, Math.min(current.width, work.width));
        int height = Math.max(minimum.height, Math.min(current.height, work.height));
        int x = Math.max(work.x, Math.min(current.x, work.x + work.width - width));
        int y = Math.max(work.y, Math.min(current.y, work.y + work.height - height));
        return new Rectangle(x, y, width, height);
    }

    private static Dimension minimumSize(JFrame frame) {
        // Root includes the menu. Frame insets are already in the monitor's logical units.
        Dimension root = frame.getRootPane().getMinimumSize();
        Insets border = frame.getInsets();
        // BorderLayout reserves the chat's preferred width even at minimum size.
        int width = Math.max(root.width, frame.getContentPane().getPreferredSize().width);
        return new Dimension(width + border.left + border.right,
                root.height + border.top + border.bottom);
    }

    private static final class BoundsGuard extends ComponentAdapter {
        private final JFrame frame;
        private final Timer settle = new Timer(150, event -> reconcile());
        private GraphicsConfiguration screen;
        private Rectangle work;

        BoundsGuard(JFrame frame) {
            this.frame = frame;
            settle.setRepeats(false);
            frame.addComponentListener(this);
            frame.addPropertyChangeListener("graphicsConfiguration", event -> settle.restart());
            frame.addWindowStateListener(event -> settle.restart());
        }

        @Override public void componentMoved(ComponentEvent event) { settle.restart(); }
        @Override public void componentResized(ComponentEvent event) { settle.restart(); }

        void remember() {
            screen = frame.getGraphicsConfiguration();
            work = workArea(frame);
        }

        private void reconcile() {
            if (!frame.isShowing() || frame.getExtendedState() != JFrame.NORMAL) return;
            GraphicsConfiguration previous = screen;
            Rectangle oldWork = work;
            remember();
            boolean changed = previous != screen || !work.equals(oldWork);
            if (changed) {
                frame.invalidate();
                frame.validate();
            }
            Dimension minimum = minimumSize(frame);
            Rectangle current = frame.getBounds();
            Rectangle target = constrainedBounds(current, work, minimum);
            // Refresh the native peer even when logical dimensions survived a DPI transition.
            if (changed || !frame.isMinimumSizeSet() || !minimum.equals(frame.getMinimumSize())) {
                frame.setMinimumSize(minimum);
            }
            // Leave ordinary moves alone, including intentional placement across displays.
            if ((changed || !current.getSize().equals(target.getSize())) && !target.equals(frame.getBounds())) {
                frame.setBounds(target);
                frame.validate();
            }
        }
    }

    public static void fitToContent(JFrame frame) {
        if (frame.getExtendedState() != JFrame.NORMAL) return;
        Rectangle work = workArea(frame);
        frame.setMinimumSize(null);
        frame.pack();
        Dimension minimum = minimumSize(frame);
        Rectangle fitted = constrainedBounds(frame.getBounds(), work, minimum);
        frame.setMinimumSize(minimum);
        frame.setBounds(work.x + Math.max(0, (work.width - fitted.width) / 2),
                work.y + Math.max(0, (work.height - fitted.height) / 2), fitted.width, fitted.height);
        BoundsGuard guard = (BoundsGuard) frame.getRootPane().getClientProperty(BoundsGuard.class);
        if (guard == null) {
            guard = new BoundsGuard(frame);
            frame.getRootPane().putClientProperty(BoundsGuard.class, guard);
        }
        guard.remember();
    }

    static JTextArea confirmationText(String text, int availableWidth) {
        JTextArea message = new JTextArea(text);
        message.setFont(UIManager.getFont("Label.font"));
        message.setForeground(UIManager.getColor("Label.foreground"));
        message.setEditable(false);
        message.setFocusable(false);
        message.setOpaque(false);
        message.setLineWrap(true);
        message.setWrapStyleWord(true);
        FontMetrics metrics = message.getFontMetrics(message.getFont());
        int width = 0;
        for (String line : text.split("\\n")) width = Math.max(width, metrics.stringWidth(line));
        int em = metrics.charWidth('M');
        width = Math.min(width + 2 * em, availableWidth / 2);
        // Allow for rounding and a narrower message column after moving between screens.
        message.setSize(Math.max(1, width - 4 * em), Short.MAX_VALUE);
        int height = message.getPreferredSize().height;
        message.setPreferredSize(new Dimension(width, height));
        message.setMinimumSize(new Dimension(1, height));
        return message;
    }

    static boolean confirmSettings(JFrame frame) {
        JTextArea message = confirmationText(Messages.settingsRestartConfirm(), workArea(frame).width);
        return JOptionPane.showConfirmDialog(frame, message, Messages.CHANGE_SIZE_TITLE,
                JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION;
    }

    public static void showNetworkContent(JFrame frame, SquaresPanel panel, ChatPanel chatPanel) {
        JPanel content = new JPanel(new BorderLayout(10, 0));
        content.add(panel, BorderLayout.CENTER);
        content.add(chatPanel, BorderLayout.EAST);
        frame.setContentPane(content);
        fitToContent(frame);
    }

    public static void installPauseHandling(JFrame frame, SquaresPanel panel) {
        Object existing = frame.getRootPane().getClientProperty(CLOCK_PAUSE_LISTENER_PROPERTY);
        if (existing instanceof WindowFocusListener) {
            frame.removeWindowFocusListener((WindowFocusListener) existing);
        }

        WindowFocusListener listener = new WindowAdapter() {
            @Override
            public void windowGainedFocus(WindowEvent event) {
                panel.setWindowActive(true);
            }

            @Override
            public void windowLostFocus(WindowEvent event) {
                panel.setWindowActive(false);
            }
        };

        frame.addWindowFocusListener(listener);
        frame.getRootPane().putClientProperty(CLOCK_PAUSE_LISTENER_PROPERTY, listener);
        panel.setWindowActive(frame.isActive());
    }
}
