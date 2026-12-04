package de.invesdwin.context.integration.network.request;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.concurrent.NotThreadSafe;

import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.Test;

import de.invesdwin.context.test.ATest;
import de.invesdwin.util.time.date.FDate;
import de.invesdwin.util.assertions.Assertions;

/**
 * The corrupted-entry recovery of the shared download cache. Planted here rather than watched on a service, per the
 * fleet rule that a failure state is a fixture and not an experiment: the case is real and it is measured - the vendor
 * moved a download behind a redirect, the 214-byte redirect page was cached as the artifact, and the feed box went on
 * answering 'Not 8 columns, actually 1' for hours AFTER the endpoint had been fixed in code, because the interval had
 * not turned and nothing was allowed to drop the entry.
 */
@NotThreadSafe
public class DailyDownloadCacheCorruptedEntryTest extends ATest {

    private static final String HTML_BODY = "<head><title>Document Moved</title></head>";
    private static final String ARTIFACT_BODY = "SYMBOL\tDESCRIPTION\tEXCHANGE\nXG\tDAX\tEUREX\n";

    @Test
    public void testAFailingPassGetsExactlyOneRetry() throws Exception {
        final String name = newEntryName("retry");
        DailyDownloadCache.delete(name);
        final AtomicInteger attempts = new AtomicInteger();
        new DailyDownloadCache().runWithFreshDownloadOnFailure(name, () -> {
            attempts.incrementAndGet();
            if (attempts.get() == 1) {
                throw new IllegalStateException("Not 8 columns, actually 1: " + HTML_BODY);
            }
        });
        Assertions.assertThat(attempts.get()).as("one retry, never a loop").isEqualTo(2);
    }

    @Test
    public void testTheRetryIsBoundedWhenTheVendorStaysBroken() throws Exception {
        final String name = newEntryName("bounded");
        DailyDownloadCache.delete(name);
        final AtomicInteger attempts = new AtomicInteger();
        try {
            new DailyDownloadCache().runWithFreshDownloadOnFailure(name, () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("still not the artifact");
            });
            Assertions.fail("the second failure must propagate, not be swallowed by another retry");
        } catch (final Throwable e) {
            Assertions.assertThat(String.valueOf(e.getMessage())).contains("still not the artifact");
        }
        Assertions.assertThat(attempts.get()).as("the pass runs twice at most").isEqualTo(2);
    }

    /**
     * The production answer here is an opentest4j AssertionError, not an Exception - 'Not 8 columns, actually 1' comes
     * out of Assertions.checkTrue inside the CSV line mapper. A recovery that catches only Exception would leave the
     * poisoned entry in place, which is precisely what the first version of this cell caught me doing.
     */
    @Test
    public void testAContentAssertionErrorAlsoTriggersTheRetry() throws Exception {
        final String name = newEntryName("error");
        DailyDownloadCache.delete(name);
        final AtomicInteger attempts = new AtomicInteger();
        new DailyDownloadCache().runWithFreshDownloadOnFailure(name, () -> {
            if (attempts.incrementAndGet() == 1) {
                throw new AssertionError("[Not 8 columns, actually 1: " + HTML_BODY + "]");
            }
        });
        Assertions.assertThat(attempts.get()).as("an Error is healed like an Exception").isEqualTo(2);
    }

    @Test
    public void testThePoisonedEntryIsReplacedNotReplayed() throws Exception {
        final String name = newEntryName("poison");
        DailyDownloadCache.delete(name);
        final DailyDownloadCache cache = new DailyDownloadCache();
        final AtomicInteger attempts = new AtomicInteger();
        cache.runWithFreshDownloadOnFailure(name, () -> {
            final int attempt = attempts.incrementAndGet();
            cache.downloadStream(name, out -> {
                try {
                    if (attempt == 1) {
                        //the vendor's redirect page, accepted as if it were the artifact
                        IOUtils.write(HTML_BODY, out, StandardCharsets.UTF_8);
                    } else {
                        IOUtils.write(ARTIFACT_BODY, out, StandardCharsets.UTF_8);
                    }
                } catch (final Exception e) {
                    throw new RuntimeException(e);
                }
            }, FDate.now());
            try (InputStream in = cache.downloadStream(name, out -> {
                //never reached on the second call: the entry exists
            }, FDate.now())) {
                final String content = IOUtils.toString(in, StandardCharsets.UTF_8);
                Assertions.checkTrue(content.startsWith("SYMBOL"),
                        "attempt %s read [%s]", attempt, content.substring(0, Integer.min(40, content.length())));
            }
        });
        Assertions.assertThat(attempts.get()).as("the first pass poisoned the entry, the second read the artifact")
                .isEqualTo(2);
        //and what survives on disk is the artifact, not the page - the box needed exactly this to recover
        try (InputStream in = new DailyDownloadCache().downloadStream(name, out -> {
            Assertions.fail("the healed entry must be served from the cache, not re-requested");
        }, FDate.now())) {
            final String stored = IOUtils.toString(in, StandardCharsets.UTF_8);
            Assertions.assertThat(stored).isEqualTo(ARTIFACT_BODY);
        }
    }

    @Test
    public void testAHealthyEntryIsNotReRequested() throws Exception {
        final String name = newEntryName("healthy");
        DailyDownloadCache.delete(name);
        final DailyDownloadCache cache = new DailyDownloadCache();
        final AtomicBoolean downloaded = new AtomicBoolean();
        cache.runWithFreshDownloadOnFailure(name, () -> {
            cache.downloadStream(name, out -> {
                downloaded.set(true);
                try {
                    IOUtils.write(ARTIFACT_BODY, out, StandardCharsets.UTF_8);
                } catch (final Exception e) {
                    throw new RuntimeException(e);
                }
            }, FDate.now());
        });
        Assertions.assertThat(downloaded.get()).as("the first pass has to download").isTrue();
        final AtomicBoolean downloadedAgain = new AtomicBoolean();
        cache.runWithFreshDownloadOnFailure(name, () -> {
            cache.downloadStream(name, out -> downloadedAgain.set(true), FDate.now());
        });
        Assertions.assertThat(downloadedAgain.get()).as("a fresh entry inside its interval is read, not re-fetched")
                .isFalse();
    }

    private String newEntryName(final String tag) {
        return getClass().getSimpleName() + "_" + tag + ".lz4";
    }

}
