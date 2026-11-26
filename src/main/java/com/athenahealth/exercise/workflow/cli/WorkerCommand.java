package com.athenahealth.exercise.workflow.cli;

import com.athenahealth.exercise.workflow.Services;
import com.athenahealth.exercise.workflow.WorkflowApplication;
import com.athenahealth.exercise.workflow.WorkflowConfiguration;
import com.athenahealth.exercise.workflow.worker.Worker;
import io.dropwizard.core.cli.EnvironmentCommand;
import io.dropwizard.core.setup.Environment;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.sourceforge.argparse4j.inf.Namespace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code worker} command: runs a worker process that executes workflow steps.
 *
 * <p>Uses the same configuration and {@link WorkflowApplication#run} wiring as the API server, but starts no HTTP
 * server: it registers a {@link Worker} and runs until the JVM is asked to shut down (e.g. {@code docker compose
 * stop}). The worker is registered last, so it starts after the connection pool and stops before it.
 */
public class WorkerCommand extends EnvironmentCommand<WorkflowConfiguration> {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerCommand.class);
    /** How long a shutdown waits for managed objects to stop before the JVM exits anyway. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 30;

    private final WorkflowApplication application;

    public WorkerCommand(WorkflowApplication application) {
        super(application, "worker", "Runs a worker that executes workflow steps");
        this.application = application;
    }

    @Override
    protected void run(Environment environment, Namespace namespace, WorkflowConfiguration configuration)
            throws Exception {
        Services services = application.services();
        Worker worker = new Worker(services.workSource(), services.stepHandlers(), environment.getObjectMapper(),
                configuration.getWorker(), configuration.getLimits());
        environment.lifecycle().manage(worker);

        CountDownLatch stopSignal = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Worker shutting down");
            stopSignal.countDown();
            awaitQuietly(stopped);
        }, "worker-shutdown"));

        LOG.info("Worker {} starting", worker.id());
        try {
            LifecycleRunner.runUntil(environment.lifecycle().getManagedObjects(), stopSignal);
        } finally {
            stopped.countDown();
        }
        LOG.info("Worker stopped");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warn("Worker did not stop within {} s", SHUTDOWN_TIMEOUT_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
