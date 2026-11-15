// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.cluster;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Collection;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

import org.keycloak.cluster.ClusterEvent;
import org.keycloak.cluster.ClusterListener;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.cluster.ExecutionResult;

/**
 * Delegates every call to the cluster provider that Keycloak would otherwise use (D-39).
 */
final class SwitchyardClusterProvider implements ClusterProvider {

    private static final MethodHandle IS_PRIMARY_CLUSTER = method("isPrimaryCluster");
    private static final MethodHandle IS_PRIMARY_CLUSTER_SUPPORTED = method("isPrimaryClusterSupported");

    private final ClusterProvider delegate;

    SwitchyardClusterProvider(ClusterProvider delegate) {
        this.delegate = delegate;
    }

    @Override
    public int getClusterStartupTime() {
        return delegate.getClusterStartupTime();
    }

    @Override
    public <T> ExecutionResult<T> executeIfNotExecuted(String taskKey, int taskTimeoutInSeconds, Callable<T> task) {
        return delegate.executeIfNotExecuted(taskKey, taskTimeoutInSeconds, task);
    }

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public Future<Boolean> executeIfNotExecutedAsync(String taskKey, int taskTimeoutInSeconds, Callable task) {
        return delegate.executeIfNotExecutedAsync(taskKey, taskTimeoutInSeconds, task);
    }

    @Override
    public void registerListener(String taskKey, ClusterListener task) {
        delegate.registerListener(taskKey, task);
    }

    // deprecated for removal, but part of the interface that Keycloak calls
    @Override
    @SuppressWarnings("removal")
    public void notify(String taskKey, ClusterEvent event, boolean ignoreSender, DCNotify dcNotify) {
        delegate.notify(taskKey, event, ignoreSender, dcNotify);
    }

    @Override
    public void notify(String taskKey, ClusterEvent event, boolean ignoreSender) {
        delegate.notify(taskKey, event, ignoreSender);
    }

    @Override
    @SuppressWarnings("removal")
    public void notify(String taskKey, Collection<? extends ClusterEvent> events, boolean ignoreSender, DCNotify dcNotify) {
        delegate.notify(taskKey, events, ignoreSender, dcNotify);
    }

    @Override
    public void notify(String taskKey, Collection<? extends ClusterEvent> events, boolean ignoreSender) {
        delegate.notify(taskKey, events, ignoreSender);
    }

    // The interface has these default methods only from Keycloak 26.7; on such versions, these public methods override them.
    public boolean isPrimaryCluster() {
        return invoke(IS_PRIMARY_CLUSTER);
    }

    public boolean isPrimaryClusterSupported() {
        return invoke(IS_PRIMARY_CLUSTER_SUPPORTED);
    }

    private boolean invoke(MethodHandle method) {
        if (method == null) {
            return false;
        }
        try {
            return (boolean) method.invoke(delegate);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private static MethodHandle method(String name) {
        try {
            return MethodHandles.publicLookup().findVirtual(ClusterProvider.class, name, MethodType.methodType(boolean.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    // the session closes the delegate, which it created
    @Override
    public void close() {
    }
}
