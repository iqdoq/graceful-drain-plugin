package com.iqdoq.jenkins.plugins.gracefuldrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleProject;
import hudson.model.Queue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** The main use case: a queue blocked before the stop stays blocked after the start until released. */
class HoldAcrossRestartTest {
    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @TempDir
    Path tmp;

    private final String id = UUID.randomUUID().toString();

    @BeforeEach
    void configure() {
        System.setProperty(
                GracefulDrain.REQUEST_PROPERTY, tmp.resolve("request").toString());
        System.setProperty(GracefulDrain.STATE_PROPERTY, tmp.resolve("state").toString());
    }

    @AfterEach
    void unconfigure() {
        System.clearProperty(GracefulDrain.REQUEST_PROPERTY);
        System.clearProperty(GracefulDrain.STATE_PROPERTY);
    }

    private static void await(Path file, boolean present) throws InterruptedException {
        for (int i = 0; i < 300 && Files.exists(file) != present; i++) Thread.sleep(100);
        assertEquals(present, Files.exists(file), file.toString());
    }

    @Test
    void holdKeepsQueueAcrossRestart() throws Throwable {
        Path request = tmp.resolve("request");
        Path state = tmp.resolve("state");
        long expiry = Instant.now().getEpochSecond() + 3600;
        String[] itemId = new String[1];
        sessions.then(j -> {
            FreeStyleProject waiting = j.createFreeStyleProject("waiting");
            Files.writeString(request, "drain " + id + " " + expiry + "\n");
            await(state.resolve(id + "-drain"), true);
            assertNotNull(waiting.scheduleBuild2(0));
            j.jenkins.getQueue().maintain();
            Queue.Item item = j.jenkins.getQueue().getItem(waiting);
            assertNotNull(item);
            itemId[0] = Long.toString(item.getId());
            Files.writeString(request, "hold " + id + " 0\n");
            await(state.resolve(id + "-hold"), true);
            assertTrue(j.jenkins.isQuietingDown());
            assertNull(waiting.getLastBuild());
            assertEquals(Messages.Banner_restarting(), new DrainBanner().getMessage());
            // Marks the acknowledgement of this run; the next run must delete and rewrite it.
            Files.writeString(state.resolve(id + "-hold"), "stale\n");
        });
        sessions.then(j -> {
            // The acknowledgement of the first run was removed at startup and is only written again
            // once the queue has been loaded.
            await(state.resolve(id + "-hold"), true);
            assertEquals(itemId[0] + "\n", Files.readString(state.resolve(id + "-hold")));
            FreeStyleProject waiting = j.jenkins.getItemByFullName("waiting", FreeStyleProject.class);
            Thread.sleep(3000);
            assertNull(waiting.getLastBuild());
            assertNotNull(j.jenkins.getQueue().getItem(waiting));
            assertEquals(Messages.Banner_hold(), new DrainBanner().getMessage());

            Files.delete(request);
            await(state.resolve(id + "-hold"), false);
            assertFalse(j.jenkins.isQuietingDown());
            j.waitUntilNoActivity();
            j.assertBuildStatusSuccess(waiting.getBuildByNumber(1));
        });
    }
}
