package cocoon.host;

import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BiConsumer;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;

/**
 * Minimal activity manager for the single Cocoon task: starts activities the app asks for,
 * keeps them in a back stack, and runs Android's lifecycle transitions between them.
 * Intents for other packages (emulators, system settings) go to {@code externalHandler}.
 */
final class ActivityStack {
    private final Deque<ActivityController<? extends Activity>> stack = new ArrayDeque<>();
    /** Receives intents for other apps, with the activity that sent them (for results). */
    private final BiConsumer<Intent, Activity> externalHandler;

    ActivityStack(BiConsumer<Intent, Activity> externalHandler) { this.externalHandler = externalHandler; }

    Activity top() { return stack.isEmpty() ? null : stack.peek().get(); }

    boolean isEmpty() { return stack.isEmpty(); }

    void launch(Intent intent) throws ClassNotFoundException {
        Application app = RuntimeEnvironment.getApplication();
        ComponentName cn = intent.getComponent();
        if (cn == null) {
            ResolveInfo ri = app.getPackageManager().resolveActivity(intent, 0);
            if (ri != null && ri.activityInfo != null && app.getPackageName().equals(ri.activityInfo.packageName)) {
                cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
            }
        }
        if (cn == null || !app.getPackageName().equals(cn.getPackageName())) {
            externalHandler.accept(intent, top());
            return;
        }
        @SuppressWarnings("unchecked")
        Class<? extends Activity> cls = (Class<? extends Activity>) Class.forName(cn.getClassName());
        System.out.println("[am] start " + cn.flattenToShortString());
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0) {
            while (!stack.isEmpty()) destroy(stack.pop());
        }
        ActivityController<? extends Activity> prev = stack.peek();
        if (prev != null) prev.pause();
        ActivityController<? extends Activity> next = Robolectric.buildActivity(cls, intent);
        stack.push(next);
        next.setup();
        if (prev != null && !prev.get().isFinishing()) prev.stop();
    }

    /** Applies pending starts and finishes. Returns true if the top activity changed. */
    boolean pump() throws ClassNotFoundException {
        boolean changed = false;
        Application app = RuntimeEnvironment.getApplication();
        Intent next;
        while ((next = shadowOf(app).getNextStartedActivity()) != null) {
            Activity before = top();
            launch(next);
            changed |= before != top();
        }
        // Pop finished activities; if the top one went away, resume whatever it uncovered.
        boolean popped = false, topPopped = false;
        ActivityController<? extends Activity> oldTop = stack.peek();
        for (var it = stack.iterator(); it.hasNext(); ) {
            ActivityController<? extends Activity> c = it.next();
            if (c.get().isFinishing()) {
                it.remove();
                destroy(c);
                popped = true;
                topPopped |= c == oldTop;
            }
        }
        if (topPopped && !stack.isEmpty()) {
            ActivityController<? extends Activity> top = stack.peek();
            System.out.println("[am] resume " + top.get().getComponentName().flattenToShortString());
            top.restart().resume().visible();
            changed = true;
        }
        return changed || popped;
    }

    /**
     * Another app (a Windows emulator) came to the front: Cocoon's visible activity is paused
     * and stopped, as on a device. Returns false if there was nothing to send back.
     */
    boolean toBackground() {
        ActivityController<? extends Activity> top = stack.peek();
        if (top == null || top.get().isFinishing()) return false;
        System.out.println("[am] background " + top.get().getComponentName().flattenToShortString());
        top.pause().stop();
        return true;
    }

    /** The other app went away: Cocoon's top activity is restarted and resumed. */
    void toForeground() {
        ActivityController<? extends Activity> top = stack.peek();
        if (top == null) return;
        System.out.println("[am] foreground " + top.get().getComponentName().flattenToShortString());
        top.restart().resume().visible();
    }

    void back() {
        Activity a = top();
        if (a != null) a.onBackPressed();
    }

    private static void destroy(ActivityController<? extends Activity> c) {
        System.out.println("[am] destroy " + c.get().getComponentName().flattenToShortString());
        try { c.pause(); } catch (Throwable ignored) {}
        try { c.stop(); } catch (Throwable ignored) {}
        try { c.destroy(); } catch (Throwable t) { t.printStackTrace(); }
    }

    void shutdown() { while (!stack.isEmpty()) destroy(stack.pop()); }
}
