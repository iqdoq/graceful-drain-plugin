package com.iqdoq.jenkins.plugins.gracefuldrain;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.model.PageDecorator;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Announces a request in force on every page, for every user, like the quiet-down banner: Jenkins
 * shows that one only from the phase {@code quiet} on, seconds before the stop, with the reason
 * {@code Graceful drain <uuid>}, which the helper reads through the API and which therefore stays.
 *
 * <p>{@code header.jelly} puts the text into a {@code meta} element; {@code banner.js} shows it in
 * place of that reason, or as a banner of its own during a drain.
 */
@Extension
@Restricted(NoExternalUse.class)
public final class DrainBanner extends PageDecorator {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm z", Locale.ROOT);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.ROOT);

    /** The banner text in the language of the request, or {@code null} without a request in force. */
    @CheckForNull
    public String getMessage() {
        GracefulDrain.Announcement a = GracefulDrain.announcement();
        if (a == null) return null;
        GracefulDrain.Pause pause = GracefulDrain.pause();
        if (pause != null && a.phase().equals("drain"))
            return Jenkins.get().hasPermission(Jenkins.MANAGE)
                    ? Messages.Banner_paused(formatDeadline(pause.until()), pause.displayName())
                    : Messages.Banner_pausedPublic(formatDeadline(pause.until()));
        Long deadline = a.deadline();
        return switch (a.phase()) {
            case "drain" ->
                deadline == null
                        ? Messages.Banner_drainWithoutDeadline()
                        : Messages.Banner_drain(formatDeadline(deadline));
            case "hold" -> a.afterRestart() ? Messages.Banner_hold() : Messages.Banner_restarting();
            default -> Messages.Banner_restarting();
        };
    }

    public String getActionId() {
        GracefulDrain.Announcement a = GracefulDrain.announcement();
        if (GracefulDrain.controller() == null
                || a == null
                || !a.phase().equals("drain")
                || !Jenkins.get().hasPermission(Jenkins.MANAGE)) return null;
        return a.reason().substring(GracefulDrain.REASON_PREFIX.length());
    }

    public String getDelayLabel() {
        GracefulDrain.Announcement a = GracefulDrain.announcement();
        GracefulDrain.Pause pause = GracefulDrain.pause();
        Long deadline = a == null ? null : a.deadline();
        return pause != null && deadline != null && pause.until() >= deadline ? "" : Messages.Banner_delay();
    }

    public String getResumeLabel() {
        return GracefulDrain.pause() == null ? "" : Messages.Banner_resume();
    }

    /** The quiet-down reason the banner replaces on the page. */
    @CheckForNull
    public String getReason() {
        GracefulDrain.Announcement a = GracefulDrain.announcement();
        return a == null ? null : a.reason();
    }

    /**
     * Formats a deadline in the controller's time zone, named, with the date if it is not today there.
     * The time zone a user chose is not accessible to plugins.
     */
    static String formatDeadline(long epochSeconds) {
        ZoneId zone = ZoneId.systemDefault();
        ZonedDateTime time = Instant.ofEpochSecond(epochSeconds).atZone(zone);
        return (time.toLocalDate().equals(LocalDate.now(zone)) ? TIME : DATE_TIME).format(time);
    }
}
