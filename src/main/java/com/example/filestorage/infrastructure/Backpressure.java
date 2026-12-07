package com.example.filestorage.infrastructure;

import com.example.filestorage.config.StorageProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class Backpressure {
    private final Semaphore semaphore;
    private final StorageProperties.Backpressure p;
    private final AtomicInteger active = new AtomicInteger();

    public Backpressure(StorageProperties props) {
        p = props.backpressure();
        semaphore = new Semaphore(p.maxConcurrent());
    }

    public boolean enter() throws InterruptedException {
        if (!semaphore.tryAcquire(p.maxWaitSec(), TimeUnit.SECONDS)) return false;
        active.incrementAndGet();
        return true;
    }

    // Camel entry point used by the api-gateway route (direct:protected-upload).
    // Void method on purpose: a boolean result would overwrite the request body.
    public void acquire() throws InterruptedException {
        if (!enter()) {
            throw new ApiException(503, "server busy");
        }
    }

    public void leave() {
        active.decrementAndGet();
        semaphore.release();
    }

    public int active() {
        return active.get();
    }
}
