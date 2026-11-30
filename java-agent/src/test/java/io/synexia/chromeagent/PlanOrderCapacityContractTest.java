// SPDX-FileCopyrightText: 2026 Hitesh Soliwal and Contributors to the Synexia Project
// SPDX-License-Identifier: Apache-2.0
package io.synexia.chromeagent;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Step capacity, observable traversal and preflight tests against the public owners. */
public final class PlanOrderCapacityContractTest {
    private static int checks;

    private PlanOrderCapacityContractTest() { }

    @FunctionalInterface
    private interface Action { void run() throws Exception; }

    private static void expect(boolean condition, String reason) {
        checks++;
        if (!condition) throw new AssertionError(reason);
    }

    private static Throwable caught(Action action) {
        try {
            action.run();
        } catch (Exception | Error failure) {
            return failure;
        }
        throw new AssertionError("expected refusal");
    }

    private static void refused(Class<? extends Throwable> type, String message, Action action) {
        Throwable failure = caught(action);
        expect(failure.getClass() == type && message.equals(failure.getMessage()),
                "wrong refusal: " + failure);
    }

    private static AgentStep step(int ordinal) {
        return new AgentStep("s" + ordinal, "noop", List.of(), Map.of());
    }

    private static List<AgentStep> steps(int count) {
        List<AgentStep> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) entries.add(step(i));
        return entries;
    }

    private static void orderedIdentities(List<AgentStep> observed, List<AgentStep> expected) {
        List<AgentStep> sorted = new ArrayList<>(expected);
        sorted.sort(Comparator.comparing(AgentStep::id));
        boolean same = observed.size() == sorted.size();
        for (int i = 0; same && i < observed.size(); i++) {
            same = observed.get(i) == sorted.get(i);
        }
        expect(same, "lexicographic order or original step identity changed");
    }

    /** Truthful COW size; a real writer finishes growth before iterator snapshot creation. */
    private static final class GrowingList extends CopyOnWriteArrayList<AgentStep> {
        private static final long serialVersionUID = 1L;
        private final transient CountDownLatch requested = new CountDownLatch(1);
        private final transient CountDownLatch grown = new CountDownLatch(1);
        private final transient AtomicReference<Throwable> failure = new AtomicReference<>();
        private final transient AtomicInteger nextCalls = new AtomicInteger();
        private final transient Thread writer;

        GrowingList(List<AgentStep> initial, List<AgentStep> additions) {
            super(initial);
            writer = new Thread(() -> {
                try {
                    if (!requested.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("iterator was not requested");
                    }
                    addAll(additions);
                } catch (Exception | Error problem) {
                    failure.set(problem);
                } finally {
                    grown.countDown();
                }
            }, "plan-capacity-writer");
            writer.setDaemon(true);
            writer.start();
        }

        @Override public Iterator<AgentStep> iterator() {
            requested.countDown();
            try {
                if (!grown.await(10, TimeUnit.SECONDS)) throw new AssertionError("writer timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("test interrupted", interrupted);
            }
            Throwable problem = failure.get();
            if (problem != null) throw new AssertionError("writer failed", problem);
            Iterator<AgentStep> snapshot = super.iterator();
            return new Iterator<>() {
                @Override public boolean hasNext() { return snapshot.hasNext(); }
                @Override public AgentStep next() {
                    nextCalls.incrementAndGet();
                    return snapshot.next();
                }
            };
        }

        void finish() throws InterruptedException {
            writer.join(10_000);
            if (writer.isAlive()) throw new AssertionError("writer still alive");
            Throwable problem = failure.get();
            if (problem != null) throw new AssertionError("writer failed", problem);
        }
    }

    /** A conforming observable list: no invented size and no changes during traversal. */
    private static final class TracedList extends AbstractList<AgentStep> {
        private final List<AgentStep> entries;
        private final StringBuilder trace = new StringBuilder();
        private final String failurePoint;
        private final RuntimeException failure;

        TracedList(List<AgentStep> entries, String failurePoint, RuntimeException failure) {
            this.entries = entries;
            this.failurePoint = failurePoint;
            this.failure = failure;
        }

        private void event(String point) {
            trace.append(point).append(';');
            if (point.equals(failurePoint)) throw failure;
        }

        @Override public int size() { event("size"); return entries.size(); }
        @Override public AgentStep get(int index) { event("get"); return entries.get(index); }
        @Override public Object[] toArray() { throw new AssertionError("unexpected copying"); }
        @Override public <T> T[] toArray(T[] target) { throw new AssertionError("unexpected copying"); }
        @Override public Iterator<AgentStep> iterator() {
            event("iterator");
            Iterator<AgentStep> values = entries.iterator();
            return new Iterator<>() {
                @Override public boolean hasNext() { event("hasNext"); return values.hasNext(); }
                @Override public AgentStep next() { event("next"); return values.next(); }
            };
        }
    }

    static int verify() throws Exception {
        checks = 0;
        refused(NullPointerException.class, "proposed", () -> PlanOrder.order(null));
        expect(PlanOrder.order(List.of()).isEmpty(), "empty plan changed");

        List<AgentStep> boundary = steps(4096);
        List<AgentStep> ordered = PlanOrder.order(boundary);
        expect(ordered.size() == 4096, "exact capacity was refused");
        orderedIdentities(ordered, boundary);
        expect(caught(() -> ordered.add(step(4096))) instanceof UnsupportedOperationException,
                "mutable schedule");

        TracedList oversized = new TracedList(steps(4097), "", null);
        refused(IllegalArgumentException.class, "too many steps", () -> PlanOrder.order(oversized));
        expect(oversized.trace.toString().equals("size;"), "oversize input was traversed or copied");

        GrowingList beyond = new GrowingList(boundary, List.of(step(4096), step(4097)));
        try {
            refused(IllegalArgumentException.class, "too many steps", () -> PlanOrder.order(beyond));
            expect(beyond.size() == 4098, "writer did not grow the real list");
            expect(beyond.nextCalls.get() == 4097, "refusal did not stop at first extra unique step");
        } finally {
            beyond.finish();
        }

        AtomicInteger calls = new AtomicInteger();
        Map<String, PlanExecutor.AgentTool> tools = Map.of("noop", params -> {
            calls.incrementAndGet();
            return "ok";
        });
        GrowingList execution = new GrowingList(boundary, List.of(step(4096)));
        try {
            refused(IllegalArgumentException.class, "too many steps",
                    () -> PlanExecutor.run(execution, tools));
            expect(calls.get() == 0, "oversized plan caused tool effects");
        } finally {
            execution.finish();
        }
        List<PlanExecutor.Receipt> receipts = PlanExecutor.run(boundary, tools);
        expect(receipts.size() == 4096 && calls.get() == 4096, "valid boundary execution changed");
        boolean receiptOrder = true;
        for (int i = 0; receiptOrder && i < receipts.size(); i++) {
            receiptOrder = receipts.get(i).stepId().equals(ordered.get(i).id());
        }
        expect(receiptOrder, "execution no longer follows the deterministic schedule");

        List<AgentStep> withinInitial = steps(4095);
        AgentStep added = step(4095);
        GrowingList within = new GrowingList(withinInitial, List.of(added));
        try {
            List<AgentStep> expected = new ArrayList<>(withinInitial);
            expected.add(added);
            orderedIdentities(PlanOrder.order(within), expected);
        } finally {
            within.finish();
        }
        AgentStep only = step(0);
        GrowingList fromEmpty = new GrowingList(List.of(), List.of(only));
        try {
            orderedIdentities(PlanOrder.order(fromEmpty), List.of(only));
        } finally {
            fromEmpty.finish();
        }

        GrowingList duplicate = new GrowingList(boundary, List.of(boundary.get(0)));
        try {
            refused(IllegalArgumentException.class, "duplicate step id: s0",
                    () -> PlanOrder.order(duplicate));
        } finally {
            duplicate.finish();
        }
        GrowingList nullStep = new GrowingList(boundary, java.util.Collections.singletonList(null));
        try {
            refused(NullPointerException.class, "step", () -> PlanOrder.order(nullStep));
        } finally {
            nullStep.finish();
        }

        List<AgentStep> pair = List.of(step(1), step(0));
        TracedList ordinary = new TracedList(pair, "", null);
        orderedIdentities(PlanOrder.order(ordinary), pair);
        expect(ordinary.trace.toString().equals("size;iterator;hasNext;next;hasNext;next;hasNext;"),
                "ordinary collection callback order changed: " + ordinary.trace);

        for (String point : List.of("size", "iterator", "hasNext", "next")) {
            RuntimeException sentinel = new IllegalStateException(point);
            TracedList throwing = new TracedList(pair, point, sentinel);
            expect(caught(() -> PlanOrder.order(throwing)) == sentinel,
                    "caller failure identity changed at " + point);
        }
        return checks;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("PlanOrderCapacityContractTest PASS checks=" + verify());
    }
}
