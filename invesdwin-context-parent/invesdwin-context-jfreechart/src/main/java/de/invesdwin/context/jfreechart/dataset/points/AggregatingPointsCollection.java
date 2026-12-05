package de.invesdwin.context.jfreechart.dataset.points;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;

import javax.annotation.concurrent.GuardedBy;
import javax.annotation.concurrent.ThreadSafe;

import de.invesdwin.util.collections.Arrays;
import de.invesdwin.util.error.FastNoSuchElementException;

/**
 * A simpler, faster and as it seems more precise algorithm to reduce points in a chart than ramer douglas peucker.
 * <p>
 * Based on aggregated bars collection with the difference that squares are used to draw lines.
 * <p>
 * Reads are snapshot-isolated: a chart is built on a recorder thread while the strategy thread keeps feeding points
 * into the same collection, so {@link #iterator()} and {@link #asArray(IPoint[])} take the structure under
 * {@link #structureLock} and then walk an array without holding it. Before that, the live demo produced ten
 * {@code NullPointerException}s in twelve minutes from {@code ArrayList.iterator()} handing back a null square while
 * {@link #aggregateSquares()} was removing from the same list - an ArrayList iterator cannot yield null without a
 * concurrent structural change, so the collection was being raced, not misused.
 * <p>
 * Concurrency contract: one mutator at a time (public mutators are synchronized, so two threads mutating is safe but
 * pointless), any number of readers. A reader sees a consistent set of squares; an individual square may still be
 * merged in place while it is being read, which can yield a slightly wider high/low for that one cell - never a hole,
 * since the four corners of a square are never null once it exists.
 */
@ThreadSafe
public class AggregatingPointsCollection<E extends IPoint> extends APointsCollection<E> {

    private static final int POINTS_IN_SQUARE = 4;
    /** Square closes over the class type parameter, so it cannot be array-created or named in a static field; the
     * snapshot is a list copy, and an empty one is shared because it is never handed out for mutation. */
    private final List<Square> emptySnapshot = new ArrayList<Square>(0);
    private List<Square> squaresSnapshot = emptySnapshot;

    private final int squaresMaxSize;
    /** Mutated only under {@link #structureLock}; readers never touch it, they take {@link #squaresSnapshot}. */
    @GuardedBy("structureLock")
    private final List<Square> squares = new ArrayList<Square>();
    @GuardedBy("structureLock")
    private Square inProgressSquare;
    private final Object structureLock = new Object();
    /**
     * Bumped on every structural change; the snapshot arrays are rebuilt only when a reader finds them behind, so a
     * report build that adds 100k points pays no copying until someone actually reads the collection.
     */
    @GuardedBy("structureLock")
    private long modCount;
    @GuardedBy("structureLock")
    private long squaresSnapshotModCount = -1;

    /**
     * MaxSize will be rounded to an even number.
     */
    public AggregatingPointsCollection(final int maxSize) {
        final int internalMaxSize = maxSize / POINTS_IN_SQUARE;
        this.squaresMaxSize = internalMaxSize + internalMaxSize % 2;
    }

    @Override
    public int size() {
        synchronized (structureLock) {
            final int size = squares.size();
            if (inProgressSquare != null) {
                return (size + 1) * POINTS_IN_SQUARE;
            }
            return size * POINTS_IN_SQUARE;
        }
    }

    public int getMaxSize() {
        return squaresMaxSize * POINTS_IN_SQUARE;
    }

    @Override
    public boolean isEmpty() {
        synchronized (structureLock) {
            return squares.isEmpty() && inProgressSquare == null;
        }
    }

    @Override
    public boolean contains(final Object o) {
        throw new UnsupportedOperationException();
    }

    /**
     * The four corners of every square in the snapshot, in order, plus the in-progress square captured with it. No
     * allocation per square and no delegate iterator, so a reader cannot observe a removal that happened after the
     * snapshot was taken.
     */
    @Override
    public Iterator<E> iterator() {
        final List<Square> snapshot;
        final Square inProgress;
        synchronized (structureLock) {
            snapshot = maybeRefreshSquaresSnapshot();
            inProgress = inProgressSquare;
        }
        return new SnapshotIterator(snapshot, inProgress);
    }

    /**
     * Same snapshot as {@link #iterator()} handed out as an array - the cheap form for a consumer that walks the
     * points once to build a series, since it avoids both the iterator object and a list per square.
     */
    public E[] asArray(final E[] emptyArray) {
        final List<Square> snapshot;
        final Square inProgress;
        synchronized (structureLock) {
            snapshot = maybeRefreshSquaresSnapshot();
            inProgress = inProgressSquare;
        }
        final int squaresCount = snapshot.size() + (inProgress != null ? 1 : 0);
        final List<E> points = new ArrayList<E>(squaresCount * POINTS_IN_SQUARE);
        appendPoints(points, snapshot);
        if (inProgress != null) {
            appendPoint(points, inProgress);
        }
        return points.toArray(emptyArray);
    }

    private void appendPoints(final List<E> out, final Iterable<Square> from) {
        for (final Square square : from) {
            out.add(square.start);
            out.add(square.low);
            out.add(square.high);
            out.add(square.end);
        }
    }

    /**
     * Rebuilds the snapshot only after a structural change; the copy is a few hundred references at most, bounded by
     * the constructor's maxSize divided by {@link #POINTS_IN_SQUARE}.
     */
    @GuardedBy("structureLock")
    private List<Square> maybeRefreshSquaresSnapshot() {
        if (squaresSnapshotModCount != modCount) {
            if (squares.isEmpty()) {
                squaresSnapshot = emptySnapshot;
            } else {
                squaresSnapshot = new ArrayList<Square>(squares);
            }
            squaresSnapshotModCount = modCount;
        }
        return squaresSnapshot;
    }

    private void appendPoint(final List<E> out, final Square square) {
        out.add(square.start);
        out.add(square.low);
        out.add(square.high);
        out.add(square.end);
    }

    @Override
    public Object[] toArray() {
        synchronized (structureLock) {
            final List<IPoint> allPoints = new ArrayList<IPoint>(size());
            appendPointsUntyped(allPoints, squares);
            if (inProgressSquare != null) {
                allPoints.addAll(inProgressSquare.getPoints());
            }
            return allPoints.toArray();
        }
    }

    @Override
    public <T> T[] toArray(final T[] a) {
        synchronized (structureLock) {
            final List<IPoint> allPoints = new ArrayList<IPoint>(size());
            appendPointsUntyped(allPoints, squares);
            if (inProgressSquare != null) {
                allPoints.addAll(inProgressSquare.getPoints());
            }
            return allPoints.toArray(a);
        }
    }

    private void appendPointsUntyped(final List<IPoint> out, final Collection<Square> from) {
        for (final Square square : from) {
            out.addAll(square.getPoints());
        }
    }

    @Override
    public boolean add(final E e) {
        synchronized (structureLock) {
            aggregateInProgressSquare(e);
            if (inProgressSquare == null) {
                aggregateSquares();
            }
            modCount++;
            return true;
        }
    }

    @GuardedBy("structureLock")
    private void aggregateInProgressSquare(final E newPoint) {
        // Look at the tail of the list to find the current minimum aggregation count
        final int currentMinAggregationCount = squares.isEmpty() ? 1
                : squares.get(squares.size() - 1).getAggregationCount();

        if (inProgressSquare == null) {
            inProgressSquare = new Square(newPoint);
        } else {
            inProgressSquare.add(newPoint);
        }

        final int size = inProgressSquare.getSize();
        inProgressSquare.aggregationCount = AggregatingOhlcPointsCollection.newAggregationCount(size);
        if (inProgressSquare.aggregationCount >= currentMinAggregationCount) {
            squares.add(inProgressSquare);
            inProgressSquare = null;
        }
    }

    @GuardedBy("structureLock")
    private void aggregateSquares() {
        // Continue aggregating until the collection size is within limits
        while (squares.size() >= squaresMaxSize) {

            // Due to strictly descending order, the last element is guaranteed
            // to hold the lowest aggregation count layer.
            final int minAggregationCount = squares.get(squares.size() - 1).getAggregationCount();
            int mergeIndex = -1;

            // Scan backwards to find the LEFT-MOST pair matching the minAggregationCount.
            // We look for the first occurrence from the left, which means the last pair
            // we encounter while walking backwards.
            for (int i = squares.size() - 1; i >= 1; i--) {
                if (squares.get(i).getAggregationCount() == minAggregationCount
                        && squares.get(i - 1).getAggregationCount() == minAggregationCount) {
                    mergeIndex = i - 1; // Mark the chronologically earlier square
                }
            }

            // If a valid pair within the smallest layer was found, merge them
            if (mergeIndex != -1) {
                final Square curPoint = squares.get(mergeIndex);
                final int nextIndex = mergeIndex + 1;
                final Square nextPoint = squares.get(nextIndex);

                // Merge current into previous to preserve time order
                curPoint.add(nextPoint);
                curPoint.aggregationCount++;

                // Remove the redundant right-side square
                squares.remove(nextIndex);
            } else {
                // Guard rail: If no pairs exist in the lowest layer, we must break
                // to prevent an infinite loop (e.g., all elements have unique counts)
                break;
            }
        }
    }

    @Override
    public void clear() {
        synchronized (structureLock) {
            squares.clear();
            inProgressSquare = null;
            modCount++;
        }
    }

    /**
     * Walks a snapshot array by index and returns a square's four corners directly, so neither the squares list nor an
     * iterator over it is shared with the mutator.
     */
    private final class SnapshotIterator implements Iterator<E> {

        private final List<Square> snapshot;
        private final Square inProgress;
        private int squareIndex;
        private int pointIndex;

        private SnapshotIterator(final List<Square> snapshot, final Square inProgress) {
            this.snapshot = snapshot;
            this.inProgress = inProgress;
        }

        @Override
        public boolean hasNext() {
            return currentSquare() != null;
        }

        @Override
        public E next() {
            final Square square = currentSquare();
            if (square == null) {
                throw FastNoSuchElementException.getInstance("AggregatingPointsCollection: Iterator is exhausted");
            }
            final E point = square.getPointAt(pointIndex);
            pointIndex++;
            if (pointIndex >= POINTS_IN_SQUARE) {
                pointIndex = 0;
                squareIndex++;
            }
            return point;
        }

        private Square currentSquare() {
            if (squareIndex < snapshot.size()) {
                return snapshot.get(squareIndex);
            }
            if (squareIndex == snapshot.size() && inProgress != null) {
                return inProgress;
            }
            return null;
        }

        @Override
        public void remove() {
            throw new UnsupportedOperationException();
        }
    }

    private final class Square {
        private final E start;
        private E end;
        private E high;
        private E low;
        private int aggregationCount;
        private int size;

        Square(final E point) {
            this.start = point;
            this.high = point;
            this.low = point;
            this.end = point;
            this.aggregationCount = 1;
            this.size = 1;
        }

        /** index 0..3 = start, low, high, end - the corners in drawing order. */
        E getPointAt(final int index) {
            switch (index) {
                case 0:
                    return start;
                case 1:
                    return low;
                case 2:
                    return high;
                default:
                    return end;
            }
        }

        public List<E> getPoints() {
            return Arrays.asList(start, low, high, end);
        }

        public void add(final E point) {
            internalAdd(point);
            size++;
        }

        public void add(final Square square) {
            if (square.high.getY() > this.high.getY()) {
                this.high = square.high;
            }
            if (square.low.getY() < this.low.getY()) {
                this.low = square.low;
            }
            this.end = square.end;
            this.size += square.size;
        }

        private void internalAdd(final E point) {
            if (point.getY() > high.getY()) {
                high = point;
            }
            if (point.getY() < low.getY()) {
                low = point;
            }
            end = point;
        }

        public int getAggregationCount() {
            return aggregationCount;
        }

        public int getSize() {
            return size;
        }
    }

}
