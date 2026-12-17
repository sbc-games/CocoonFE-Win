package cocoon.host;

import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/** Entry point: boots the Android runtime sandbox and runs the Cocoon session inside it. */
public final class Main {
    public static void main(String[] args) {
        if (!Boolean.getBoolean("cocoon.headless")) {
            // The Android runtime sets java.awt.headless=true when it starts; AWT decides once,
            // on first use, so bring up the desktop toolkit before that happens.
            System.setProperty("java.awt.headless", "false");
            java.awt.GraphicsEnvironment.isHeadless();
            java.awt.Toolkit.getDefaultToolkit();
        }
        Result r = new JUnitCore().run(Request.method(CocoonSession.class, "run"));
        for (Failure f : r.getFailures()) {
            System.err.println(f.getTrace());
        }
        System.exit(r.wasSuccessful() ? 0 : 1);
    }
}
