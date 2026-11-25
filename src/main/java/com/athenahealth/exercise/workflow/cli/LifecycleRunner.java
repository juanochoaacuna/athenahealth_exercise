package com.athenahealth.exercise.workflow.cli;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.eclipse.jetty.util.component.LifeCycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs Dropwizard-managed objects outside the Jetty server: starts them in registration order, waits for a stop
 * signal, then stops them in reverse order. The {@code server} command gets this from Jetty; the {@code worker}
 * command has no HTTP server, so it uses this instead.
 */
final class LifecycleRunner {

    private static final Logger LOG = LoggerFactory.getLogger(LifecycleRunner.class);

    private LifecycleRunner() {}

    /**
     * Starts {@code objects}, blocks until {@code stopSignal} is released, then stops whatever was started.
     * If an object fails to start, the ones already started are stopped and the failure is rethrown.
     */
    static void runUntil(List<? extends LifeCycle> objects, CountDownLatch stopSignal) throws Exception {
        Deque<LifeCycle> started = new ArrayDeque<>();
        try {
            for (LifeCycle object : objects) {
                object.start();
                started.push(object);
            }
            stopSignal.await();
        } finally {
            stopAll(started);
        }
    }

    private static void stopAll(Deque<LifeCycle> started) {
        while (!started.isEmpty()) {
            LifeCycle object = started.pop();
            try {
                object.stop();
            } catch (Exception e) {
                LOG.warn("Failed to stop {}", object, e);
            }
        }
    }
}
