package cz.humblej.squares.ui;

import org.junit.Test;

import javax.swing.*;
import java.awt.*;

import static org.junit.Assert.*;

public class BoardWindowTest {
    private static final String WIDE = "WWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWW";
    private static final String NAME = "Žluťoučký kůň úpěl ďábelské ódy Řehoř ě";

    private static void layout(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) layout((Container) child);
        }
    }

    private static JScrollPane scroll(SquaresPanel panel) {
        for (Component c : panel.getComponents()) {
            if (c instanceof JScrollPane) return (JScrollPane) c;
        }
        throw new AssertionError();
    }

    private static Font rowFont(JTextArea area, int target) {
        Font base = area.getFont();
        Font closest = base;
        int distance = Integer.MAX_VALUE;
        for (int i = 16; i <= 120; i++) {
            Font candidate = base.deriveFont(i / 4f);
            int delta = Math.abs(area.getFontMetrics(candidate).getHeight() - target);
            if (delta < distance) {
                closest = candidate;
                distance = delta;
            }
        }
        assertTrue("No usable row height near " + target, distance <= 1);
        return closest;
    }

    private static int referenceHeight(JTextArea area, String message, int width) {
        JTextArea reference = new JTextArea(message);
        reference.setFont(area.getFont());
        reference.setLineWrap(area.getLineWrap());
        reference.setWrapStyleWord(area.getWrapStyleWord());
        reference.setMargin(area.getMargin());
        reference.setBorder(area.getBorder());
        reference.setSize(width, Short.MAX_VALUE);
        return reference.getPreferredSize().height;
    }

    @Test public void widePanelMeasuresAtLiveWidthBeforeWindowGrowth() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SquaresPanel panel = new SquaresPanel(5, 5);
            panel.setClockEnabled(false);
            JScrollPane pane = scroll(panel);
            JTextArea area = (JTextArea) pane.getViewport().getView();
            Font[] fonts = {area.getFont(), rowFont(area, 17), rowFont(area, 23)};
            String message = Messages.localInfo(5, 5, WIDE, NAME);
            for (int width : new int[]{834, 1084}) {
                panel.setSize(width, 426);
                boolean distinguishesWidths = false;
                for (Font font : fonts) {
                    area.setFont(font);
                    panel.setNetworkInfo(Messages.localInfo(5, 5, "mango", "Guest"));
                    layout(panel);
                    int available = pane.getViewport().getHeight();
                    int live = referenceHeight(area, message, pane.getWidth());
                    int narrow = referenceHeight(area, message, 240);
                    distinguishesWidths |= live <= available && narrow > available;
                    for (int i = 0; i < 3; i++) {
                        panel.setNetworkInfo(message);
                        // Capture the measurement before layout can replace it with the viewport size.
                        assertEquals("live width at " + width, live, area.getPreferredSize().height);
                        layout(panel);
                        layout(panel);
                        assertEquals(live > available, pane.getVerticalScrollBar().isVisible());
                    }
                }
                assertTrue("Need text fitting only at live width " + width, distinguishesWidths);
            }
        });
    }

    @Test public void lowScreenFitsBoardAndLastCharacterAfterScrolling() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SquaresPanel panel = new SquaresPanel(10, 10);
            panel.setClockEnabled(false);
            JRootPane root = new JRootPane();
            root.setContentPane(panel);
            JMenuBar menu = new JMenuBar();
            menu.add(new JMenu("Game"));
            menu.setPreferredSize(new Dimension(100, 23));
            root.setJMenuBar(menu);
            int available = 693 - 26;
            JScrollPane pane = scroll(panel);
            JTextArea area = (JTextArea) pane.getViewport().getView();
            Font small = rowFont(area, 17);
            Font large = rowFont(area, 23);
            String regular = Messages.localInfo(10, 10, "mango", "Guest");
            for (Font font : new Font[]{area.getFont(), small, large}) {
                area.setFont(font);
                for (String message : new String[]{regular, Messages.localInfo(10, 10, WIDE, NAME)}) {
                    panel.setNetworkInfo(message);
                    root.setSize(528, Math.max(root.getMinimumSize().height, available));
                    layout(root);
                    layout(root); // Revalidate after the scrollbar changes the wrapping width.
                    assertTrue("root exceeds workspace: " + root.getHeight(), root.getHeight() <= available);
                    assertTrue(pane.getY() > 90 + 480);
                    assertTrue(pane.getY() + pane.getHeight() <= panel.getHeight());
                    int required = referenceHeight(area, message, pane.getWidth());
                    boolean overflow = required > pane.getViewport().getHeight();
                    if (message.equals(regular)) {
                        if (font == small) assertFalse("Short text should fit small rows", overflow);
                        if (font == large) assertTrue("Short text must overflow tall rows", overflow);
                    }
                    JScrollBar bar = pane.getVerticalScrollBar();
                    assertEquals(overflow, bar.isVisible());
                    bar.setValue(bar.getMaximum());
                    assertEquals(overflow, pane.getViewport().getViewPosition().y > 0);
                    try {
                        Rectangle end = area.modelToView(message.length() - 1);
                        assertTrue(end + " vs " + pane.getViewport().getViewRect(),
                                pane.getViewport().getViewRect().contains(end));
                        assertTrue(new Rectangle(root.getSize()).contains(SwingUtilities.convertRectangle(area, end, root)));
                    } catch (javax.swing.text.BadLocationException e) {
                        throw new AssertionError(e);
                    }
                    bar.setValue(0);
                    assertEquals(0, pane.getViewport().getViewPosition().y);
                }
            }
        });
    }
}
