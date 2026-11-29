// SPDX-License-Identifier: Apache-2.0
package io.synexia.chromeagent;

import java.net.URI;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** The public metadata boundary admits at most sixteen tags from its actual traversal. */
final class ProblemReferenceTagContractTest {
    private ProblemReferenceTagContractTest() { }
    private static int checks;
    private static final URI URI_VALUE = URI.create("https://leetcode.com/problems/tag-bound/");

    static int verify() {
        checks = 0;
        List<String> sixteen = tags(16);
        List<String> seventeen = tags(17);
        admitted(new Transition(List.of(), List.of()), List.of());
        admitted(new Transition(List.of(), List.of("extra")), List.of("extra"));
        admitted(new Transition(sixteen.subList(0, 15), sixteen), sixteen);
        admitted(new Transition(sixteen, sixteen), sixteen);
        refused(new Transition(List.of(), seventeen), "too many tags", URI_VALUE);
        refused(new Transition(sixteen, seventeen), "too many tags", URI_VALUE);
        refused(new Transition(sixteen, seventeen), "too many tags", null);
        List<String> duplicateLast = new ArrayList<>(sixteen);
        duplicateLast.add(sixteen.get(0));
        refused(new Transition(sixteen, duplicateLast), "duplicate tag", null);
        List<String> invalidLast = new ArrayList<>(sixteen);
        invalidLast.add("INVALID");
        refused(new Transition(sixteen, invalidLast), "invalid problem slug", null);
        List<String> oversized = new AbstractList<>() {
            @Override public int size() { return 17; }
            @Override public String get(int index) { throw new AssertionError("oversized list accessed"); }
            @Override public Iterator<String> iterator() {
                throw new AssertionError("oversized list iterated before admission");
            }
        };
        refused(oversized, "too many tags", null);
        int[] consumed = {0};
        List<String> unending = new AbstractList<>() {
            @Override public int size() { return 0; }
            @Override public String get(int index) { throw new AssertionError("indexed caller access"); }
            @Override public Iterator<String> iterator() {
                return new Iterator<>() {
                    @Override public boolean hasNext() { return true; }
                    @Override public String next() {
                        if (++consumed[0] > 17) throw new AssertionError("tag traversal is unbounded");
                        return "tag-" + consumed[0];
                    }
                };
            }
        };
        refused(unending, "too many tags", URI_VALUE);
        check(consumed[0] == 17, "refuse immediately after seventeenth valid tag");
        concurrentGrowth(sixteen);
        return checks;
    }

    private static List<String> tags(int size) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < size; i++) result.add("tag-" + i);
        return result;
    }

    private static ProblemReference create(List<String> tags, URI uri) {
        return new ProblemReference(ProblemReference.Source.LEETCODE, "tag-bound", "array",
                "Tag Boundary", tags, uri);
    }

    private static void admitted(Transition input, List<String> expected) {
        ProblemReference result = create(input, URI_VALUE);
        check(result.tags().equals(expected.stream().sorted().toList()), "sorted actual tag snapshot");
        check(input.sizeCalls == 1 && input.iterators == 1, "ordinary caller callbacks preserved");
        check(input.consumed == expected.size(), "no extra traversal of caller tags");
        try { result.tags().clear(); throw new AssertionError("mutable admitted tags"); }
        catch (UnsupportedOperationException expectedFailure) { checks++; }
        if (expected.contains("extra")) {
            check(new ProblemSearchIndex(List.of(result)).search("extra", null, null, 1).size() == 1,
                    "within-limit growth reaches the search index");
        }
    }

    private static void refused(List<String> tags, String message, URI uri) {
        try { create(tags, uri); }
        catch (IllegalArgumentException expected) {
            check(message.equals(expected.getMessage()), "preserve admission diagnostic/order");
            return;
        }
        throw new AssertionError("invalid tag traversal admitted");
    }

    private static void concurrentGrowth(List<String> sixteen) {
        CopyOnWriteArrayList<String> live = new CopyOnWriteArrayList<>(sixteen);
        CountDownLatch iterationRequested = new CountDownLatch(1);
        CountDownLatch growthCompleted = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<String> input = new AbstractList<>() {
            @Override public int size() { return live.size(); }
            @Override public String get(int index) { return live.get(index); }
            @Override public Iterator<String> iterator() {
                iterationRequested.countDown();
                await(growthCompleted);
                return live.iterator();
            }
        };
        Thread writer = new Thread(() -> {
            try {
                await(iterationRequested);
                live.add("extra");
            } catch (Throwable problem) {
                failure.set(problem);
            } finally {
                growthCompleted.countDown();
            }
        }, "metadata-tag-growth");
        writer.setDaemon(true);
        writer.start();
        try { refused(input, "too many tags", URI_VALUE); }
        finally {
            iterationRequested.countDown();
            try { writer.join(10_000); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("mutator join interrupted", interrupted);
            }
            if (writer.isAlive()) {
                writer.interrupt();
                throw new AssertionError("mutator did not finish");
            }
            if (failure.get() != null) throw new AssertionError("mutator failed", failure.get());
        }
        check(live.size() == 17, "real concurrent insertion completed");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("rendezvous timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("rendezvous interrupted", interrupted);
        }
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }

    private static final class Transition extends AbstractList<String> {
        private List<String> current;
        private final List<String> next;
        private int sizeCalls;
        private int iterators;
        private int consumed;
        private Transition(List<String> current, List<String> next) {
            this.current = current;
            this.next = next;
        }
        @Override public int size() { sizeCalls++; return current.size(); }
        @Override public String get(int index) { throw new AssertionError("indexed caller access"); }
        @Override public Iterator<String> iterator() {
            iterators++;
            current = next;
            Iterator<String> source = current.iterator();
            return new Iterator<>() {
                @Override public boolean hasNext() { return source.hasNext(); }
                @Override public String next() { consumed++; return source.next(); }
            };
        }
    }
}
