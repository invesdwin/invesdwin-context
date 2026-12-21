package de.invesdwin.context.beans.init.platform.util;

import java.io.File;

import javax.annotation.concurrent.Immutable;

import de.invesdwin.context.system.Processes;
import de.invesdwin.instrument.DynamicInstrumentationProperties;
import de.invesdwin.util.concurrent.Executors;
import de.invesdwin.util.concurrent.WrappedExecutorService;
import de.invesdwin.util.concurrent.lock.file.FileChannelLock;
import de.invesdwin.util.lang.Files;
import de.invesdwin.util.time.date.FTimeUnit;
import de.invesdwin.util.time.date.millis.FDateMillis;
import de.invesdwin.util.time.duration.Duration;

@Immutable
public final class TempDirectoryLockConfigurerer {

    public static final String TEMP_DIRECTORY_LOCK_FILE_NAME = "running.lock";
    private static final Duration STARTUP_GRACE = Duration.ONE_MINUTE;

    private TempDirectoryLockConfigurerer() {}

    public static void deleteObsoleteTempDirectories(final File tempDirectory) {
        final File tempDirectoryParent = tempDirectory.getParentFile();
        if (!tempDirectoryParent.getName().equals(DynamicInstrumentationProperties.USER_TEMP_DIRECTORY_NAME)) {
            //failsafe so that we don't delete the wrong directory siblings
            return;
        }
        final WrappedExecutorService deleteObsoleteTempFilesExecutor = Executors
                .newFixedThreadPool("deleteObsoleteTempFilesExecutor", 1);
        deleteObsoleteTempFilesExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final File[] children = tempDirectoryParent.listFiles();
                if (children != null) {
                    for (int i = 0; i < children.length; i++) {
                        final File child = children[i];
                        if (isObsoleteTempDirectory(tempDirectory, child)) {
                            Files.deleteNative(child);
                        }
                    }
                }
            }
        });
        deleteObsoleteTempFilesExecutor.shutdown();
    }

    static boolean isObsoleteTempDirectory(final File tempDirectory, final File child) {
        if (!child.isDirectory()) {
            //delete any files there, which should actually not be there
            return true;
        }
        if (child.getName().equals(tempDirectory.getName())) {
            //this is the current process's temp folder, don't delete that
            return false;
        }
        if (isRunningSiblingProcess(child)) {
            //a live sibling starts its directory before its running.lock exists or is held
            return false;
        }
        if (isWithinStartupGrace(child)) {
            //between mkdir and lock acquisition, or a remote process on shared temp storage here not visible to ps
            return false;
        }
        final File childLockFile = new File(child, TEMP_DIRECTORY_LOCK_FILE_NAME);
        if (!childLockFile.exists()) {
            //lock file does not exist, thus this must be an incomplete delete on shutdown
            return true;
        }
        @SuppressWarnings("resource")
        final FileChannelLock childLock = new FileChannelLock(childLockFile);
        if (childLock.tryLock()) {
            childLock.unlock();
            //process is not holding the lock anymore, thus we can delete it
            return true;
        } else {
            //process is still running, don't touch this folder
            return false;
        }
    }

    private static boolean isRunningSiblingProcess(final File child) {
        final String name = child.getName();
        final int atIndex = name.indexOf('@');
        if (atIndex <= 0) {
            return false;
        }
        final String pid = name.substring(0, atIndex);
        if (!isDigits(pid)) {
            return false;
        }
        final String hostAndRetry = name.substring(atIndex + 1);
        final String currentHost = DynamicInstrumentationProperties.getProcessName();
        if (currentHost.isEmpty() || !hostAndRetry.startsWith(currentHost)) {
            return false;
        }
        final String retrySuffix = hostAndRetry.substring(currentHost.length());
        if (!retrySuffix.isEmpty() && !retrySuffix.startsWith("_")) {
            //the host name only prefixes here; an underscore introduces the retry suffix of a colliding name
            return false;
        }
        return isLocalProcessRunning(pid);
    }

    private static boolean isLocalProcessRunning(final String pid) {
        try {
            return Processes.isProcessIdRunning(pid);
        } catch (final Exception e) {
            //no process table to ask; keeping a directory that cannot be proven dead is the fail-safe choice
            return true;
        }
    }

    private static boolean isDigits(final String pid) {
        if (pid.isEmpty()) {
            return false;
        }
        int index = 0;
        while (index < pid.length()) {
            final char digit = pid.charAt(index);
            if (digit < '0' || digit > '9') {
                return false;
            }
            index++;
        }
        return true;
    }

    private static boolean isWithinStartupGrace(final File child) {
        final long lastModified = child.lastModified();
        if (lastModified <= 0) {
            //file system reports no modification time; keep it rather than guess
            return true;
        }
        return FDateMillis.nowMillis() - lastModified <= STARTUP_GRACE.intValue(FTimeUnit.MILLISECONDS);
    }

}
