package org.deftserver.io.callback;

import org.deftserver.io.IOLoop;
import org.deftserver.io.timeout.Timeout;
import org.deftserver.web.AsyncCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PeriodicCallback {

	private static final Logger logger = LoggerFactory.getLogger(PeriodicCallback.class);

	private final IOLoop ioLoop;
	private final AsyncCallback cb;
	private final long period;
	private volatile boolean active = false;
	private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong(0);

	/** 
	 * A periodic callback that will execute its callback once every period.
	 * @param cb 
	 * @param period The period in ms (must be > 0)
	 */
	public PeriodicCallback(AsyncCallback cb, long period) {
		this(IOLoop.INSTANCE, cb, period);
	}

	public PeriodicCallback(IOLoop ioLoop, AsyncCallback cb, long period) {
		if (cb == null) throw new IllegalArgumentException("callback must not be null");
		if (period <= 0) throw new IllegalArgumentException("period must be positive, got " + period);
		this.ioLoop = ioLoop;
		this.cb = cb;
		this.period = period;
	}

	public void start() {
		if (active) return;
		active = true;
		final long gen = generation.incrementAndGet();
		if (ioLoop.getThread() == null || ioLoop.isLoopThread()) {
			scheduleNext(gen);
		} else {
			ioLoop.addCallback(() -> {
				if (active && gen == generation.get()) {
					scheduleNext(gen);
				}
			});
		}
	}

	private void scheduleNext(final long gen) {
		ioLoop.addTimeout(
			new Timeout(
				System.currentTimeMillis() + period,
				new AsyncCallback() { @Override public void onCallback() { run(gen); }}
			)
		);
	}

	private void run(long gen) {
		if (active && gen == generation.get()) {
			try {
				cb.onCallback();
			} catch (RuntimeException e) {
				logger.error("PeriodicCallback callback threw — rescheduling anyway", e);
			}
			if (active && gen == generation.get()) {
				scheduleNext(gen);
			}
		}
	}

	public void cancel() {
		this.active = false;
		generation.incrementAndGet();
	}

}
