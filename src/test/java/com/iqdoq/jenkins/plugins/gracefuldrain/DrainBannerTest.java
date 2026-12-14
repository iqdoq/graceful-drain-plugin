package com.iqdoq.jenkins.plugins.gracefuldrain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.Functions;
import hudson.model.FreeStyleProject;
import hudson.model.Queue;
import hudson.model.User;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.localizer.LocaleProvider;

@WithJenkins
class DrainBannerTest {
    @TempDir
    Path tmp;

    private JenkinsRule j;
    private Path request;
    private GracefulDrain drain;
    private final String id = UUID.randomUUID().toString();
    private final long expiry = Instant.now().getEpochSecond() + 3600;

    @BeforeEach
    void setUp(JenkinsRule rule) throws IOException {
        j = rule;
        // As in a real controller (WebAppMain): texts in the language of the request.
        LocaleProvider.setProvider(new LocaleProvider() {
            @Override
            public Locale get() {
                return Functions.getCurrentLocale();
            }
        });
        request = tmp.resolve("request");
        drain = new GracefulDrain(request, tmp.resolve("state"));
        drain.prepareStateDir();
    }

    @AfterEach
    void tearDown() throws Exception {
        LocaleProvider.setProvider(LocaleProvider.DEFAULT);
        Files.deleteIfExists(request);
        drain.synchronize();
    }

    private void write(String line) throws Exception {
        Files.writeString(request, line + "\n");
        drain.synchronize();
    }

    /** The banner text on the start page, or {@code null} without a banner. */
    private String banner(String language) throws Exception {
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            WebRequest get = new WebRequest(j.getURL());
            get.setAdditionalHeader("Accept-Language", language);
            HtmlPage page = wc.getPage(get);
            DomElement element = page.getElementById("shutdown-msg");
            return element == null ? null : element.getTextContent().trim();
        }
    }

    private String banner() throws Exception {
        return banner("en");
    }

    @Test
    void drainShowsTheDeadline() throws Exception {
        long deadline = Instant.now().getEpochSecond() + 1800;
        write("drain " + id + " " + expiry + " " + deadline);
        assertTrue(GracefulDrain.isBlocking(), "a request with a deadline is accepted");
        String time = DrainBanner.formatDeadline(deadline);
        assertEquals(
                "A controller restart is pending: new builds wait in the queue, running builds may finish until " + time
                        + ". Then Jenkins prepares for shutdown and restarts within a few minutes.",
                banner());
        assertTrue(banner("de").contains("laufende Builds dürfen bis " + time + " fertig werden"), banner("de"));

        FreeStyleProject waiting = j.createFreeStyleProject("waiting");
        assertNotNull(waiting.scheduleBuild2(0));
        j.jenkins.getQueue().maintain();
        Queue.Item item = j.jenkins.getQueue().getItem(waiting);
        assertNotNull(item);
        assertEquals(
                "Waiting for a controller restart: running builds may finish until " + time
                        + ", new builds start afterwards",
                item.getCauseOfBlockage().getShortDescription());
    }

    @Test
    void deadlineHasTheDateOnlyIfNotToday() {
        long now = Instant.now().getEpochSecond();
        assertTrue(DrainBanner.formatDeadline(now).matches("[0-2][0-9]:[0-5][0-9] \\S+"));
        assertTrue(DrainBanner.formatDeadline(now + 2 * 86400)
                .matches("[0-9]{4}-[0-1][0-9]-[0-3][0-9] [0-2][0-9]:[0-5][0-9] \\S+"));
    }

    @Test
    void drainWithoutDeadline() throws Exception {
        write("drain " + id + " " + expiry);
        assertTrue(banner().contains("running builds may finish first"), banner());
        assertEquals(
                "Waiting for a controller restart: new builds start afterwards",
                DrainDispatcher.BLOCKED.getShortDescription());
    }

    @Test
    void quietAndSnapshotReplaceTheReasonOnThePage() throws Exception {
        write("drain " + id + " " + expiry + " " + expiry);
        write("quiet " + id + " " + expiry + " " + expiry);
        assertEquals(GracefulDrain.REASON_PREFIX + id, j.jenkins.getQuietDownReason(), "the API keeps the reason");
        assertEquals("Jenkins is restarting now.", banner());
        assertEquals("Jenkins wird jetzt neu gestartet.", banner("de"));
        write("snapshot " + id + " " + expiry);
        assertEquals("Jenkins is restarting now.", banner());
        // The helper writes hold before it stops this controller: the restart is still ahead.
        write("hold " + id + " 0");
        assertEquals("Jenkins is restarting now.", banner());
    }

    @Test
    void holdSeenFirstMeansTheRestartIsDone() throws Exception {
        write("hold " + id + " 0");
        assertEquals("The restart is complete; new builds start once the queue has been checked.", banner());

        Files.delete(request);
        drain.synchronize();
        assertNull(banner(), "no banner once released");
        assertNull(new DrainBanner().getMessage());
    }

    @Test
    void manualQuietDownKeepsItsOwnBanner() throws Exception {
        j.jenkins.doQuietDown(false, 0, "maintenance by hand", false);
        write("drain " + id + " " + expiry + " " + expiry);
        assertFalse(GracefulDrain.isBlocking());
        assertEquals("maintenance by hand", banner());
        j.jenkins.doCancelQuietDown();
    }

    @Test
    void pauseIsBoundedAndReissuesDrain() throws Exception {
        long now = Instant.now().getEpochSecond();
        long limit = now + 6000;
        write("drain " + id + " " + (limit + 600) + " " + limit + " pause");
        Path ack = tmp.resolve("state").resolve(id + "-drain");
        assertTrue(Files.exists(ack));
        assertEquals(id, new DrainBanner().getActionId());
        assertFalse(drain.changePause("another", false, "operator", now));
        assertTrue(drain.changePause(id, false, "operator", now));
        assertFalse(Files.exists(ack));
        assertEquals(now + 3600, GracefulDrain.pause().until());
        assertTrue(banner("de").contains("operator"));
        assertTrue(banner("de").contains("Wieder aufnehmen"));
        j.buildAndAssertSuccess(j.createFreeStyleProject("urgent"));
        assertTrue(drain.changePause(id, false, "operator", now + 1));
        assertEquals(limit, GracefulDrain.pause().until());
        assertFalse(drain.changePause(id, false, "operator", now + 2));
        drain.synchronize(limit);
        assertTrue(GracefulDrain.isBlocking());
        assertTrue(Files.exists(ack));
        assertNull(GracefulDrain.pause());
        assertNull(new DrainBanner().getActionId());
    }

    @Test
    void resumeAndStalePost() throws Exception {
        write("drain " + id + " " + expiry + " " + expiry + " pause");
        assertTrue(drain.changePause(id, false, "operator"));
        assertTrue(drain.changePause(id, true, "operator"));
        assertTrue(GracefulDrain.isBlocking());
        FreeStyleProject waiting = j.createFreeStyleProject("deferred");
        assertNotNull(waiting.scheduleBuild2(0));
        j.jenkins.getQueue().maintain();
        assertNotNull(j.jenkins.getQueue().getItem(waiting));
        Files.writeString(request, "hold " + id + " 0");
        assertFalse(drain.changePause(id, false, "operator"));
        drain.synchronize();
        assertNull(new DrainBanner().getActionId());
        assertTrue(GracefulDrain.isBlocking());
    }

    @Test
    void requiresManageAndCrumb() throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .toEveryone()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("operator"));
        write("drain " + id + " " + expiry + " " + expiry + " pause");
        var url = URI.create(j.getURL() + "graceful-drain/change?id=" + id + "&operation=delay")
                .toURL();
        try (JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            assertFalse(banner("de").contains("verschieben"));
            assertEquals(
                    403,
                    wc.loadWebResponse(wc.addCrumb(new WebRequest(url, HttpMethod.POST)))
                            .getStatusCode());
            wc.login("operator");
            User operator = User.getById("operator", true);
            assertNotNull(operator);
            operator.setFullName("Test Operator & Team");
            assertEquals(405, wc.loadWebResponse(new WebRequest(url)).getStatusCode());
            assertEquals(
                    403,
                    wc.loadWebResponse(new WebRequest(url, HttpMethod.POST)).getStatusCode());
            assertTrue(GracefulDrain.isBlocking());
            assertEquals(
                    204,
                    wc.loadWebResponse(wc.addCrumb(new WebRequest(url, HttpMethod.POST)))
                            .getStatusCode());
            HtmlPage page = wc.getPage(j.getURL());
            String message = page.getElementById("shutdown-msg").getTextContent();
            assertTrue(message.contains("Test Operator & Team"), message);
            assertFalse(message.contains("operator"), message);
            assertFalse(banner("de").contains("Test Operator & Team"));
            assertFalse(banner("de").contains("operator"));
            assertTrue(banner("de").contains("pausiert bis"));
            assertFalse(GracefulDrain.isBlocking());
        }
    }

    @Test
    void malformedRequestDoesNotExtendPause() throws Exception {
        write("drain " + id + " " + expiry + " " + expiry + " pause");
        assertTrue(drain.changePause(id, false, "operator"));
        Files.writeString(request, "invalid");
        assertThrows(IOException.class, () -> drain.synchronize(expiry));
        assertNull(GracefulDrain.pause());
        assertTrue(GracefulDrain.isBlocking());
    }
}
