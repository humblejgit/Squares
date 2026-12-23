package cz.humblej.squares.ui;

import cz.humblej.squares.persistence.SyncSummary;
import cz.humblej.identity.client.AuthenticationException;
import org.junit.Test;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import static org.junit.Assert.*;

public class AccountPanelTest {
    private static final SyncSummary NORMAL = new SyncSummary(0, 0, 12, 0, 0, 4, 0);
    private static final SyncSummary ALL = new SyncSummary(3, 0, 42, 1, 23, 4, 1, null, true,
            2, 1, 1, 10, null);

    private static Component find(Container parent, String name) {
        for (Component child : parent.getComponents()) {
            if (name.equals(child.getName())) {
                return child;
            }
            if (child instanceof Container) {
                Component match = find((Container) child, name);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    private static void counts(Container panel, Object... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            JLabel count = (JLabel) find(panel, (String) pairs[i]);
            assertNotNull(pairs[i].toString(), count);
            assertEquals(pairs[i + 1].toString(), count.getText());
        }
    }

    @Test
    public void countsAreSubsetsAndEmptySectionsDisappear() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JPanel zero = AccountPanel.results(new SyncSummary(0, 0, 0, 0));
            counts(zero, "PENDING", 0, "SENDING", 0, "SENT", 0, "FAILED", 0);
            assertEquals(1, zero.getComponentCount());
            JPanel all = AccountPanel.results(ALL);
            counts(all, "PENDING", 3, "SENDING", 0, "SENT", 42, "FAILED", 1,
                    "PEER", 23, "EXPIRED", 10, "CLOCK", 1, "DEFERRED", 1,
                    "CONFLICT", 1, "MATCHED", 4, "EXCLUDED", 2);
            assertNotNull(find(all, "SYNC_REVIEW"));
            assertNotNull(find(all, "ONLINE_SYNC_LIMIT_NOTE"));
            assertNull(find(AccountPanel.results(new SyncSummary(0, 0, 25, 0, 25, 0, 0)),
                    "ONLINE_SYNC_LIMIT_NOTE"));
            assertNull(find(AccountPanel.results(NORMAL), "EXCLUDED"));
            assertFalse(panel(NORMAL, false).sync.isEnabled());
        });
    }

    @Test
    public void bothCatalogsHaveIdenticalKeysAndPlaceholders() throws Exception {
        Properties cs = catalog("cs");
        Properties en = catalog("en");
        assertEquals(cs.keySet(), en.keySet());
        for (String key : cs.stringPropertyNames()) {
            if (key.startsWith("ONLINE_SYNC") || key.startsWith("SYNC_")) {
                assertFalse(cs.getProperty(key).trim().isEmpty());
                assertFalse(en.getProperty(key).trim().isEmpty());
                assertEquals(key, cs.getProperty(key).replaceAll("[^{}0-9]", ""),
                        en.getProperty(key).replaceAll("[^{}0-9]", ""));
            }
        }
        assertEquals("Vyžaduje kontrolu hodin zařízení", cs.getProperty("ONLINE_SYNC_CLOCK"));
        assertEquals("Nepotvrzeno po 7 dnech", cs.getProperty("ONLINE_SYNC_EXPIRED"));
        assertEquals("Neshoda výsledků", cs.getProperty("ONLINE_SYNC_CONFLICT"));
    }

    @Test
    public void missingSubmissionLeavesActionsAvailableButGlobalErrorsRemainGlobal() throws Exception {
        String code = "game-submission-not-found";
        assertTrue(OnlineAccountDialog.missingSubmission(new AuthenticationException("", null, false, 404, code)));
        for (int status : new int[]{401, 403, 429, 503}) {
            assertFalse(OnlineAccountDialog.missingSubmission(
                    new AuthenticationException("", null, false, status, code)));
        }
        assertFalse(OnlineAccountDialog.missingSubmission(new AuthenticationException("", null, false, 404, null)));
        SwingUtilities.invokeAndWait(() -> {
            AccountPanel panel = panel(ALL, true);
            panel.showSyncWarning(Messages.SYNC_STATE_LOAD_FAILED);
            assertTrue(panel.sync.isEnabled());
            assertTrue(SwingUtilities.isDescendingFrom(panel.sync, panel));
        });
    }

    private static Properties catalog(String language) throws IOException {
        Properties p = new Properties();
        try (InputStreamReader reader = new InputStreamReader(AccountPanelTest.class.getResourceAsStream(
                "/i18n/messages_" + language + ".properties"), StandardCharsets.UTF_8)) {
            p.load(reader);
        }
        return p;
    }

    private static AccountPanel panel(SyncSummary summary, boolean here) {
        return new AccountPanel("jana", "Jana Nová", "Jana",
                "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222",
                false, true, here, summary);
    }

    @Test
    public void bothLanguagesFitSmallScreensWithAccessibleActions() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Messages.Language original = Messages.language();
            try {
                for (Messages.Language language : Messages.Language.values()) {
                    Messages.useLanguageForTests(language);
                    for (int scale : new int[]{100, 150}) {
                        layout(NORMAL, scale, language.code() + "-normal");
                        layout(ALL, scale, language.code() + "-all");
                        layout(new SyncSummary(123456789, 0, 999999999, 10000000), scale, null);
                    }
                }
            } finally {
                Messages.useLanguageForTests(original);
            }
        });
    }

    private static void layout(SyncSummary summary, int scale, String name) {
        AccountPanel panel = panel(summary, true);
        JPanel root = new JPanel(new BorderLayout());
        root.setBorder(BorderFactory.createEmptyBorder(14, 14, 14, 14));
        root.add(panel);
        Rectangle screen = new Rectangle(1366 * 100 / scale, 720 * 100 / scale);
        if (System.getProperty("squares.previewDir") != null && name != null) {
            System.out.println("Swing preview " + name + " " + scale + "% headless=" + GraphicsEnvironment.isHeadless());
        }
        JDialog dialog = GraphicsEnvironment.isHeadless() ? null : new JDialog();
        try {
            if (dialog != null) {
                dialog.setTitle(Messages.ONLINE_ACCOUNT_TITLE);
                dialog.setContentPane(root);
                OnlineAccountDialog.fit(dialog, screen);
                dialog.validate();
                assertTrue(dialog.getHeight() <= screen.height && dialog.getWidth() <= screen.width);
            } else {
                Dimension preferred = root.getPreferredSize();
                root.setSize(Math.min(preferred.width, screen.width), Math.min(preferred.height, screen.height - 36));
                layoutTree(root);
            }
            assertTrue(panel.actions.getY() + panel.actions.getHeight() <= panel.getHeight());
            assertTrue(panel.scroll.getHeight() > 0);
            for (Component button : panel.actions.getComponents()) {
                if (!(button instanceof JButton)) {
                    continue;
                }
                assertTrue(button.isFocusable() && button.isEnabled());
                assertTrue(button.getWidth() >= button.getPreferredSize().width);
                assertTrue(button.getHeight() >= button.getPreferredSize().height);
            }
            assertFalse(panel.scroll.getHorizontalScrollBar().isVisible());
            assertFits(panel);
            if (name != null) {
                render(root, scale, name);
                if (summary == ALL) {
                    JScrollBar bar = panel.scroll.getVerticalScrollBar();
                    assertTrue(bar.isVisible());
                    bar.setValue(bar.getMaximum());
                    assertTrue(panel.scroll.getViewport().getViewPosition().y > 0);
                    render(root, scale, name + "-bottom");
                }
            }
        } finally {
            if (dialog != null) {
                dialog.dispose();
            }
        }
    }

    private static void layoutTree(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) {
                layoutTree((Container) child);
            }
        }
    }

    private static void assertFits(Container c) {
        for (Component child : c.getComponents()) {
            if (child instanceof JLabel || child instanceof JTextArea) {
                assertTrue(child.toString(), child.getWidth() >= child.getPreferredSize().width
                        && child.getHeight() >= child.getPreferredSize().height);
            }
            if (child instanceof Container) {
                assertFits((Container) child);
            }
        }
    }

    private static void render(JPanel root, int scale, String name) {
        String directory = System.getProperty("squares.previewDir");
        if (directory == null) {
            return;
        }
        File output = new File(directory);
        assertTrue(output.isDirectory() || output.mkdirs());
        double factor = scale / 100.0;
        BufferedImage image = new BufferedImage((int) Math.ceil(root.getWidth() * factor),
                (int) Math.ceil(root.getHeight() * factor), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.scale(factor, factor);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            root.printAll(g);
            ImageIO.write(image, "png", new File(output, name + "-" + scale + ".png"));
        } catch (IOException e) {
            throw new AssertionError(e);
        } finally {
            g.dispose();
        }
    }
}
