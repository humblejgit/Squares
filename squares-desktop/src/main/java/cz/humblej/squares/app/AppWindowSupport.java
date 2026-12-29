package cz.humblej.squares.app;

import cz.humblej.squares.ui.ChatPanel;
import cz.humblej.squares.ui.SquaresPanel;

import javax.swing.JFrame;
import javax.swing.JPanel;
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
        if (window == null || !window.isShowing()) {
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

    public static void fitToContent(JFrame frame) {
        // Remember the monitor before packing. Both frame heights already include menu and decorations.
        Rectangle work = workArea(frame);
        frame.setMinimumSize(null);
        frame.pack();
        int height = Math.max(frame.getMinimumSize().height, Math.min(frame.getHeight(), work.height));
        frame.setSize(frame.getWidth(), height);
        frame.setMinimumSize(frame.getSize());
        frame.setLocation(work.x + Math.max(0, (work.width - frame.getWidth()) / 2),
                work.y + Math.max(0, (work.height - frame.getHeight()) / 2));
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
