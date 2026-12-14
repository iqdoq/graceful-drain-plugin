package com.iqdoq.jenkins.plugins.gracefuldrain;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Queue;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import jenkins.util.Timer;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Follows a maintenance request written by a host-side helper and acknowledges each phase.
 *
 * <p>The request file holds one line {@code <phase> <uuid> <expiry-epoch-seconds> [<deadline-epoch-seconds>]};
 * the optional deadline is when running builds have to be finished, shown in a {@code drain}:
 *
 * <ul>
 *   <li>{@code drain} blocks new top-level builds (see {@link DrainDispatcher}) without quiet-down, so
 *       running pipelines keep going; acknowledged by {@code <stateDir>/<uuid>-drain}.
 *   <li>{@code quiet} additionally enters quiet-down once the helper has seen that nothing runs; the
 *       quiet-down reason {@code Graceful drain <uuid>} is the acknowledgement.
 *   <li>{@code snapshot} saves the queue right before the controller stops; acknowledged by {@code
 *       <stateDir>/<uuid>-snapshot} (queue item ids) and {@code <uuid>-snapshot.xml} (queue.xml).
 *   <li>{@code hold} keeps the queue blocked after the restart until the helper removes the request;
 *       it never expires.
 * </ul>
 *
 * <p>A request whose expiry has passed, or a missing request file, releases everything. A quiet-down
 * someone else set beforehand takes precedence: the request is then ignored until its uuid changes.
 */
@Restricted(NoExternalUse.class)
public final class GracefulDrain {
    static final String REQUEST_PROPERTY = GracefulDrain.class.getName() + ".requestFile";
    static final String STATE_PROPERTY = GracefulDrain.class.getName() + ".stateDir";
    static final String REASON_PREFIX = "Graceful drain ";

    private static final Pattern FORMAT =
            Pattern.compile("(drain|quiet|snapshot|hold) ([a-f0-9-]{36}) ([0-9]{1,12})(?: ([0-9]{1,12})( pause)?)?");
    private static final Pattern ACKNOWLEDGEMENT =
            Pattern.compile("[a-f0-9-]{36}-(drain|snapshot|hold|pause)(\\.xml)?|\\.(ids|queue|pause)-.*\\.tmp");
    private static final int MAX_QUEUE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = 128;
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");
    private static final Logger LOGGER = Logger.getLogger(GracefulDrain.class.getName());

    private static final AtomicBoolean BLOCKING = new AtomicBoolean();

    /**
     * What the banner and the queue show; {@code null} while no request of this plugin is in force.
     * {@code afterRestart}: this controller saw the request first as {@code hold}, so it is the new one;
     * the helper writes {@code hold} already before it stops the old controller.
     */
    record Announcement(
            @NonNull String phase,
            @NonNull String reason,
            @CheckForNull Long deadline,
            boolean afterRestart) {}

    private static volatile Announcement announcement;

    private final Path request;
    private final Path stateDir;
    private String lastId;
    private String firstPhase;
    private String ownReason;
    private String published;
    private boolean foreignQuiet;
    private String lastInvalid;

    GracefulDrain(@NonNull Path request, @NonNull Path stateDir) {
        this.request = request;
        this.stateDir = stateDir;
    }

    static boolean isBlocking() {
        return BLOCKING.get();
    }

    private static void startBlocking(@NonNull Announcement current) {
        BLOCKING.set(true);
        announcement = current;
    }

    private static void stopBlocking() {
        BLOCKING.set(false);
        announcement = null;
    }

    @CheckForNull
    static Announcement announcement() {
        return announcement;
    }

    // Before job configuration, queue restore and job triggers, so that a held queue never starts.
    @Initializer(after = InitMilestone.PLUGINS_STARTED, before = InitMilestone.SYSTEM_CONFIG_LOADED, fatal = true)
    public static void initialize() throws IOException, InterruptedException {
        String requestFile = SystemProperties.getString(REQUEST_PROPERTY);
        if (requestFile == null || requestFile.isBlank()) {
            LOGGER.fine("No request file configured; graceful drain is inactive");
            return;
        }
        Path request = Path.of(requestFile).toAbsolutePath();
        Path parent = request.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new IOException("Directory of the graceful drain request file is missing: " + request);
        }
        String state = SystemProperties.getString(STATE_PROPERTY);
        Path stateDir = state == null || state.isBlank()
                ? Jenkins.get().getRootDir().toPath().resolve("graceful-drain")
                : Path.of(state).toAbsolutePath();
        GracefulDrain drain = new GracefulDrain(request, stateDir);
        drain.prepareStateDir();
        // Acknowledgements of an earlier controller run are stale: they must never stand for this one.
        drain.removeAcknowledgements();
        drain.synchronize();
        Timer.get()
                .scheduleWithFixedDelay(
                        () -> {
                            try {
                                drain.synchronize();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } catch (IOException | RuntimeException e) {
                                LOGGER.log(Level.WARNING, "Could not process the graceful drain request", e);
                            }
                        },
                        2,
                        2,
                        TimeUnit.SECONDS);
    }

    /** Creates the state directory, or tightens an existing one, so that only the controller can use it. */
    void prepareStateDir() throws IOException {
        boolean posix = stateDir.getFileSystem().supportedFileAttributeViews().contains("posix");
        try {
            if (posix) {
                Files.createDirectory(stateDir, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
            } else {
                Files.createDirectory(stateDir);
            }
        } catch (FileAlreadyExistsException exists) {
            if (!Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Graceful drain state directory is not a plain directory: " + stateDir);
            }
        }
        if (posix) {
            Files.getFileAttributeView(stateDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    .setPermissions(OWNER_ONLY);
        }
    }

    /** Deletes every acknowledgement and leftover temporary file in the state directory. */
    void removeAcknowledgements() throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(stateDir)) {
            for (Path file : files) {
                Path name = file.getFileName();
                if (name != null && ACKNOWLEDGEMENT.matcher(name.toString()).matches()) Files.deleteIfExists(file);
            }
        }
        published = null;
    }

    @CheckForNull
    private String readRequest() throws IOException {
        if (!Files.exists(request, LinkOption.NOFOLLOW_LINKS)) return null;
        // No symbolic links: the helper replaces a plain file atomically.
        if (!Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Graceful drain request is not a regular file");
        try (InputStream input = Files.newInputStream(request)) {
            byte[] data = input.readNBytes(MAX_REQUEST_BYTES + 1);
            if (data.length > MAX_REQUEST_BYTES) throw new IOException("Graceful drain request too large");
            return new String(data, StandardCharsets.US_ASCII).trim();
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    record Pause(long until, String displayName) {}

    private static final AtomicReference<GracefulDrain> CONTROLLER = new AtomicReference<>();
    private volatile Pause pause;
    private String pausableRequest;

    static GracefulDrain controller() {
        return CONTROLLER.get();
    }

    static Pause pause() {
        GracefulDrain current = CONTROLLER.get();
        return current == null ? null : current.pause;
    }

    synchronized boolean changePause(String id, boolean resume, String user) throws IOException {
        return changePause(id, resume, user, Instant.now().getEpochSecond());
    }

    synchronized boolean changePause(String id, boolean resume, String user, long now) throws IOException {
        if (CONTROLLER.get() != this
                || lastId == null
                || !lastId.equals(id)
                || pausableRequest == null
                || !pausableRequest.equals(readRequest())
                || Jenkins.get().isQuietingDown()) return false;
        Matcher requestFields = FORMAT.matcher(pausableRequest);
        if (!requestFields.matches()) return false;
        long limit = Math.min(Long.parseLong(requestFields.group(3)), Long.parseLong(requestFields.group(4)));
        if (resume) {
            if (pause == null) return false;
            endPause();
        } else {
            long until = Math.min(limit, Math.max(now, pause == null ? 0 : pause.until()) + 3600);
            if (until <= now || (pause != null && until <= pause.until())) return false;
            // Resolve once, without creating an account. Keep the stable ID in the audit log.
            User profile = User.getById(user, false);
            String displayName = profile == null ? user : profile.getFullName();
            Path tmp = Files.createTempFile(stateDir, ".pause-", ".tmp");
            try {
                Files.writeString(tmp, id + " " + until + "\n");
                Files.deleteIfExists(stateDir.resolve(id + "-drain"));
                published = null;
                // The helper publishes quiet before its final acknowledgement check.
                // Recheck after invalidation so these transitions cannot both succeed.
                if (!pausableRequest.equals(readRequest())) return false;
                Files.move(
                        tmp,
                        stateDir.resolve(id + "-pause"),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
            pause = new Pause(until, displayName);
            BLOCKING.set(false);
            Jenkins.get().getQueue().scheduleMaintenance();
        }
        LOGGER.log(Level.INFO, "Drain {0}: {1} by {2}", new Object[] {
            id, resume ? "resumed" : "paused until " + pause.until(), user
        });
        return true;
    }

    private void endPause() throws IOException {
        BLOCKING.set(true);
        Files.deleteIfExists(stateDir.resolve(lastId + "-pause"));
        pause = null;
    }

    synchronized void synchronize() throws IOException, InterruptedException {
        synchronize(Instant.now().getEpochSecond());
    }

    synchronized void synchronize(long now) throws IOException, InterruptedException {
        // An unreadable or malformed replacement must never extend an existing pause.
        if (pause != null && now >= pause.until()) endPause();
        String value;
        try {
            value = readRequest();
        } catch (IOException e) {
            rejectOnce(String.valueOf(e.getMessage()), e);
            return;
        }
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            Jenkins j = Jenkins.get();
            String phase;
            synchronized (j) {
                if (value == null) {
                    release(j);
                    lastId = null;
                    return;
                }
                Matcher m = FORMAT.matcher(value);
                // Fail closed: an unreadable request changes nothing.
                if (!m.matches()) {
                    rejectOnce("format " + value, new IOException("Invalid graceful drain request"));
                    return;
                }
                lastInvalid = null;
                phase = m.group(1);
                String id = m.group(2);
                if (!phase.equals("hold") && Long.parseLong(m.group(3)) <= now) {
                    release(j);
                    return;
                }
                boolean enabled = phase.equals("drain") && m.group(5) != null;
                if (pause != null) {
                    if (enabled && value.equals(pausableRequest) && pause.until() > now) return;
                    endPause();
                }
                CONTROLLER.set(null);
                pausableRequest = null;
                if (!id.equals(lastId)) {
                    lastId = id;
                    firstPhase = phase;
                    // A manual quiet-down takes precedence: neither block nor take it over.
                    foreignQuiet =
                            j.isQuietingDown() && (ownReason == null || !ownReason.equals(j.getQuietDownReason()));
                }
                if (foreignQuiet) return;
                String deadline = m.group(4);
                startBlocking(new Announcement(
                        phase,
                        REASON_PREFIX + id,
                        deadline == null ? null : Long.valueOf(deadline),
                        firstPhase.equals("hold")));
                if (enabled && Long.parseLong(deadline) > now) {
                    pausableRequest = value;
                    CONTROLLER.set(this);
                }
                // Quiet-down only once the helper has seen that nothing runs any more.
                if (!phase.equals("drain")) {
                    if (ownReason == null && !j.isQuietingDown()) {
                        ownReason = REASON_PREFIX + id;
                        j.doQuietDown(false, 0, ownReason, false);
                    }
                    if (ownReason == null || !ownReason.equals(j.getQuietDownReason())) return;
                }
            }
            String key = lastId + "-" + phase;
            // After a restart, acknowledge only once the queue has been loaded.
            if (phase.equals("quiet") || key.equals(published) || j.getInitLevel() != InitMilestone.COMPLETED) return;
            publish(j, phase, key);
            published = key;
        }
    }

    /** Fails closed: keeps the current state and reports the same rejected request only once. */
    private void rejectOnce(String key, IOException e) throws IOException {
        if (key.equals(lastInvalid)) return;
        lastInvalid = key;
        throw e;
    }

    private void publish(Jenkins j, String phase, String key) throws IOException {
        Path output = stateDir.resolve(key);
        try {
            Queue.withLock((Callable<Void>) () -> {
                if (phase.equals("snapshot")) {
                    j.getQueue().save();
                    Path xml = Files.createTempFile(stateDir, ".queue-", ".tmp");
                    try {
                        try (InputStream input = Files.newInputStream(
                                        j.getRootDir().toPath().resolve("queue.xml"));
                                OutputStream out = Files.newOutputStream(xml)) {
                            byte[] data = input.readNBytes(MAX_QUEUE_BYTES + 1);
                            if (data.length > MAX_QUEUE_BYTES) throw new IOException("Queue file too large");
                            out.write(data);
                        }
                        Files.move(
                                xml,
                                stateDir.resolve(key + ".xml"),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(xml);
                    }
                }
                StringBuilder ids = new StringBuilder();
                for (Queue.Item item : j.getQueue().getItems())
                    ids.append(item.getId()).append('\n');
                Path tmp = Files.createTempFile(stateDir, ".ids-", ".tmp");
                try {
                    Files.writeString(tmp, ids.toString());
                    Files.move(tmp, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                return null;
            });
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private void release(Jenkins j) {
        CONTROLLER.set(null);
        pausableRequest = null;
        pause = null;
        stopBlocking();
        foreignQuiet = false;
        if (ownReason != null && ownReason.equals(j.getQuietDownReason())) j.doCancelQuietDown();
        ownReason = null;
        try {
            removeAcknowledgements();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not remove the graceful drain acknowledgements", e);
        }
    }
}
