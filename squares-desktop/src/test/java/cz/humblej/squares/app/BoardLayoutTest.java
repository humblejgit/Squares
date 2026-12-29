package cz.humblej.squares.app;

import cz.humblej.squares.ui.SquaresPanel;
import org.junit.Test;

import javax.swing.*;
import javax.swing.text.BadLocationException;
import java.awt.*;
import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.Assert.*;

public class BoardLayoutTest {
    @Test public void transitionsUseTargetWorkAreaWithoutAccumulatingGrowth() {
        Rectangle left = new Rectangle(-1920, -180, 1920, 1040);
        Rectangle right = new Rectangle(0, 20, 1280, 693);
        Dimension large = new Dimension(544, 684);
        Dimension small = new Dimension(538, 671);
        Rectangle current = new Rectangle(95, 55, 544, 738);
        for (int i = 0; i < 20; i++) {
            current = AppWindowSupport.constrainedBounds(current, right, small);
            assertEquals(new Rectangle(95, 20, 544, 693), current);
            current.setLocation(-1500, -80);
            current = AppWindowSupport.constrainedBounds(current, left, large);
            assertEquals(new Rectangle(-1500, -80, 544, 693), current);
            current.setLocation(95, 20);
        }
        Rectangle fits = new Rectangle(77, 29, 600, 675);
        assertEquals(fits, AppWindowSupport.constrainedBounds(fits, right, small));
        assertEquals(new Rectangle(-1920, -180, 1920, 1040),
                AppWindowSupport.constrainedBounds(new Rectangle(-2000, -300, 2400, 1200), left, large));
    }

    @Test public void undersizedPeerRecoversBoardAndTwoMeasuredRows() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (int n : new int[]{5, 10}) {
                SquaresPanel panel = new SquaresPanel(n, n);
                panel.setClockEnabled(false);
                panel.setNetworkInfo("kiwi_" + String.join("", java.util.Collections.nCopies(40, "W")));
                JScrollPane pane = null;
                for (Component child : panel.getComponents()) {
                    if (child instanceof JScrollPane) pane = (JScrollPane) child;
                }
                assertNotNull(pane);
                JTextArea text = (JTextArea) pane.getViewport().getView();
                Font original = text.getFont();
                for (float scale : new float[]{1f, 1.25f, 1.5f, 1f}) {
                    text.setFont(original.deriveFont(original.getSize2D() * scale));
                    int line = text.getFontMetrics(text.getFont()).getHeight();
                    Dimension min = panel.getMinimumSize();
                    Rectangle work = new Rectangle(-1280, 0, 1280, min.height + line);
                    Rectangle repaired = AppWindowSupport.constrainedBounds(
                            new Rectangle(-1250, 100, 200, 300), work, min);
                    assertTrue(work.contains(repaired));
                    panel.setSize(repaired.getSize());
                    panel.doLayout();
                    pane.doLayout();
                    assertTrue(pane.getY() > 90 + 48 * n);
                    assertTrue(pane.getViewport().getHeight() >= 2 * line);
                    assertTrue(pane.getY() + pane.getHeight() <= panel.getHeight());
                    work.height = min.height - 1;
                    assertEquals(min.height, AppWindowSupport.constrainedBounds(repaired, work, min).height);
                }
            }
        });
    }

    @Test public void confirmationWrapsBothParagraphsWithoutTakingFocus() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (String code : new String[]{"cs", "en"}) {
                String text = ResourceBundle.getBundle("i18n.messages", new Locale(code))
                        .getString("SETTINGS_RESTART_CONFIRM");
                for (int width : new int[]{400, 1280, 1920}) {
                    JTextArea area = AppWindowSupport.confirmationText(text, width);
                    assertEquals(text, area.getText());
                    assertFalse(area.isFocusable());
                    assertFalse(area.isEditable());
                    Dimension size = area.getPreferredSize();
                    assertTrue(size.width <= width / 2);
                    int em = area.getFontMetrics(area.getFont()).charWidth('M');
                    area.setSize(size.width - 3 * em, size.height);
                    try {
                        for (int i = 0; i < text.length(); i++) {
                            if (!Character.isWhitespace(text.charAt(i))) {
                                Rectangle glyph = area.modelToView(i);
                                assertTrue(glyph.toString(), new Rectangle(area.getSize()).contains(glyph));
                            }
                        }
                    } catch (BadLocationException e) {
                        throw new AssertionError(e);
                    }
                }
            }
        });
    }
}
