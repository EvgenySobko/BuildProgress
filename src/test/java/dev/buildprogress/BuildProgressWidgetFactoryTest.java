package dev.buildprogress;

import org.junit.Test;

import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.FlowLayout;

import static dev.buildprogress.BuildProgressWidgetFactory.replaceCenter;
import static dev.buildprogress.BuildProgressWidgetFactory.summaryLabel;
import static dev.buildprogress.BuildProgressWidgetFactory.updateProgressBar;
import static org.junit.Assert.*;

public class BuildProgressWidgetFactoryTest {
    @Test
    public void progressBarUsesReportedValuesAndAnimatesOnlyVisibleUnknownProgress() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var bar = new JProgressBar(0, 100);

            updateProgressBar(bar, 37, true);
            assertTrue(bar.isVisible());
            assertFalse(bar.isIndeterminate());
            assertEquals(37, bar.getValue());

            updateProgressBar(bar, null, true);
            assertTrue(bar.isVisible());
            assertTrue(bar.isIndeterminate());

            updateProgressBar(bar, 0, true);
            assertFalse(bar.isIndeterminate());
            assertEquals(0, bar.getValue());

            updateProgressBar(bar, null, true);
            updateProgressBar(bar, null, false);
            assertFalse(bar.isVisible());
            assertFalse(bar.isIndeterminate());
        });
    }

    @Test
    public void summaryCountsTrackedOperationsBeforeFallingBackToNativeTasks() {
        assertEquals("2 tracked tasks", summaryLabel(2, 3));
        assertEquals("2 background tasks", summaryLabel(1, 2));
        assertNull(summaryLabel(0, 2));
        assertNull(summaryLabel(1, 1));
        assertNull(summaryLabel(1, 0));
        assertNull(summaryLabel(0, 1));
        assertNull(summaryLabel(0, 0));
    }

    @Test
    public void restoresTheSameNativeComponentToItsCenterSlot() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var slot = new JPanel(new BorderLayout());
            var nativeWidget = new JLabel("Native progress");
            var replacement = new JLabel("Build Progress");
            nativeWidget.setVisible(false);
            slot.add(nativeWidget, BorderLayout.CENTER);

            assertTrue(replaceCenter(slot, nativeWidget, replacement));
            assertSame(replacement, ((BorderLayout) slot.getLayout()).getLayoutComponent(BorderLayout.CENTER));
            assertNull(nativeWidget.getParent());
            assertTrue(replaceCenter(slot, replacement, nativeWidget));
            assertSame(nativeWidget, ((BorderLayout) slot.getLayout()).getLayoutComponent(BorderLayout.CENTER));
            assertFalse(nativeWidget.isVisible());
            assertNull(replacement.getParent());
        });
    }

    @Test
    public void leavesOccupiedAndChangedSlotsUntouched() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var slot = new JPanel(new BorderLayout());
            var nativeWidget = new JLabel("Native progress");
            var otherWidget = new JLabel("Other status item");
            var replacement = new JLabel("Build Progress");
            slot.add(nativeWidget, BorderLayout.CENTER);
            slot.add(otherWidget, BorderLayout.EAST);

            assertFalse(replaceCenter(slot, nativeWidget, replacement));
            assertSame(nativeWidget, ((BorderLayout) slot.getLayout()).getLayoutComponent(BorderLayout.CENTER));
            assertSame(slot, otherWidget.getParent());

            slot.remove(otherWidget);
            slot.setLayout(new FlowLayout());
            assertFalse(replaceCenter(slot, nativeWidget, replacement));
            assertSame(nativeWidget, slot.getComponent(0));
            assertNull(replacement.getParent());
        });
    }
}
