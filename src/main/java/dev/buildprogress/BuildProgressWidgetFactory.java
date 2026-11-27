package dev.buildprogress;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.CustomStatusBarWidget;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.StatusBarWidget;
import com.intellij.openapi.wm.StatusBarWidgetFactory;
import com.intellij.openapi.wm.ex.StatusBarEx;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.FlowLayout;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.util.ArrayList;
import java.util.Objects;
import java.util.stream.Collectors;

public final class BuildProgressWidgetFactory implements StatusBarWidgetFactory, DumbAware {
    private static final String NATIVE_PANEL =
            "com.intellij.openapi.wm.impl.status.InfoAndProgressPanel$InlineProgressPanel";
    private static final String NATIVE_WRAPPER = "com.intellij.ui.components.panels.NonOpaquePanel";

    @Override public String getId() { return BuildProgressService.WIDGET_ID; }
    @Override public String getDisplayName() { return "Studio Build Progress"; }
    @Override public StatusBarWidget createWidget(Project project) { return new Widget(project); }
    @Override public void disposeWidget(StatusBarWidget widget) { Disposer.dispose(widget); }

    private record Activity(String label, Integer percent, boolean estimated) {
        String caption() {
            return percent == null ? label : label + " · " + (estimated ? "~" : "") + percent + "%";
        }
    }

    private record Slot(JPanel parent, BorderLayout layout, Component stock) {
        boolean containsOnly(Component child) {
            return parent.getLayout() == layout && parent.getComponentCount() == 1
                    && layout.getLayoutComponent(BorderLayout.CENTER) == child && child.getParent() == parent;
        }

        boolean exchange(Component from, Component to) {
            return containsOnly(from) && replaceCenter(parent, from, to);
        }
    }

    // EDT only: the swap is permitted solely for an intact center slot and an unattached replacement.
    static boolean replaceCenter(JPanel parent, Component from, Component to) {
        if (!(parent.getLayout() instanceof BorderLayout layout) || parent.getComponentCount() != 1
                || layout.getLayoutComponent(BorderLayout.CENTER) != from || from.getParent() != parent
                || to.getParent() != null) return false;
        parent.remove(from);
        parent.add(to, BorderLayout.CENTER);
        parent.revalidate();
        parent.repaint();
        return true;
    }

    private static Slot findSlot(Container root) {
        // ponytail: this presentation is specific to Studio 262; keep the normal widget if its layout changes.
        if (root instanceof JPanel panel && root.getClass().getName().equals(NATIVE_WRAPPER)
                && panel.getLayout() instanceof BorderLayout layout && panel.getComponentCount() == 1) {
            Component child = layout.getLayoutComponent(BorderLayout.CENTER);
            if (child != null && child.getClass().getName().equals(NATIVE_PANEL)) {
                return new Slot(panel, layout, child);
            }
        }
        for (Component child : root.getComponents()) {
            if (child instanceof Container container) {
                Slot slot = findSlot(container);
                if (slot != null) return slot;
            }
        }
        return null;
    }

    private static final class Widget implements CustomStatusBarWidget, StatusBarWidget.Multiframe {
        private final Project project;
        private final Face fallback = new Face(this::toggleProcesses);
        private final Face inPlace = new Face(this::toggleProcesses);
        private final JPanel host = new JPanel(new BorderLayout());
        private final JPanel stockParking = new JPanel(new BorderLayout());
        private final Timer timer = new Timer(250, ignored -> refresh());
        private final HierarchyListener visibility = event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) updateVisibility();
        };
        private StatusBar statusBar;
        private Slot slot;
        private boolean lostSlot;
        private volatile boolean disposed;

        private Widget(Project project) {
            this.project = project;
            host.setOpaque(false);
            // Studio needs the original inline panel rooted to update its native tasks.
            // Hide its parent, leaving the original panel's local visibility under Studio's control.
            stockParking.setVisible(false);
            host.add(stockParking, BorderLayout.EAST);
            host.add(inPlace, BorderLayout.CENTER);
        }

        @Override public String ID() { return BuildProgressService.WIDGET_ID; }
        @Override public JComponent getComponent() { return fallback; }
        @Override public StatusBarWidget copy() { return new Widget(project); }

        @Override
        public void install(StatusBar bar) {
            // Studio calls install before registering the component.
            SwingUtilities.invokeLater(() -> {
                if (disposed || project.isDisposed()) return;
                detach();
                statusBar = bar;
                lostSlot = false;
                bar.getComponent().addHierarchyListener(visibility);
                fallback.setPopupAvailable(bar instanceof StatusBarEx);
                inPlace.setPopupAvailable(bar instanceof StatusBarEx);
                updateVisibility();
            });
        }

        private void updateVisibility() {
            if (!disposed && !project.isDisposed() && statusBar != null && statusBar.getComponent().isShowing()) {
                timer.start();
                refresh();
            } else {
                timer.stop();
                releaseSlot();
                fallback.showActivity(null, null);
            }
        }

        private void refresh() {
            if (disposed || project.isDisposed() || statusBar == null || !statusBar.getComponent().isShowing()) {
                updateVisibility();
                return;
            }

            var activities = new ArrayList<Activity>(5);
            var sources = project.getService(CommitIndexProgressService.class);
            StatusBarEx nativeBar = statusBar instanceof StatusBarEx bar ? bar : null;
            var commit = sources.commitProgress(nativeBar);
            if (commit != null) activities.add(new Activity(commit.label(), commit.percent(), false));
            var pushService = project.getServiceIfCreated(PushProgressService.class);
            var push = pushService == null ? null : pushService.activeProgress();
            if (push != null) activities.add(new Activity(push.label(), push.percent(), true));

            var buildService = project.getServiceIfCreated(BuildProgressService.class);
            var build = buildService == null ? null : buildService.snapshot();
            if (build != null && build.state() == TaskProgressTracker.State.PREPARING) {
                activities.add(new Activity("Build: preparing", null, false));
            } else if (build != null && build.state() == TaskProgressTracker.State.RUNNING) {
                String label = build.percent() == null ? "Build: " + build.completed() + " tasks completed"
                        : "Build (" + build.completed() + "/" + build.total() + ")";
                activities.add(new Activity(label, build.percent(), true));
            }

            if (nativeBar != null) {
                var sync = sources.syncProgress(nativeBar);
                if (sync != null) activities.add(new Activity(sync.label(), sync.percent(), false));
                var index = sources.indexingProgress(nativeBar);
                if (index != null) activities.add(new Activity(index.label(), index.percent(), false));
            }

            if (activities.isEmpty()) {
                releaseSlot();
                fallback.showActivity(null, null);
                return;
            }
            Activity selected = activities.getFirst();
            String tooltip = activities.stream().map(Activity::caption).collect(Collectors.joining("; "));
            boolean inNativeSlot = claimSlot();
            inPlace.showActivity(inNativeSlot ? selected : null, tooltip);
            fallback.showActivity(inNativeSlot ? null : selected, tooltip);
        }

        private boolean claimSlot() {
            if (slot != null) {
                if (slot.containsOnly(host) && slot.stock.getParent() == stockParking
                        && SwingUtilities.isDescendingFrom(slot.parent, statusBar.getComponent())) return true;
                releaseSlot();
                lostSlot = true;
            }
            if (lostSlot || !(statusBar instanceof StatusBarEx)) return false;
            Slot candidate = findSlot(statusBar.getComponent());
            if (candidate == null || !candidate.exchange(candidate.stock, host)) return false;
            stockParking.add(candidate.stock, BorderLayout.CENTER);
            slot = candidate;
            return true;
        }

        private void releaseSlot() {
            if (slot == null) return;
            boolean ownsStock = slot.stock.getParent() == stockParking;
            if (ownsStock) stockParking.remove(slot.stock);
            if (!ownsStock || !slot.exchange(host, slot.stock)) {
                // Another owner has changed this container. Remove only our own component.
                if (host.getParent() == slot.parent) {
                    boolean ownsCenter = slot.parent.getLayout() == slot.layout
                            && slot.layout.getLayoutComponent(BorderLayout.CENTER) == host;
                    slot.parent.remove(host);
                    if (ownsCenter && ownsStock) slot.parent.add(slot.stock, BorderLayout.CENTER);
                    slot.parent.revalidate();
                    slot.parent.repaint();
                }
                lostSlot = true;
            }
            slot = null;
            inPlace.showActivity(null, null);
        }

        private void toggleProcesses() {
            if (!disposed && statusBar instanceof StatusBarEx nativeBar) {
                nativeBar.setProcessWindowOpen(!nativeBar.isProcessWindowOpen());
            }
        }

        private void detach() {
            timer.stop();
            releaseSlot();
            if (statusBar != null) statusBar.getComponent().removeHierarchyListener(visibility);
            statusBar = null;
        }

        @Override
        public void dispose() {
            disposed = true;
            if (SwingUtilities.isEventDispatchThread()) detach();
            else SwingUtilities.invokeLater(this::detach);
        }
    }

    private static final class Face extends JPanel {
        private final JButton label = new JButton();
        private final JProgressBar bar = new JProgressBar(0, 100);
        private Activity current;
        private String tooltip;

        Face(Runnable openProcesses) {
            super(new FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0));
            setOpaque(false);
            setVisible(false);
            label.setContentAreaFilled(false);
            label.setBorder(JBUI.Borders.empty(0, 2));
            label.addActionListener(ignored -> openProcesses.run());
            bar.setPreferredSize(JBUI.size(80, 8));
            add(label);
            add(bar);
        }

        void setPopupAvailable(boolean available) {
            label.setEnabled(available);
        }

        void showActivity(Activity activity, String details) {
            if (activity == null) {
                if (current != null) {
                    bar.setIndeterminate(false);
                    setVisible(false);
                    current = null;
                }
                return;
            }
            if (!activity.equals(current)) {
                current = activity;
                label.setText(activity.caption());
                bar.getAccessibleContext().setAccessibleName(activity.label());
                bar.setIndeterminate(activity.percent() == null);
                bar.setValue(activity.percent() == null ? 0 : activity.percent());
                setVisible(true);
            }
            if (!Objects.equals(tooltip, details)) {
                tooltip = details;
                label.setToolTipText(details + " — Open Background Tasks");
                bar.setToolTipText(details);
            }
        }
    }
}
