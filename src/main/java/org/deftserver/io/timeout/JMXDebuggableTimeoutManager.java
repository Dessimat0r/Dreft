package org.deftserver.io.timeout;

import java.nio.channels.SelectableChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;

import org.deftserver.util.MXBeanUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JMXDebuggableTimeoutManager implements TimeoutManager, TimeoutManagerMXBean {

	private final Logger logger = LoggerFactory.getLogger(JMXDebuggableTimeoutManager.class);

	private java.util.PriorityQueue<Timeout> timeouts = new java.util.PriorityQueue<>();
	private final Map<SelectableChannel, Timeout> index = new HashMap<>();
	private volatile int timeoutCount = 0;
	private volatile int keepAliveCount = 0;

	{ 	// instance initialization block
		MXBeanUtil.registerMXBean(this, "TimeoutManager"); 
	}

	/** Number of cancelled-but-still-queued (dead) entries, used to bound queue memory. */
	private int cancelledCount = 0;

	@Override
	public void addKeepAliveTimeout(SelectableChannel channel, Timeout timeout) {
		logger.debug("added keep-alive timeout: {}", timeout);
		Timeout oldTimeout = index.get(channel);
		if (oldTimeout != null) {
			oldTimeout.cancel(); // O(1) cancel instead of O(N) timeouts.remove(oldTimeout)
			cancelledCount++;
		}
		timeout.setChannel(channel);
		timeouts.add(timeout);
		index.put(channel, timeout);
		purgeCancelledIfNeeded();
		timeoutCount = timeouts.size();
		keepAliveCount = index.size();
	}

	private void purgeCancelledIfNeeded() {
		if (cancelledCount > 64 && cancelledCount * 2 > timeouts.size()) {
			java.util.List<Timeout> live = new java.util.ArrayList<>(timeouts.size());
			for (Timeout t : timeouts) {
				if (!t.isCancelled()) {
					live.add(t);
				}
			}
			timeouts = new java.util.PriorityQueue<>(live);
			cancelledCount = 0;
			timeoutCount = timeouts.size();
		}
	}

	@Override
	public void addTimeout(Timeout timeout) {
		logger.debug("added generic timeout: {}", timeout);
		timeouts.add(timeout);
		timeoutCount = timeouts.size();
	}

	/** True if a keep-alive timeout is currently registered for the given channel. */
	@Override
	public boolean hasKeepAliveTimeout(SelectableChannel channel) {
		return index.containsKey(channel);
	}

	/** Fires all timeouts due as of now; see {@link #execute(long)}. */
	@Override
	public long execute() {
		return execute(System.currentTimeMillis());
	}

	/**
	 * Runs the callback of every timeout whose deadline is {@code <= now}, popping them from the
	 * priority queue in deadline order. A cancelled timeout fires a harmless no-op callback. Each
	 * callback is crash-isolated (a bad one can't abort the queue or kill the I/O loop).
	 *
	 * @return milliseconds until the next timeout is due (>= 1), or {@code Long.MAX_VALUE} if none.
	 */
	public long execute(long now) {
		while (!timeouts.isEmpty()) {
			Timeout candidate = timeouts.peek();
			if (candidate.getTimeout() > now) { 
				break; 
			}
			timeouts.poll();
			if (candidate.isCancelled() && cancelledCount > 0) {
				cancelledCount--;
			}
			try {
				candidate.getCallback().onCallback();
			} catch (RuntimeException | StackOverflowError | LinkageError e) {
				// A bad callback must not abort the rest of the timeout queue nor escape into the
				// I/O loop (where an Error would be re-thrown and kill the loop thread). Per-task
				// recoverable Errors are contained here; hard JVM errors still propagate. (Cf. P29.)
				logger.error("{} in timeout callback — skipping and continuing",
					e.getClass().getSimpleName(), e);
			}
			if (candidate.getChannel() != null) {
				Timeout current = index.get(candidate.getChannel());
				if (current == candidate) {
					index.remove(candidate.getChannel());
				}
			}
			logger.debug("Timeout triggered: {}", candidate);
		}
		timeoutCount = timeouts.size();
		keepAliveCount = index.size();
		return timeouts.isEmpty() ? Long.MAX_VALUE : Math.max(1, timeouts.peek().getTimeout() - now);
	}

	@Override
	public int getNumberOfKeepAliveTimeouts() {
		return keepAliveCount;
	}

	@Override
	public int getNumberOfTimeouts() {
		return timeoutCount;
	}

}
