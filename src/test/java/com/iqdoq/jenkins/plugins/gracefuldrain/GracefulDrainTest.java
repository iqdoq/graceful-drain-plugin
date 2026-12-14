package com.iqdoq.jenkins.plugins.gracefuldrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.model.Cause;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Queue;
import hudson.model.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.UUID;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GracefulDrainTest {
    @TempDir
    Path tmp;

    private JenkinsRule j;
    private Path request;
    private Path state;
    private GracefulDrain drain;
    private final String id = UUID.randomUUID().toString();

    @BeforeEach
    void setUp(JenkinsRule rule) throws IOException {
        j = rule;
        j.jenkins.setNumExecutors(2);
        request = tmp.resolve("request");
        state = tmp.resolve("state");
        drain = new GracefulDrain(request, state);
        drain.prepareStateDir();
    }

    @AfterEach
    void tearDown() throws Exception {
        Files.deleteIfExists(request);
        drain.synchronize();
    }

    private void requestPhase(String phase, long expiry) throws Exception {
        Files.writeString(request, phase + " " + id + " " + expiry + "\n");
        drain.synchronize();
    }

    private void requestPhase(String phase) throws Exception {
        requestPhase(phase, Instant.now().getEpochSecond() + 3600);
    }

    private static String slashes(Path file) {
        return file.toString().replace('\\', '/');
    }

    private static void awaitFile(Path file) throws InterruptedException {
        for (int i = 0; i < 600 && !Files.exists(file); i++) Thread.sleep(100);
        assertTrue(Files.exists(file), "missing " + file);
    }

    @Test
    void drainLetsPipelineFinishAndBlocksNewBuilds() throws Exception {
        Path started = tmp.resolve("started");
        Path proceed = tmp.resolve("continue");
        FreeStyleProject downstream = j.createFreeStyleProject("downstream");
        FreeStyleProject other = j.createFreeStyleProject("other");
        WorkflowJob pipeline = j.createProject(WorkflowJob.class, "pipeline");
        // Pipeline steps instead of sh, so that the test also runs on Windows.
        pipeline.setDefinition(new CpsFlowDefinition(
                "node { writeFile file: '" + slashes(started) + "', text: ''\n"
                        + "waitUntil(initialRecurrencePeriod: 500, quiet: true) { fileExists '" + slashes(proceed)
                        + "' } }\n"
                        + "sleep 3\n"
                        + "node { echo 'second node' }\n"
                        + "build job: 'downstream', wait: true\n",
                true));
        WorkflowRun run = pipeline.scheduleBuild2(0).waitForStart();
        awaitFile(started);

        requestPhase("drain");
        assertTrue(Files.exists(state.resolve(id + "-drain")), "drain acknowledged");
        assertFalse(j.jenkins.isQuietingDown(), "drain must not enter quiet-down");

        assertNotNull(other.scheduleBuild2(0));
        Files.createFile(proceed);
        j.assertBuildStatusSuccess(j.waitForCompletion(run));
        j.assertLogContains("second node", run);
        FreeStyleBuild down = downstream.getBuildByNumber(1);
        assertNotNull(down, "downstream build of a running pipeline runs");
        assertEquals(Result.SUCCESS, down.getResult());

        j.jenkins.getQueue().maintain();
        assertNull(other.getLastBuild());
        Queue.Item item = j.jenkins.getQueue().getItem(other);
        assertNotNull(item);
        assertSame(DrainDispatcher.BLOCKED, item.getCauseOfBlockage());

        requestPhase("quiet");
        assertEquals(GracefulDrain.REASON_PREFIX + id, j.jenkins.getQuietDownReason());
        assertFalse(Files.exists(state.resolve(id + "-quiet")), "quiet is acknowledged through the API only");

        requestPhase("snapshot");
        String ids = Files.readString(state.resolve(id + "-snapshot"));
        assertEquals(item.getId() + "\n", ids);
        assertTrue(Files.readString(state.resolve(id + "-snapshot.xml")).contains("other"));

        Files.delete(request);
        drain.synchronize();
        assertFalse(j.jenkins.isQuietingDown());
        assertFalse(Files.exists(state.resolve(id + "-drain")));
        assertFalse(Files.exists(state.resolve(id + "-snapshot")));
        j.waitUntilNoActivity();
        j.assertBuildStatusSuccess(other.getBuildByNumber(1));
    }

    @Test
    void downstreamOfFinishedUpstreamIsBlocked() throws Exception {
        FreeStyleProject upstream = j.createFreeStyleProject("upstream");
        FreeStyleProject downstream = j.createFreeStyleProject("downstream");
        FreeStyleBuild finished = j.buildAndAssertSuccess(upstream);

        requestPhase("drain");
        downstream.scheduleBuild2(0, new Cause.UpstreamCause(finished));
        j.jenkins.getQueue().maintain();
        assertNull(downstream.getLastBuild());
        assertSame(
                DrainDispatcher.BLOCKED,
                j.jenkins.getQueue().getItem(downstream).getCauseOfBlockage());
    }

    @Test
    void expiredRequestReleases() throws Exception {
        requestPhase("drain");
        assertTrue(GracefulDrain.isBlocking());
        assertTrue(Files.exists(state.resolve(id + "-drain")));

        requestPhase("drain", Instant.now().getEpochSecond() - 1);
        assertFalse(GracefulDrain.isBlocking());
        assertFalse(Files.exists(state.resolve(id + "-drain")));
    }

    @Test
    void holdNeverExpires() throws Exception {
        requestPhase("hold", 1);
        assertTrue(GracefulDrain.isBlocking());
        assertEquals(GracefulDrain.REASON_PREFIX + id, j.jenkins.getQuietDownReason());
        assertTrue(Files.exists(state.resolve(id + "-hold")));
    }

    @Test
    void stateDirIsTightenedAndMustBeADirectory() throws Exception {
        assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "POSIX file system");
        Path loose = tmp.resolve("loose");
        Files.createDirectory(
                loose, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));
        new GracefulDrain(request, loose).prepareStateDir();
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(loose)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(state)));

        Path link = tmp.resolve("link");
        Files.createSymbolicLink(link, loose);
        assertThrows(IOException.class, () -> new GracefulDrain(request, link).prepareStateDir());
    }

    @Test
    void removeAcknowledgementsKeepsForeignFiles() throws Exception {
        String old = UUID.randomUUID().toString();
        for (String name : new String[] {
            old + "-drain",
            old + "-snapshot",
            old + "-snapshot.xml",
            old + "-hold",
            ".ids-1.tmp",
            ".queue-2.tmp",
            "notes"
        }) {
            Files.writeString(state.resolve(name), "x");
        }
        drain.removeAcknowledgements();
        try (var files = Files.list(state)) {
            assertEquals(
                    java.util.List.of("notes"),
                    files.map(f -> f.getFileName().toString()).toList());
        }
    }

    @Test
    void oversizedOrIrregularRequestFailsClosed() throws Exception {
        requestPhase("drain");
        Files.writeString(
                request, "drain " + id + " " + (Instant.now().getEpochSecond() + 3600) + " ".repeat(200) + "x\n");
        assertThrows(IOException.class, drain::synchronize);
        drain.synchronize();
        Files.delete(request);
        Files.createDirectory(request);
        assertThrows(IOException.class, drain::synchronize);
        drain.synchronize();
        assertTrue(GracefulDrain.isBlocking());
        Files.delete(request);
    }

    @Test
    void subTaskOfFinishedRunIsBlocked() throws Exception {
        FreeStyleBuild finished = j.buildAndAssertSuccess(j.createFreeStyleProject("finished"));
        requestPhase("drain");
        Queue.Task subTask = new FinishedOwnerTask(finished);
        Queue.Item item = new Queue.WaitingItem(java.util.Calendar.getInstance(), subTask, java.util.List.of());
        assertSame(DrainDispatcher.BLOCKED, new DrainDispatcher().canRun(item));
    }

    @Test
    void manualQuietDownTakesPrecedence() throws Exception {
        j.jenkins.doQuietDown(false, 0, "manual", false);
        requestPhase("quiet");
        assertFalse(GracefulDrain.isBlocking());
        assertEquals("manual", j.jenkins.getQuietDownReason());
        assertFalse(Files.exists(state.resolve(id + "-drain")));

        Files.delete(request);
        drain.synchronize();
        assertTrue(j.jenkins.isQuietingDown());
        assertEquals("manual", j.jenkins.getQuietDownReason());
        j.jenkins.doCancelQuietDown();
    }

    @Test
    void invalidDeadlineFailsClosed() throws Exception {
        long expiry = Instant.now().getEpochSecond() + 3600;
        requestPhase("drain");
        for (String rest : new String[] {" abc", " 1234567890123", " 1 2", "  1", " -1"}) {
            Files.writeString(request, "drain " + id + " " + expiry + rest + "\n");
            assertThrows(IOException.class, drain::synchronize, rest);
            assertTrue(GracefulDrain.isBlocking(), rest);
        }
    }

    @Test
    void invalidRequestFailsClosed() throws Exception {
        requestPhase("drain");
        Files.writeString(request, "drain not-a-uuid 1\n");
        assertThrows(IOException.class, drain::synchronize);
        // The same rejected request is reported once, not on every poll, and still changes nothing.
        drain.synchronize();
        assertTrue(GracefulDrain.isBlocking());
    }

    /** A sub-task, like a {@code node} block, whose owner run has already finished. */
    private record FinishedOwnerTask(FreeStyleBuild owner) implements Queue.Task {
        @Override
        public Queue.Task getOwnerTask() {
            return owner.getParent();
        }

        @Override
        public Queue.Executable getOwnerExecutable() {
            return owner;
        }

        @Override
        public Queue.Executable createExecutable() {
            return null;
        }

        @Override
        public String getName() {
            return "sub-task";
        }

        @Override
        public String getFullDisplayName() {
            return "sub-task";
        }

        @Override
        public String getDisplayName() {
            return "sub-task";
        }

        @Override
        public String getUrl() {
            return "sub-task/";
        }
    }
}
