/*******************************************************************************
 * Copyright  (c) 2013, 2026 James M. ZHOU
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.system.util;

import org.tinystruct.system.Configuration;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Factory for HTTP server request and async-action executors.
 * Supports Java 21+ virtual threads via reflection while remaining compatible with Java 17 bytecode.
 * @since 1.8.1
 */
public final class ServerExecutorFactory {
    public static final String VIRTUAL_THREADS_KEY = "server.virtual_threads";
    private static final Logger logger = Logger.getLogger(ServerExecutorFactory.class.getName());
    private static final Method NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR;

    static {
        Method method;
        try {
            method = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
        } catch (NoSuchMethodException e) {
            method = null;
        }
        NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR = method;
    }

    private ServerExecutorFactory() {
    }

    /**
     * Returns whether the current JVM supports {@code Executors.newVirtualThreadPerTaskExecutor()}.
     */
    public static boolean isVirtualThreadsSupported() {
        return NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR != null;
    }

    /**
     * Returns whether {@code server.virtual_threads} is enabled in the given configuration.
     */
    public static boolean isVirtualThreadsEnabled(Configuration<String> settings) {
        return settings != null && Boolean.parseBoolean(settings.getOrDefault(VIRTUAL_THREADS_KEY, "false"));
    }

    /**
     * Creates a virtual-thread-per-task executor on Java 21+, or returns {@code null} with a warning on older JVMs.
     */
    public static ExecutorService newVirtualThreadPerTaskExecutor() {
        if (NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR == null) {
            logger.warning(VIRTUAL_THREADS_KEY + "=true requested, but virtual threads require Java 21+; falling back to platform threads.");
            return null;
        }
        try {
            return (ExecutorService) NEW_VIRTUAL_THREAD_PER_TASK_EXECUTOR.invoke(null);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to create virtual thread executor; falling back to platform threads.", e);
            return null;
        }
    }

    /**
     * Creates a bounded platform thread pool suitable for request or async action execution.
     */
    public static ExecutorService createBoundedPlatformExecutor(int maxThreads, String threadNamePrefix, boolean callerRunsOnSaturation) {
        int threads = Math.max(1, maxThreads);
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, threadNamePrefix + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        RejectedExecutionHandler policy = callerRunsOnSaturation
                ? new ThreadPoolExecutor.CallerRunsPolicy()
                : new ThreadPoolExecutor.AbortPolicy();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads,
                threads,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(threads * 8),
                factory,
                policy
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * Creates a server executor respecting {@code server.virtual_threads} when supported,
     * otherwise returning a bounded platform thread pool.
     */
    public static ExecutorService createServerExecutor(
            Configuration<String> settings,
            int configuredMaxThreads,
            String threadNamePrefix,
            boolean callerRunsOnSaturation) {
        if (isVirtualThreadsEnabled(settings)) {
            ExecutorService virtualExecutor = newVirtualThreadPerTaskExecutor();
            if (virtualExecutor != null) {
                logger.info("Virtual threads enabled (" + VIRTUAL_THREADS_KEY + "=true)");
                return virtualExecutor;
            }
        }
        int maxThreads = configuredMaxThreads > 0
                ? configuredMaxThreads
                : parseMaxThreads(settings, 200);
        return createBoundedPlatformExecutor(maxThreads, threadNamePrefix, callerRunsOnSaturation);
    }

    private static int parseMaxThreads(Configuration<String> settings, int defaultValue) {
        if (settings == null) {
            return defaultValue;
        }
        String raw = settings.getOrDefault("default.server.threads.max", String.valueOf(defaultValue));
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Gracefully shuts down an executor service.
     */
    public static void shutdownQuietly(ExecutorService executor, long timeoutSeconds) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
