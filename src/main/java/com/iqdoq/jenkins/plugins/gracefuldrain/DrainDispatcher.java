package com.iqdoq.jenkins.plugins.gracefuldrain;

import hudson.Extension;
import hudson.model.Cause;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import hudson.security.ACL;
import hudson.security.ACLContext;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Blocks new builds while a drain is active, without quiet-down: in quiet-down workflow-cps pauses
 * every running pipeline, which then never finishes before the restart.
 *
 * <p>Still allowed is what running builds need to finish: sub-tasks of a running build ({@code node}
 * blocks, matrix configurations) and builds whose direct upstream build is still running. Every run
 * that started during the drain has passed this check itself, so chains of downstream builds work.
 */
@Extension
@Restricted(NoExternalUse.class)
public final class DrainDispatcher extends QueueTaskDispatcher {
    static final CauseOfBlockage BLOCKED = new CauseOfBlockage() {
        @Override
        public String getShortDescription() {
            GracefulDrain.Announcement a = GracefulDrain.announcement();
            Long deadline = a == null || !a.phase().equals("drain") ? null : a.deadline();
            return deadline == null
                    ? Messages.Queue_blocked()
                    : Messages.Queue_blockedUntil(DrainBanner.formatDeadline(deadline));
        }
    };

    @Override
    public CauseOfBlockage canRun(Queue.Item item) {
        if (!GracefulDrain.isBlocking()) return null;
        // Resolve runs regardless of who scheduled the item; only the decision leaves this block.
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            if (item.task.getOwnerTask() != item.task) {
                // A sub-task of a finished run has nothing left to finish. Matrix configurations report
                // no owner run and are allowed, otherwise their parent build could never complete.
                Queue.Executable owner = item.task.getOwnerExecutable();
                return owner instanceof Run<?, ?> run && !run.isBuilding() ? BLOCKED : null;
            }
            for (Cause cause : item.getCauses()) {
                if (cause instanceof Cause.UpstreamCause upstream) {
                    Run<?, ?> run = upstream.getUpstreamRun();
                    if (run != null && run.isBuilding()) return null;
                }
            }
        }
        return BLOCKED;
    }
}
