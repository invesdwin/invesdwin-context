package de.invesdwin.context.beans.init.platform.util;

import java.io.File;
import java.io.IOException;

import javax.annotation.concurrent.NotThreadSafe;

import org.junit.jupiter.api.Test;

import de.invesdwin.context.system.Processes;
import de.invesdwin.instrument.DynamicInstrumentationProperties;
import de.invesdwin.util.assertions.Assertions;
import de.invesdwin.util.concurrent.lock.file.FileChannelLock;
import de.invesdwin.util.lang.Files;
import de.invesdwin.util.time.date.FTimeUnit;
import de.invesdwin.util.time.date.millis.FDateMillis;
import de.invesdwin.util.time.duration.Duration;

@NotThreadSafe
public class TempDirectoryLockConfigurererTest {

    private static final Duration OLD_ENOUGH = new Duration(2, FTimeUnit.HOURS);
    private static final String DEAD_PID = "999999999";

    @Test
    public void aStrayFileIsObsolete() throws IOException {
        final File root = newRoot("file");
        try {
            final File file = new File(root, "stray.tmp");
            Assertions.assertThat(file.createNewFile()).isTrue();
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), file))
                    .as("a stray file in the user temp directory is deleted")
                    .isTrue();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void theCurrentProcessTempDirectoryIsNotObsolete() throws IOException {
        final File root = newRoot("current");
        try {
            final File current = new File(root, "current-temp");
            Files.forceMkdir(current);
            Assertions.assertThat(TempDirectoryLockConfigurerer.isObsoleteTempDirectory(current, current))
                    .as("the process's own temp directory is never deleted")
                    .isFalse();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aRunningSiblingsDirectoryWithoutLockIsNotObsoleteEvenWhenOld() throws IOException {
        final File root = newRoot("running");
        try {
            final String pid = DynamicInstrumentationProperties.getProcessId();
            final File sibling = newDirectory(root,
                    pid + "@" + DynamicInstrumentationProperties.getProcessName() + "_1");
            makeOld(sibling);
            Assertions.assertThat(new File(sibling, TempDirectoryLockConfigurerer.TEMP_DIRECTORY_LOCK_FILE_NAME))
                    .doesNotExist();
            Assertions.assertThat(Processes.isProcessIdRunning(pid))
                    .as("the fixture names this JVM's own live pid")
                    .isTrue();
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), sibling))
                    .as("a live sibling may be starting or holding its lock, so its directory survives")
                    .isFalse();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aDeadSiblingsDirectoryWithoutLockIsObsoleteOncePastTheGrace() throws IOException {
        final File root = newRoot("dead");
        try {
            final File stale = newDirectory(root,
                    DEAD_PID + "@" + DynamicInstrumentationProperties.getProcessName());
            makeOld(stale);
            Assertions.assertThat(Processes.isProcessIdRunning(DEAD_PID))
                    .as("the fixture pid does not name a running process")
                    .isFalse();
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), stale))
                    .as("a dead sibling without a lock is the incomplete delete on shutdown")
                    .isTrue();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aFreshDirectoryWithoutLockIsNotObsolete() throws IOException {
        final File root = newRoot("fresh");
        try {
            final File sibling = newDirectory(root,
                    DEAD_PID + "@" + DynamicInstrumentationProperties.getProcessName());
            Assertions.assertThat(new File(sibling, TempDirectoryLockConfigurerer.TEMP_DIRECTORY_LOCK_FILE_NAME))
                    .doesNotExist();
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), sibling))
                    .as("the create-before-lock window is covered by the startup grace")
                    .isFalse();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aFreshDirectoryWhoseLockFileIsStillFreeIsNotObsolete() throws IOException {
        final File root = newRoot("fresh-lock");
        try {
            final File sibling = newDirectory(root,
                    DEAD_PID + "@" + DynamicInstrumentationProperties.getProcessName());
            Assertions.assertThat(new File(sibling, TempDirectoryLockConfigurerer.TEMP_DIRECTORY_LOCK_FILE_NAME)
                    .createNewFile()).isTrue();
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), sibling))
                    .as("a lock file created before its owner acquires the OS lock does not make a fresh directory stale")
                    .isFalse();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aStaleDirectoryWhoseLockFileIsFreeIsObsolete() throws IOException {
        final File root = newRoot("stale-lock");
        try {
            final File stale = newDirectory(root,
                    DEAD_PID + "@" + DynamicInstrumentationProperties.getProcessName());
            Assertions.assertThat(new File(stale, TempDirectoryLockConfigurerer.TEMP_DIRECTORY_LOCK_FILE_NAME)
                    .createNewFile()).isTrue();
            makeOld(stale);
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), stale))
                    .as("an old directory whose lock nobody holds is deleted")
                    .isTrue();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aStaleDirectoryWhoseLockIsHeldIsNotObsolete() throws IOException {
        final File root = newRoot("held-lock");
        try {
            final File sibling = newDirectory(root, "424242@elsewhere.invalid");
            final FileChannelLock lock = new FileChannelLock(
                    new File(sibling, TempDirectoryLockConfigurerer.TEMP_DIRECTORY_LOCK_FILE_NAME));
            Assertions.assertThat(lock.tryLock()).isTrue();
            try {
                makeOld(sibling);
                Assertions.assertThat(TempDirectoryLockConfigurerer
                        .isObsoleteTempDirectory(new File(root, "current-temp"), sibling))
                        .as("a held lock keeps the sibling even when its directory is old")
                        .isFalse();
            } finally {
                lock.unlock();
            }
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aHostnameThatOnlySharesAPrefixIsNotTakenForThisHost() throws IOException {
        final File root = newRoot("host-prefix");
        try {
            final String otherHost = DynamicInstrumentationProperties.getProcessName() + "-other";
            final File other = newDirectory(root,
                    DynamicInstrumentationProperties.getProcessId() + "@" + otherHost);
            makeOld(other);
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), other))
                    .as("only the exact host name plus a retry suffix identifies a process on this host")
                    .isTrue();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    @Test
    public void aMalformedDirectoryNameFallsBackToTheLockAndGrace() throws IOException {
        final File root = newRoot("malformed");
        try {
            final File malformed = newDirectory(root, "not-a-process-directory");
            makeOld(malformed);
            Assertions.assertThat(TempDirectoryLockConfigurerer
                    .isObsoleteTempDirectory(new File(root, "current-temp"), malformed))
                    .as("a name without a numeric pid@host is judged by lock and grace alone")
                    .isTrue();
        } finally {
            Files.deleteQuietly(root);
        }
    }

    private File newRoot(final String name) throws IOException {
        final File root = new File(Files.getTempDirectory(),
                TempDirectoryLockConfigurererTest.class.getSimpleName() + "-" + name);
        Files.deleteQuietly(root);
        Files.forceMkdir(root);
        return root;
    }

    private File newDirectory(final File root, final String name) throws IOException {
        final File directory = new File(root, name);
        Files.forceMkdir(directory);
        return directory;
    }

    private void makeOld(final File directory) {
        final long oldMillis = FDateMillis.nowMillis() - OLD_ENOUGH.intValue(FTimeUnit.MILLISECONDS);
        Assertions.assertThat(directory.setLastModified(oldMillis))
                .as("fixture modification time set on " + directory)
                .isTrue();
    }

}
