package com.ahmadre.hinata.common;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;

import static org.awaitility.Awaitility.await;

/**
 * Waits until the {@code @Async} executor ({@code applicationTaskExecutor}) has run everything
 * handed to it.
 *
 * <p>A time entry saved through the service announces itself, and the live budget alerts measure
 * it on this executor. A test that writes entries and then measures on its own thread races that
 * measurement: whichever claims the threshold first sends the alert, and when it is the
 * executor's, the test reads the notifications before it is written (HIN-183). Call this after
 * the writes and before the measuring.
 */
public final class AsyncSettled {

	private AsyncSettled() {
	}

	public static void settle(ThreadPoolTaskExecutor async) {
		ThreadPoolExecutor pool = async.getThreadPoolExecutor();
		await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(10))
				.until(() -> pool.getCompletedTaskCount() == pool.getTaskCount());
	}
}
