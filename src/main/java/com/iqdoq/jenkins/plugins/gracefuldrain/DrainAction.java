package com.iqdoq.jenkins.plugins.gracefuldrain;

import hudson.Extension;
import hudson.model.RootAction;
import java.io.IOException;
import jenkins.model.Jenkins;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

@Extension
@Restricted(NoExternalUse.class)
public final class DrainAction implements RootAction {
    @Override
    public String getIconFileName() {
        return null;
    }

    @Override
    public String getDisplayName() {
        return null;
    }

    @Override
    public String getUrlName() {
        return "graceful-drain";
    }

    @RequirePOST
    public HttpResponse doChange(@QueryParameter String id, @QueryParameter String operation) throws IOException {
        Jenkins.get().checkPermission(Jenkins.MANAGE);
        GracefulDrain drain = GracefulDrain.controller();
        if (drain == null
                || !("resume".equals(operation) || "delay".equals(operation))
                || !drain.changePause(
                        id,
                        "resume".equals(operation),
                        Jenkins.getAuthentication2().getName())) return HttpResponses.status(409);
        return HttpResponses.status(204);
    }
}
