package com.defold.extender.remote;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Controls the lifecycle of remote builder instances that can be suspended when idle and
 * woken on demand. Instance ids are {@link RemoteInstanceConfig#getInstanceId()} values.
 *
 * <p>{@code GCPInstanceService} implements this for GCE VMs, {@code OperatorInstanceController} for
 * Kubernetes builders scaled from zero. The router uses at most one implementation.
 */
public interface RemoteInstanceController {

    /**
     * Whether the instance is managed by this controller (instances marked alwaysOn are not).
     * {@code instanceId} is null for platforms configured without an id.
     */
    boolean isInstanceControlled(String instanceId);

    /**
     * Records activity for the instance and, if it is suspended, wakes it and blocks until it is
     * ready. Called before a build is sent to the instance.
     */
    void touchInstance(String instanceId) throws InterruptedException, ExecutionException, TimeoutException;

    /**
     * Like {@link #touchInstance}, but for a build that holds a build thread already: makes one attempt
     * instead of waiting. Returns false if the build should give the thread back and wait with
     * {@link #touchInstance}. The default waits and returns true.
     */
    default boolean tryTouchInstance(String instanceId) throws InterruptedException, ExecutionException, TimeoutException {
        touchInstance(instanceId);
        return true;
    }

    /**
     * Records activity for an instance that has a build running, or queued for a build thread. Called before
     * every status and result request of a running build, so a wait here delays or loses its result: override this if
     * {@link #touchInstance}, the default, can block for long.
     */
    default void keepInstanceAlive(String instanceId) throws InterruptedException, ExecutionException, TimeoutException {
        touchInstance(instanceId);
    }

    boolean isInstanceRunning(String instanceId);

    boolean isInstanceSuspended(String instanceId);

    boolean isInstanceSuspending(String instanceId);

    boolean isInstanceStarting(String instanceId);

    enum InstanceState { RUNNING, SUSPENDED, SUSPENDING, STARTING, UNKNOWN }

    /**
     * State of the instance for the health report. The default asks one question after another, so a change
     * in between can look like UNKNOWN; override it if one request answers them all.
     */
    default InstanceState getInstanceState(String instanceId) {
        return isInstanceSuspended(instanceId) ? InstanceState.SUSPENDED
            : isInstanceSuspending(instanceId) ? InstanceState.SUSPENDING
            : isInstanceStarting(instanceId) ? InstanceState.STARTING
            : isInstanceRunning(instanceId) ? InstanceState.RUNNING
            : InstanceState.UNKNOWN;
    }
}
