package com.athenahealth.exercise.workflow.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.util.component.AbstractLifeCycle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LifecycleRunnerTest {

    private final List<String> events = new ArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void shutDownExecutor() {
        executor.shutdownNow();
    }

    @Test
    void startsInOrderWaitsForSignalThenStopsInReverseOrder() throws Exception {
        CountDownLatch stopSignal = new CountDownLatch(1);
        List<Recorder> objects = List.of(new Recorder("pool"), new Recorder("loop"));

        Future<?> running = executor.submit(() -> {
            LifecycleRunner.runUntil(objects, stopSignal);
            return null;
        });

        awaitStarted(objects);
        assertFalse(running.isDone(), "runner must block until the stop signal");
        synchronized (events) {
            assertEquals(List.of("start pool", "start loop"), events);
        }

        stopSignal.countDown();
        running.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("start pool", "start loop", "stop loop", "stop pool"), events);
    }

    @Test
    void failedStartStopsWhatAlreadyStartedAndRethrows() {
        IllegalStateException failure = new IllegalStateException("boom");
        List<Recorder> objects = List.of(new Recorder("pool"), new Recorder("loop", failure), new Recorder("never"));

        Exception thrown = assertThrows(Exception.class,
                () -> LifecycleRunner.runUntil(objects, new CountDownLatch(1)));

        assertSame(failure, thrown);
        assertEquals(List.of("start pool", "stop pool"), events);
    }

    @Test
    void failureWhileStoppingDoesNotPreventStoppingTheRest() throws Exception {
        CountDownLatch stopSignal = new CountDownLatch(0);
        Recorder failsOnStop = new Recorder("loop") {
            @Override
            protected void doStop() {
                super.doStop();
                throw new IllegalStateException("stop failed");
            }
        };

        LifecycleRunner.runUntil(List.of(new Recorder("pool"), failsOnStop), stopSignal);

        assertEquals(List.of("start pool", "start loop", "stop loop", "stop pool"), events);
    }

    private static void awaitStarted(List<Recorder> objects) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!objects.stream().allMatch(AbstractLifeCycle::isStarted)) {
            assertTrue(System.nanoTime() < deadline, "objects did not start in time");
            Thread.sleep(10);
        }
    }

    /** A managed object that records its start/stop calls, optionally failing on start. */
    private class Recorder extends AbstractLifeCycle {
        private final String name;
        private final RuntimeException startFailure;

        Recorder(String name) {
            this(name, null);
        }

        Recorder(String name, RuntimeException startFailure) {
            this.name = name;
            this.startFailure = startFailure;
        }

        @Override
        protected void doStart() {
            if (startFailure != null) {
                throw startFailure;
            }
            record("start " + name);
        }

        @Override
        protected void doStop() {
            record("stop " + name);
        }

        private void record(String event) {
            synchronized (events) {
                events.add(event);
            }
        }
    }
}
