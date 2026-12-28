package com.micatechnologies.minecraft.mcmcp.perf;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * An {@link ArrayList} that answers repeated {@link #contains} calls from an identity set instead of
 * a scan of the whole list each time (#269).
 *
 * <p>It stands in for a world's {@code loadedTileEntityList}. Vanilla asks it {@code contains} once for
 * every tile entity that was added while tile entities were ticking: on a server with 63,000 of them
 * loaded, a chunk of a few hundred was tens of millions of comparisons, and ticks of one to two seconds.
 *
 * <p>In every other way it is the {@code ArrayList} it replaces. The set is made only after a few scans
 * with nothing but additions between them, is kept in step with {@link #add(Object)}, and is not
 * trusted after any other change: an {@code ArrayList} counts its structural changes, and the ones it does
 * not count are overridden here. An element whose class has its own {@code equals} is still looked for
 * the ordinary way when the set does not have it, so the answer is always the one {@code ArrayList} gives.
 *
 * <p>One thread, like the list it replaces. Call {@link #forgetIndex} once a tick: a set left behind
 * would keep alive what the list has let go of.
 */
public final class IndexedList<E> extends ArrayList<E> {

    private static final long serialVersionUID = 1L;

    /** Lists shorter than this are scanned: it is quicker than a set. */
    static final int MIN_SIZE = 256;

    /** Scans with only additions between them before the set is worth making: it costs about this many. */
    static final int SCANS_BEFORE_INDEX = 4;

    private static final ClassValue<Boolean> OWN_EQUALS = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("equals", Object.class).getDeclaringClass() != Object.class;
            }
            catch (NoSuchMethodException | LinkageError | SecurityException e) {
                return true;
            }
        }
    };

    private transient Set<Object> index;
    /** {@link #modCount} when the index, or the run of scans, was last known to be good. */
    private transient int goodAt = -1;
    private transient int scans;
    /** Set once a view that can write past this class was handed out: from then on it only scans. */
    private transient boolean scanOnly;

    private transient int lookups;

    public IndexedList(Collection<? extends E> from) {
        super(from);
    }

    @Override
    public boolean contains(Object o) {
        lookups++;
        if (o == null || scanOnly || size() < MIN_SIZE) {
            return super.contains(o);
        }
        if (goodAt != modCount) {
            index = null;
            scans = 0;
            goodAt = modCount;
        }
        if (index == null) {
            if (scans < SCANS_BEFORE_INDEX) {
                scans++;
                return super.contains(o);
            }
            Set<Object> made = Collections.newSetFromMap(new IdentityHashMap<>(size() + size() / 2));
            made.addAll(this);
            index = made;
        }
        return index.contains(o) || OWN_EQUALS.get(o.getClass()) && super.contains(o);
    }

    @Override
    public boolean add(E element) {
        boolean inStep = goodAt == modCount;
        super.add(element);
        if (inStep) {
            goodAt = modCount;
            if (index != null) {
                index.add(element);
            }
        }
        return true;
    }

    // The changes an ArrayList does not count, on one Java version or another.

    @Override
    public E set(int at, E element) {
        forgetIndex();
        return super.set(at, element);
    }

    @Override
    public void replaceAll(UnaryOperator<E> operator) {
        forgetIndex();
        super.replaceAll(operator);
    }

    @Override
    public void sort(Comparator<? super E> order) {
        forgetIndex();
        super.sort(order);
    }

    @Override
    public List<E> subList(int from, int to) {
        // A view writes to this list's array directly, so its set() is seen by nothing here.
        forgetIndex();
        scanOnly = true;
        return super.subList(from, to);
    }

    @Override
    public Object clone() {
        // Fields are copied as they are, and two lists must not share one set.
        forgetIndex();
        return super.clone();
    }

    /** Drops the set, and with it every reference this list itself no longer holds. */
    public void forgetIndex() {
        index = null;
        goodAt = -1;
        scans = 0;
    }

    /** How many times {@link #contains} was asked since this was last called. */
    public int takeLookups() {
        int taken = lookups;
        lookups = 0;
        return taken;
    }

    /** Whether the set is in use now. For tests. */
    boolean isIndexed() {
        return index != null && goodAt == modCount;
    }
}
