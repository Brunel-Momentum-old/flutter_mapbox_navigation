package com.eopeter.fluttermapboxnavigation.trip;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;

/**
 * Keeps the navigator alive for the shared trip, with no activity.
 *
 * In Java: Kotlin has to override this as a function or as a property
 * depending on the lifecycle version the host resolves.
 */
final class TripLifecycleOwner implements LifecycleOwner {
    private final LifecycleRegistry registry = new LifecycleRegistry(this);

    @NonNull
    @Override
    public Lifecycle getLifecycle() {
        return registry;
    }

    void resume() {
        registry.setCurrentState(Lifecycle.State.RESUMED);
    }

    void destroy() {
        registry.setCurrentState(Lifecycle.State.DESTROYED);
    }
}
