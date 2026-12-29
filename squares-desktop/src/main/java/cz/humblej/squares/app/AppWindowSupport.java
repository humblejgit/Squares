package cz.humblej.squares.app;

import cz.humblej.squares.ui.ChatPanel;
import cz.humblej.squares.ui.SquaresPanel;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.GraphicsConfiguration;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.event.WindowFocusListener;

public final class AppWindowSupport {
    private static final String CLOCK_PAUSE_LISTENER_PROPERTY = "squares.clockPauseListener";

    private AppWindowSupport() {
    }

    public static void growForInfo(SquaresPanel panel) {
        Window window = SwingUtilities.getWindowAncestor(panel);
        if (window == null || !window.isShowing()) {
            return;
        }
        int extra = panel.getPreferredSize().height - panel.getHeight();
        int room = usableBottom(window) - window.getY();
        int height = Math.min(window.getHeight() + extra, room);
        if (height > window.getHeight()) {
            window.setSize(window.getWidth(), height);
        }
    }

    private static int usableBottom(Window window) {
        GraphicsConfiguration screen = window.getGraphicsConfiguration();
        Rectangle bounds = screen.getBounds();
        return bounds.y + bounds.height - window.getToolkit().getScreenInsets(screen).bottom;
    }

    public static void fitToContent(JFrame frame) {
        frame.setMinimumSize(null);
        frame.pack();
        GraphicsConfiguration screen = frame.getGraphicsConfiguration();
        int top = screen.getBounds().y + frame.getToolkit().getScreenInsets(screen).top;
        int available = usableBottom(frame) - top;
        // Only cap the additional text height. The board itself has fixed-size cells.
        int minimum = frame.getMinimumSize().height;
        if (frame.getHeight() > available && frame.getHeight() > minimum) {
            frame.setSize(frame.getWidth(), Math.max(minimum, available));
        }
        frame.setMinimumSize(frame.getSize());
        frame.setLocationRelativeTo(null);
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
