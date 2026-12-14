package com.iqdoq.jenkins.plugins.gracefuldrain;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** A configured but broken maintenance channel must keep the controller from starting at all. */
class StartupFailureTest {
    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @TempDir
    Path tmp;

    @AfterEach
    void unconfigure() {
        System.clearProperty(GracefulDrain.REQUEST_PROPERTY);
        System.clearProperty(GracefulDrain.STATE_PROPERTY);
    }

    private void configure(Path request) {
        System.setProperty(GracefulDrain.REQUEST_PROPERTY, request.toString());
        System.setProperty(GracefulDrain.STATE_PROPERTY, tmp.resolve("state").toString());
    }

    /** Starts a controller and expects the start to fail with a message from this plugin. */
    private void assertStartFails(String message) {
        boolean[] started = {false};
        Throwable failure = null;
        try {
            sessions.then(j -> started[0] = true);
        } catch (Throwable t) {
            failure = t;
        }
        assertFalse(started[0], "controller started");
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (String.valueOf(t.getMessage()).contains(message)) return;
        }
        fail("start failed for another reason", failure);
    }

    @Test
    void missingRequestDirectoryStopsStartup() {
        configure(tmp.resolve("missing").resolve("request"));
        assertStartFails("Directory of the graceful drain request file is missing");
        assertFalse(Files.exists(tmp.resolve("state")));
    }

    @Test
    void invalidRequestStopsStartup() throws Exception {
        Path request = tmp.resolve("request");
        Files.writeString(request, "hold not-a-uuid 0\n");
        configure(request);
        assertStartFails("Invalid graceful drain request");
    }

    @Test
    void invalidDeadlineStopsStartup() throws Exception {
        Path request = tmp.resolve("request");
        Files.writeString(request, "hold 00000000-0000-4000-8000-000000000000 0 soon\n");
        configure(request);
        assertStartFails("Invalid graceful drain request");
    }

    @Test
    void oversizedRequestStopsStartup() throws Exception {
        Path request = tmp.resolve("request");
        Files.writeString(request, "hold " + "0".repeat(200) + "\n");
        configure(request);
        assertStartFails("Graceful drain request too large");
    }

    @Test
    void irregularRequestStopsStartup() throws Exception {
        Path request = tmp.resolve("request");
        Files.createDirectory(request);
        configure(request);
        assertStartFails("Graceful drain request is not a regular file");
    }

    @Test
    void stateDirectoryThatIsAFileStopsStartup() throws Exception {
        Files.writeString(tmp.resolve("state"), "x");
        configure(tmp.resolve("request"));
        assertStartFails("Graceful drain state directory is not a plain directory");
        assertTrue(Files.isRegularFile(tmp.resolve("state")));
    }
}
