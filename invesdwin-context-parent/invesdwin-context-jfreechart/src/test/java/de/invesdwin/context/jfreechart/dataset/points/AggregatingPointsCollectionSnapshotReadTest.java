package de.invesdwin.context.jfreechart.dataset.points;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.concurrent.NotThreadSafe;

import org.junit.jupiter.api.Test;

import de.invesdwin.util.assertions.Assertions;
import de.invesdwin.util.time.date.FDate;

/**
 * Pins the snapshot-read contract of the two aggregating chart collections: a consumer may iterate (or take
 * {@code asArray}) while another consumer of the same instance keeps adding points, which is what a live run does
 * when the chart recorder builds a series on its executor thread while the strategy thread feeds points and the
 * aggregator removes merged squares from the same list.
 * <p>
 * Before the snapshot read, an open iterator observed that structural change. The house
 * {@code ArrayListCloseableIterable} used to walk the ArrayList backing array through Unsafe with the size read once
 * at iterator creation and no fail-fast, so a removal left a null in the vacated tail slot and the reader received the
 * NullPointerException measured ten times per live IB demo run on 2026-12-04; its indexed ListCloseableIterator now
 * fails loudly on a shrunk captured range instead of handing back a stale slot, which is why this collection still
 * takes the snapshot rather than relying on live-list iteration.
 */
@NotThreadSafe
public class AggregatingPointsCollectionSnapshotReadTest {

    /** 2026-12-04 12:00 UTC as millis - FDate(long) keeps the cell free of a calendar the ruleset rejects. */
    private static final long BASE_MILLIS = 1764849600000L;

    @Test
    public void testOpenIteratorSurvivesTheAggregatorRemovingSquaresBehindIt() {
        //maxSize 16 → squaresMaxSize 4, so merging (and thus removal from the squares list) starts after a handful
        //of adds; the iterator below is deliberately still open while that happens
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<Point>(16);
        for (int i = 0; i < 8; i++) {
            collection.add(new Point(i, i));
        }
        final Iterator<Point> iterator = collection.iterator();
        Assertions.assertThat(iterator.hasNext()).isTrue();
        for (int i = 8; i < 60; i++) {
            collection.add(new Point(i, i));
        }
        int seen = 0;
        while (iterator.hasNext()) {
            final Point point = iterator.next();
            Assertions.assertThat(point).as("iterator slot " + seen + " handed back null").isNotNull();
            seen++;
        }
        Assertions.assertThat(seen % 4).as("a square always contributes all four corners").isZero();
        Assertions.assertThat(seen).isGreaterThan(0);
    }

    @Test
    public void testAsArrayAgreesWithTheIteratorInContentAndOrder() {
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<Point>(64);
        for (int i = 0; i < 40; i++) {
            collection.add(new Point(i, i % 7));
        }
        final List<Point> viaIterator = new ArrayList<Point>();
        for (final Point point : collection) {
            viaIterator.add(point);
        }
        final Point[] viaArray = collection.asArray(new Point[0]);
        Assertions.assertThat(viaArray).hasSize(viaIterator.size());
        for (int i = 0; i < viaIterator.size(); i++) {
            Assertions.assertThat(viaArray[i]).as("element " + i).isSameAs(viaIterator.get(i));
        }
        Assertions.assertThat(viaArray.length % 4).isZero();
    }

    @Test
    public void testReaderNeverSeesAHoleWhileAnotherThreadFeeds() throws Exception {
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<Point>(400);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread feeder = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 20000; i++) {
                        collection.add(new Point(i, i % 101));
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        }, "snapshot-read-feeder");
        feeder.start();
        int reads = 0;
        while (feeder.isAlive() && reads < 200) {
            try {
                int viaIterator = 0;
                final Iterator<Point> iterator = collection.iterator();
                while (iterator.hasNext()) {
                    if (iterator.next() == null) {
                        throw new IllegalStateException("iterator handed back a null point at slot " + viaIterator);
                    }
                    viaIterator++;
                }
                Assertions.assertThat(viaIterator % 4).as("partial square in a read").isZero();
                //a second read may legitimately see a later snapshot than the first, so only the invariants of one
                //read are asserted here - never an equality across two snapshots
                final Point[] array = collection.asArray(new Point[0]);
                Assertions.assertThat(array.length % 4).as("partial square in asArray").isZero();
                for (final Point point : array) {
                    Assertions.assertThat(point).isNotNull();
                }
                reads++;
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
                break;
            }
        }
        feeder.join(30000);
        Assertions.assertThat(failure.get()).as("failure observed while feeding concurrently").isNull();
        Assertions.assertThat(reads).as("the reader must have actually read during the feed").isGreaterThan(0);
    }

    /**
     * The sibling aggregator has the same shape - its own point list, merged away while a chart consumer iterates -
     * so the same guarantee is pinned for it.
     */
    @Test
    public void testOhlcSiblingReadSurvivesAggregationToo() {
        final IOhlcPointFactory<Ohlc> factory = new IOhlcPointFactory<Ohlc>() {
            @Override
            public Ohlc newCopy(final IOhlcPoint values) {
                return new Ohlc(values.getTime(), values.getOpen(), values.getHigh(), values.getLow(),
                        values.getClose(), values.getVolume());
            }
        };
        final AggregatingOhlcPointsCollection<Ohlc> collection = new AggregatingOhlcPointsCollection<Ohlc>(factory, 4);
        for (int i = 0; i < 4; i++) {
            collection.add(newOhlc(i, i));
        }
        final Iterator<Ohlc> iterator = collection.iterator();
        Assertions.assertThat(iterator.hasNext()).isTrue();
        for (int i = 4; i < 60; i++) {
            collection.add(newOhlc(i, i % 5));
        }
        int seen = 0;
        while (iterator.hasNext()) {
            Assertions.assertThat(iterator.next()).as("ohlc iterator slot " + seen).isNotNull();
            seen++;
        }
        Assertions.assertThat(seen).isGreaterThan(0);
    }

    private static Ohlc newOhlc(final int minute, final double price) {
        return new Ohlc(new FDate(BASE_MILLIS + minute * 60000L), price, price + 1, price - 1, price, 10);
    }

    @NotThreadSafe
    private static final class Point implements IPoint {
        private final double x;
        private final double y;

        private Point(final double x, final double y) {
            this.x = x;
            this.y = y;
        }

        @Override
        public double getX() {
            return x;
        }

        @Override
        public double getY() {
            return y;
        }
    }

    @NotThreadSafe
    private static final class Ohlc implements IOhlcPoint {
        private final FDate time;
        private final double open;
        private final double high;
        private final double low;
        private final double close;
        private final double volume;

        private Ohlc(final FDate time, final double open, final double high, final double low, final double close,
                final double volume) {
            this.time = time;
            this.open = open;
            this.high = high;
            this.low = low;
            this.close = close;
            this.volume = volume;
        }

        @Override
        public FDate getTime() {
            return time;
        }

        @Override
        public double getOpen() {
            return open;
        }

        @Override
        public double getHigh() {
            return high;
        }

        @Override
        public double getLow() {
            return low;
        }

        @Override
        public double getClose() {
            return close;
        }

        @Override
        public double getVolume() {
            return volume;
        }
    }

}
