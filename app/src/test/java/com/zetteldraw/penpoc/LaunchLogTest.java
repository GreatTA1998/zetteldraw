package com.zetteldraw.penpoc;

import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class LaunchLogTest {
    @Test
    public void crashIsOnDiskPastThePerLaunchCapAfterEveryEarlierLine() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        LaunchLog.start(app);
        for (int i = 0; i < 700; i++) {
            LaunchLog.mark("busy " + i);
        }
        LaunchLog.fatal("process crash on main\njava.lang.OutOfMemoryError: boom");

        String text = new String(Files.readAllBytes(
                new File(app.getFilesDir(), LaunchLog.FILE_NAME).toPath()), StandardCharsets.UTF_8);
        assertTrue("capped launch still keeps the crash, last",
                text.endsWith(" FATAL process crash on main\njava.lang.OutOfMemoryError: boom\n"));
    }

    @Test
    public void viewerSeesANewMarkWithoutRestart() {
        Application app = RuntimeEnvironment.getApplication();
        LaunchLog.start(app);
        // Earlier tests in this class can fill the per-launch cap; fatal still appends.
        LaunchLog.fatal("live viewer line");
        assertTrue(LaunchLog.forViewer(0).contains("live viewer line"));
    }
}
