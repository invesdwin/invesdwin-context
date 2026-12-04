package de.invesdwin.context.jfreechart.dataset.points;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.concurrent.NotThreadSafe;

import org.junit.jupiter.api.Test;

import de.invesdwin.util.assertions.Assertions;

/**
 * Pins the snapshot-read contract of {@link AggregatingPointsCollection}: a consumer may iterate (or take
 * {@code asArray}) while another consumer of the same instance keeps adding points, which is what a live run does
 * when the chart recorder builds a series on its executor thread while the strategy thread feeds points and the
 * aggregator removes merged squares from the same list.
 * <p>
 * Before the snapshot read, the open iterator observed the structural change: single-threaded it is an
 * {@code ConcurrentModificationException} (pinned by the first cell, which fails on the old code), and across
 * threads the unsynchronised {@code modCount} read let {@code next()} hand back null, which is the ten-per-run
 * {@code NullPointerException} measured in the live IB demo on 2026-12-04.
 */
@NotThreadSafe
public class AggregatingPointsCollectionSnapshotReadTest {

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

    @Test
    public void testOpenIteratorSurvivesTheAggregatorRemovingSquaresBehindIt() {
        //maxSize 16 → squaresMaxSize 4, so merging (and thus removal from the squares list) starts after a handful
        //of adds; the iterator below is deliberately still open while that happens
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<>(16);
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
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<>(64);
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
        final AggregatingPointsCollection<Point> collection = new AggregatingPointsCollection<>(400);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread feeder = new Thread(() -> {
            try {
                for (int i = 0; i < 20000; i++) {
                    collection.add(new Point(i, i % 101));
                }
            } catch (final Throwable t) {
                failure.compareAndSet(null, t);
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
                //a second read may legitimately see a later snapshot than the first, so only the invariants of a
                //single read are asserted here - never an equality across two snapshots
                final Point[] array = collection.asArray(new Point[0]);
                Assertions.assertThat(array.length % 4).as("partial square in asArray").isZero();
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

}
