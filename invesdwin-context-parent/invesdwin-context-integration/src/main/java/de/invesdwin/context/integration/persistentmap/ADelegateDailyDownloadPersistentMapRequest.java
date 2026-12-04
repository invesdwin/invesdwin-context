package de.invesdwin.context.integration.persistentmap;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

import javax.annotation.concurrent.NotThreadSafe;

import org.apache.commons.io.IOUtils;

import de.invesdwin.context.integration.network.request.DailyDownloadCache;
import de.invesdwin.context.log.Log;
import de.invesdwin.context.log.error.Err;
import de.invesdwin.util.collections.iterable.ICloseableIterator;
import de.invesdwin.util.concurrent.Threads;
import de.invesdwin.util.concurrent.loop.LoopInterruptedCheck;
import de.invesdwin.util.concurrent.reference.IReference;
import de.invesdwin.util.error.Throwables;
import de.invesdwin.util.lang.string.ProcessedEventsRateString;
import de.invesdwin.util.time.Instant;
import de.invesdwin.util.time.date.FDate;
import de.invesdwin.util.time.duration.Duration;

@NotThreadSafe
public abstract class ADelegateDailyDownloadPersistentMapRequest<K, V> implements IReference<Map<K, V>> {

    private final Log log = new Log(this);

    private final DailyDownloadCache dailyDownloadCache = newDailyDownloadCache();
    private APersistentMap<K, V> map;

    @Override
    public Map<K, V> get() {
        maybeUpdate();
        return map;
    }

    protected void maybeUpdate() {
        if (shouldUpdate()) {
            synchronized (this) {
                try {
                    if (shouldUpdate()) {
                        //one retry against a fresh request when the cached bytes turn out not to be the artifact -
                        //see DailyDownloadCache.runWithFreshDownloadOnFailure for the poisoned-entry case
                        dailyDownloadCache.runWithFreshDownloadOnFailure(getDownloadFileName(), this::indexDownload);
                    }
                } catch (final Throwable t) {
                    deleteDownloadedFile();
                    map.deleteTable();
                    throw Throwables.propagate(t);
                }
            }
        }
    }

    /**
     * One full pass of the downloaded content into the map. Kept as it was inline before the retry was added, so the
     * retry runs the same pass rather than a second version of it.
     */
    private void indexDownload() throws InterruptedException {
        beforeUpdate();
        final ICloseableIterator<V> reader = getIterator();
        final Instant start = new Instant();
        log.info("Starting indexing [%s] ...", getDownloadFileName());
        final LoopInterruptedCheck loopCheck = new LoopInterruptedCheck(Duration.ONE_SECOND);
        try {
            int count = 0;
            while (true) {
                final V value = reader.next();
                final K key = extractKey(value);
                map.put(key, value);
                count++;
                if (loopCheck.check()) {
                    printProgress("Indexing [" + getDownloadFileName() + "]", start, count);
                }
            }
        } catch (final NoSuchElementException e) {
            //end reached
        }
        afterUpdate();
        log.info("Finished indexing [%s] after: %s", getDownloadFileName(), start);
    }

    protected void deleteDownloadedFile() {
        DailyDownloadCache.delete(getDownloadFileName());
    }

    protected void printProgress(final String action, final Instant start, final int count) {
        final Duration duration = start.toDuration();
        log.info("%s: %s %s during %s", action, count, new ProcessedEventsRateString(count, duration), duration);
    }

    protected boolean shouldUpdate() {
        if (Threads.isInterrupted()) {
            return false;
        }
        try {
            if (map == null) {
                synchronized (this) {
                    if (map == null) {
                        if (isReadOnlySupported()) {
                            try {
                                map = newPersistentMap(false);
                                if (map.isEmpty()) {
                                    return true;
                                }
                            } finally {
                                map.close();
                                map = newPersistentMap(true);
                            }
                        } else {
                            map = newPersistentMap(false);
                        }
                    }
                }
            }
            return map.isEmpty() || dailyDownloadCache.shouldUpdate(getDownloadFileName(), getNow());
        } catch (final Throwable t) {
            Err.process(new RuntimeException("Forcing update due to exception", t));
            return true;
        }
    }

    protected boolean isReadOnlySupported() {
        return false;
    }

    protected void beforeUpdate() {
        if (isReadOnlySupported()) {
            if (!map.isEmpty()) {
                map.deleteTable();
            } else {
                map.close();
            }
            map = newPersistentMap(false);
        } else {
            map.deleteTable();
        }
    }

    protected void afterUpdate() {
        if (isReadOnlySupported()) {
            //prevent checksum errors
            map.close();
            map = newPersistentMap(true);
        }
    }

    protected abstract K extractKey(V value);

    protected abstract ICloseableIterator<V> newReader(InputStream content);

    protected abstract APersistentMap<K, V> newPersistentMap(boolean readOnly);

    protected FDate getNow() {
        return FDate.now();
    }

    protected DailyDownloadCache newDailyDownloadCache() {
        return new DailyDownloadCache();
    }

    protected String getDownloadFileName() {
        return getDownloadName() + ".lz4";
    }

    protected File getDownloadFile() {
        return DailyDownloadCache.newFile(getDownloadFileName());
    }

    protected abstract String getDownloadName();

    protected abstract InputStream download() throws Exception;

    public ICloseableIterator<V> getIterator() {
        try {
            final Instant start = new Instant();
            log.info("Starting download [%s] ...", getDownloadFileName());
            final InputStream content = dailyDownloadCache.downloadStream(getDownloadFileName(),
                    new Consumer<OutputStream>() {
                        @Override
                        public void accept(final OutputStream t) {
                            try (InputStream in = download()) {
                                IOUtils.copy(in, t);
                            } catch (final Exception e) {
                                throw new RuntimeException(e);
                            }
                        }
                    }, getNow());
            final ICloseableIterator<V> reader = newReader(content);
            log.info("Finished download [%s] after: %s", getDownloadFileName(), start);
            return reader;
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

}
