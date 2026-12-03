package de.invesdwin.context.integration.network.request;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

import javax.annotation.concurrent.NotThreadSafe;

import de.invesdwin.context.ContextProperties;
import de.invesdwin.context.integration.compression.lz4.LZ4Streams;
import de.invesdwin.context.log.Log;
import de.invesdwin.util.error.Throwables;
import de.invesdwin.util.lang.Files;
import de.invesdwin.util.streams.pool.APooledOutputStream;
import de.invesdwin.util.time.date.FDate;
import de.invesdwin.util.time.duration.Duration;

@NotThreadSafe
public class DailyDownloadCache {

    private static final File FOLDER = new File(ContextProperties.getHomeDataDirectory(),
            DailyDownloadCache.class.getSimpleName());
    private static final Log LOG = new Log(DailyDownloadCache.class);
    private final DailyDownloadInterval updateInterval;

    public DailyDownloadCache() {
        this.updateInterval = DailyDownloadInterval.DAILY;
    }

    public DailyDownloadCache(final DailyDownloadInterval updateInterval) {
        this.updateInterval = updateInterval;
    }

    public String downloadString(final String name, final Callable<String> request) throws Exception {
        return downloadString(name, request, FDate.now());
    }

    public String downloadString(final String name, final Callable<String> request, final FDate now) throws Exception {
        try {
            final File file = newFile(name);
            if (shouldUpdate(file, now)) {
                final String content = request.call();
                writeAtomic(file, content);
                return content;
            } else {
                return Files.readFileToString(file, Charset.defaultCharset());
            }
        } catch (final IOException e) {
            throw new RuntimeException(e);
        }
    }

    public InputStream downloadStream(final String name, final Consumer<OutputStream> request) throws Exception {
        return downloadStream(name, request, FDate.now());
    }

    public InputStream downloadStream(final String name, final Consumer<OutputStream> request, final FDate now)
            throws Exception {
        try {
            final File file = newFile(name);
            if (shouldUpdate(file, now)) {
                Files.forceMkdirParent(file);
                final File tmpFile = newStagingFile(file);
                try (APooledOutputStream fos = LZ4Streams.newLargeHighLZ4OutputStream(new FileOutputStream(tmpFile))) {
                    request.accept(fos.asNonClosing());
                }
                Files.moveAtomic(tmpFile.toPath(), file.toPath());
            }
            return LZ4Streams.newDefaultLZ4InputStream(new FileInputStream(file));
        } catch (final IOException e) {
            throw new RuntimeException(e);
        }
    }

    public boolean shouldUpdate(final String name, final FDate now) {
        return shouldUpdate(newFile(name), now);
    }

    private boolean shouldUpdate(final File file, final FDate now) {
        if (!file.exists()) {
            return true;
        }
        return !ContextProperties.IS_TEST_ENVIRONMENT && shouldUpdate(FDate.valueOf(file.lastModified()), now);
    }

    /**
     * The staging sibling of a cache entry. Its name is deliberately not unique per attempt: a crash leaves one file
     * that the next update of the same entry overwrites, and this folder has no sweep of its own.
     */
    private static File newStagingFile(final File file) {
        return new File(file.getAbsolutePath() + ".tmp");
    }

    private static void writeAtomic(final File file, final String content) throws IOException {
        //commons-io's writeStringToFile used to create the parent directory itself; the staging write does not
        Files.forceMkdirParent(file);
        final File staging = newStagingFile(file);
        Files.writeStringToFile(staging, content, Charset.defaultCharset());
        Files.moveAtomic(staging.toPath(), file.toPath());
    }

    public static File newFile(final String name) {
        return new File(FOLDER, Files.normalizePath(name));
    }

    public static void delete(final String name) {
        final File file = newFile(name);
        Files.deleteQuietly(file);
    }

    /**
     * Runs a download-and-index pass, and if it fails: drops the cache entry and gives the pass exactly one more
     * chance, this time against a fresh request.
     * <p>
     * The case that needs it is a vendor that moves an artifact: the redirect body is cached as if it were the
     * artifact, and the update interval then replays that body to every later run. Measured 2026-12-03 on the feed
     * box - the symbols list answered a 214-byte HTML page, the page was written into
     * {@code DailyDownloadCache/DtniqMarketSymbolsRequest.lz4}, and the service kept refusing every request with
     * 'Not 8 columns, actually 1' even after the endpoint was fixed in code, because the monthly interval was not up
     * and the poisoned entry was all it ever read. It took removing the cache file by hand to restore service.
     * <p>
     * The cost is bounded by design and stated here rather than left to the reader: at most one extra request per
     * failing pass, never a loop - the second failure propagates exactly as it does today. A pass that fails after
     * having accepted records is retried too, which for these helpers means re-indexing a table from scratch; that is
     * what the callers' existing failure handling already does (they drop the entry and the table), so the retry adds
     * the request, not a new state machine.
     */
    public void runWithFreshDownloadOnFailure(final String name, final IDownloadPass pass) {
        try {
            pass.run();
        } catch (final Throwable first) {
            //Throwable and not Exception, because the failure this exists to heal is a content assertion: the CSV
            //readers here throw an opentest4j AssertionError ('Not 8 columns …'), so a catch of Exception alone
            //leaves the poisoned entry exactly where it was - the first run of the new cell caught me doing that
            LOG.warn("Cached download [%s] failed (%s) - dropping the entry and retrying"
                    + " the pass once against a fresh request", name, first);
            delete(name);
            try {
                pass.run();
            } catch (final Throwable second) {
                throw Throwables.propagate(second);
            }
        }
    }

    /**
     * A download-and-index pass; throws when the cached bytes did not produce what the consumer asked for.
     */
    @FunctionalInterface
    public interface IDownloadPass {
        void run() throws Exception;
    }

    public boolean shouldUpdate(final FDate lastRequestTime, final FDate now) {
        if (lastRequestTime.isAfterOrEqualToNotNullSafe(now)) {
            return false;
        }
        return new Duration(lastRequestTime, now).isGreaterThan(updateInterval.getDuration())
                || !updateInterval.isSameInterval(lastRequestTime, now);
    }
}
