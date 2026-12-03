package dev.buildprogress;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.ui.popup.PopupShowOptions;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.CustomStatusBarWidget;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.StatusBarWidget;
import com.intellij.openapi.wm.StatusBarWidgetFactory;
import com.intellij.openapi.wm.ex.StatusBarEx;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public final class BuildProgressWidgetFactory implements StatusBarWidgetFactory, DumbAware {
    private static final String NATIVE_PANEL =
            "com.intellij.openapi.wm.impl.status.InfoAndProgressPanel$InlineProgressPanel";
    private static final String NATIVE_WRAPPER = "com.intellij.ui.components.panels.NonOpaquePanel";
    private static final int TASK_POPUP_WIDTH = 430;

    @Override public String getId() { return BuildProgressService.WIDGET_ID; }
    @Override public String getDisplayName() { return "Studio Build Progress"; }
    @Override public StatusBarWidget createWidget(Project project) { return new Widget(project); }
    @Override public void disposeWidget(StatusBarWidget widget) { Disposer.dispose(widget); }

    private record Activity(String label, Integer percent, boolean estimated) {
        String caption() {
            return percent == null ? label : label + " · " + percentText();
        }

        String percentText() {
            return percent == null ? "" : (estimated ? "~" : "") + percent + "%";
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

    static String summaryLabel(int tracked, int nativeRunning) {
        if (tracked > 1) return tracked + " tracked tasks";
        return tracked == 1 && nativeRunning > 1 ? nativeRunning + " background tasks" : null;
    }

    static void updateProgressBar(JProgressBar bar, Integer percent, boolean showProgress) {
        bar.setIndeterminate(showProgress && percent == null);
        bar.setValue(showProgress && percent != null ? percent : 0);
        bar.setVisible(showProgress);
    }

    private static final class Widget implements CustomStatusBarWidget, StatusBarWidget.Multiframe {
        private final Project project;
        private final Face fallback = new Face(this::openTasks);
        private final Face inPlace = new Face(this::openTasks);
        private final JPanel host = new JPanel(new BorderLayout());
        private final JPanel stockParking = new JPanel(new BorderLayout());
        private final Timer timer = new Timer(250, ignored -> refresh());
        private final HierarchyListener visibility = event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) updateVisibility();
        };
        private StatusBar statusBar;
        private Slot slot;
        private List<Activity> activities = List.of();
        private boolean showTaskPopup;
        private JBPopup taskPopup;
        private JPanel popupRows;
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
                updateVisibility();
            });
        }

        private void updateVisibility() {
            if (!disposed && !project.isDisposed() && statusBar != null && statusBar.getComponent().isShowing()) {
                timer.start();
                refresh();
            } else {
                timer.stop();
                activities = List.of();
                showTaskPopup = false;
                closePopup();
                releaseSlot();
                fallback.showActivity(null, false, null);
            }
        }

        private void refresh() {
            if (disposed || project.isDisposed() || statusBar == null || !statusBar.getComponent().isShowing()) {
                updateVisibility();
                return;
            }

            var active = new ArrayList<Activity>(5);
            var sources = project.getService(CommitIndexProgressService.class);
            StatusBarEx nativeBar = statusBar instanceof StatusBarEx bar ? bar : null;
            sources.commitProgress(nativeBar).forEach(commit -> active.add(new Activity(commit.label(), commit.percent(), false)));
            var pushService = project.getServiceIfCreated(PushProgressService.class);
            if (pushService != null) {
                pushService.activeProgress().forEach(push -> active.add(new Activity(push.label(), push.percent(), true)));
            }

            var buildService = project.getServiceIfCreated(BuildProgressService.class);
            if (buildService != null) {
                for (var build : buildService.activeSnapshots()) {
                    if (build.state() == TaskProgressTracker.State.PREPARING) {
                        active.add(new Activity("Build: preparing", null, false));
                    } else if (build.state() == TaskProgressTracker.State.RUNNING) {
                        String label = build.percent() == null ? "Build: " + build.completed() + " tasks completed"
                                : "Build (" + build.completed() + "/" + build.total() + ")";
                        active.add(new Activity(label, build.percent(), true));
                    }
                }
            }

            sources.syncProgress(nativeBar).forEach(sync -> active.add(new Activity(sync.label(), sync.percent(), false)));
            sources.indexingProgress(nativeBar).forEach(index -> active.add(new Activity(index.label(), index.percent(), false)));
            activities = active;
            updatePopup();

            if (activities.isEmpty()) {
                showTaskPopup = false;
                releaseSlot();
                fallback.showActivity(null, false, null);
                return;
            }

            boolean multipleTracked = activities.size() > 1;
            int nativeCount = 0;
            if (!multipleTracked && nativeBar != null) {
                for (var task : nativeBar.getBackgroundProcessModels()) {
                    if (task.getSecond().isRunning()) nativeCount++;
                }
            }
            String summary = summaryLabel(activities.size(), nativeCount);
            showTaskPopup = summary != null;
            Activity selected = showTaskPopup ? new Activity(summary, null, false) : activities.getFirst();
            String tooltip = showTaskPopup ? "Show tracked task progress" : selected.caption() + " — Open Background Tasks";

            boolean inNativeSlot = claimSlot();
            inPlace.setPopupAvailable(showTaskPopup || nativeBar != null);
            fallback.setPopupAvailable(showTaskPopup || nativeBar != null);
            inPlace.showActivity(inNativeSlot ? selected : null, !showTaskPopup, tooltip);
            fallback.showActivity(inNativeSlot ? null : selected, !showTaskPopup, tooltip);
        }

        private void openTasks(JButton anchor) {
            if (disposed || project.isDisposed() || !anchor.isShowing()) return;
            boolean wasOpen = taskPopup != null && !taskPopup.isDisposed();
            closePopup();
            if (!showTaskPopup) {
                toggleProcesses();
                return;
            }
            if (wasOpen) return;

            StatusBarEx nativeBar = statusBar instanceof StatusBarEx bar ? bar : null;
            if (nativeBar != null && nativeBar.isProcessWindowOpen()) nativeBar.setProcessWindowOpen(false);

            popupRows = new JPanel(new GridLayout(0, 1));
            refreshPopupRows();
            var scrollContent = new JPanel(new BorderLayout());
            scrollContent.add(popupRows, BorderLayout.NORTH);
            var scroll = new JBScrollPane(scrollContent, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            scroll.setFocusable(true);
            scroll.getAccessibleContext().setAccessibleName("Tracked task progress");
            int rowHeight = popupRows.getComponent(0).getPreferredSize().height;
            int visibleHeight = Math.min(activities.size(), 6) * rowHeight;
            var insets = scroll.getInsets();
            scroll.setPreferredSize(new Dimension(JBUI.scale(TASK_POPUP_WIDTH), visibleHeight + insets.top + insets.bottom));
            var content = new JPanel(new BorderLayout(0, JBUI.scale(8)));
            content.setBorder(JBUI.Borders.empty(8));
            content.add(scroll, BorderLayout.CENTER);
            if (nativeBar != null) {
                var openNative = new JButton("Open Studio Processes");
                openNative.addActionListener(ignored -> {
                    closePopup();
                    nativeBar.setProcessWindowOpen(true);
                });
                content.add(openNative, BorderLayout.SOUTH);
            }

            taskPopup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, scroll)
                    .setProject(project)
                    .setTitle("Tracked tasks")
                    .setFocusable(true)
                    .setRequestFocus(true)
                    .setCancelOnClickOutside(true)
                    .setCancelKeyEnabled(true)
                    .createPopup();
            taskPopup.show(PopupShowOptions.aboveComponent(anchor));
        }

        private void updatePopup() {
            if (taskPopup == null) return;
            if (activities.isEmpty() || taskPopup.isDisposed()) {
                closePopup();
                return;
            }
            refreshPopupRows();
        }

        private void refreshPopupRows() {
            int previousCount = popupRows.getComponentCount();
            for (int i = previousCount - 1; i >= activities.size(); i--) popupRows.remove(i);
            for (int i = 0; i < activities.size(); i++) {
                if (i >= previousCount) popupRows.add(new TaskRow());
                ((TaskRow) popupRows.getComponent(i)).update(activities.get(i));
            }
            if (previousCount != activities.size()) {
                popupRows.revalidate();
                popupRows.repaint();
            }
        }

        private void closePopup() {
            JBPopup popup = taskPopup;
            taskPopup = null;
            popupRows = null;
            if (popup != null && !popup.isDisposed()) popup.cancel();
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
            closePopup();
            stockParking.add(candidate.stock, BorderLayout.CENTER);
            slot = candidate;
            return true;
        }

        private void releaseSlot() {
            if (slot == null) return;
            closePopup();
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
            inPlace.showActivity(null, false, null);
        }

        private void toggleProcesses() {
            if (!disposed && statusBar instanceof StatusBarEx nativeBar) {
                nativeBar.setProcessWindowOpen(!nativeBar.isProcessWindowOpen());
            }
        }

        private void detach() {
            timer.stop();
            activities = List.of();
            showTaskPopup = false;
            closePopup();
            releaseSlot();
            fallback.showActivity(null, false, null);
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

    private static final class TaskRow extends JPanel {
        private final JLabel label = new JLabel();
        private final JLabel percent = new JLabel();
        private final JProgressBar bar = new JProgressBar(0, 100);
        private Activity current;

        TaskRow() {
            super(new BorderLayout(0, JBUI.scale(4)));
            setBorder(JBUI.Borders.empty(6, 6, 8, 6));
            bar.setPreferredSize(JBUI.size(180, 8));
            var header = new JPanel(new BorderLayout(JBUI.scale(8), 0));
            header.add(label, BorderLayout.CENTER);
            header.add(percent, BorderLayout.LINE_END);
            add(header, BorderLayout.NORTH);
            add(bar, BorderLayout.CENTER);
        }

        @Override public Dimension getPreferredSize() {
            Dimension size = super.getPreferredSize();
            size.width = Math.min(size.width, JBUI.scale(TASK_POPUP_WIDTH - 24));
            return size;
        }

        void update(Activity activity) {
            if (activity.equals(current)) return;
            current = activity;
            String caption = activity.caption();
            label.setText(activity.label());
            label.setToolTipText(caption);
            label.getAccessibleContext().setAccessibleName(caption);
            percent.setText(activity.percentText());
            percent.setVisible(activity.percent() != null);
            bar.getAccessibleContext().setAccessibleName(activity.label());
            updateProgressBar(bar, activity.percent(), true);
        }
    }

    private static final class Face extends JPanel {
        private final JButton label = new JButton();
        private final JProgressBar bar = new JProgressBar(0, 100);
        private Activity current;
        private String tooltip;

        Face(Consumer<JButton> openTasks) {
            super(new FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0));
            setOpaque(false);
            setVisible(false);
            label.setContentAreaFilled(false);
            label.setBorder(JBUI.Borders.empty(0, 2));
            label.addActionListener(ignored -> openTasks.accept(label));
            bar.setPreferredSize(JBUI.size(80, 8));
            add(label);
            add(bar);
        }

        void setPopupAvailable(boolean available) {
            label.setEnabled(available);
        }

        void showActivity(Activity activity, boolean showProgress, String details) {
            if (activity == null) {
                if (current != null) {
                    updateProgressBar(bar, null, false);
                    setVisible(false);
                    current = null;
                }
                return;
            }
            if (!activity.equals(current) || bar.isVisible() != showProgress) {
                current = activity;
                label.setText(activity.caption());
                bar.getAccessibleContext().setAccessibleName(activity.label());
                updateProgressBar(bar, activity.percent(), showProgress);
                setVisible(true);
            }
            if (!Objects.equals(tooltip, details)) {
                tooltip = details;
                label.setToolTipText(details);
                bar.setToolTipText(activity.caption());
            }
        }
    }
}
