package org.deftserver.io.callback;

import org.deftserver.util.MXBeanUtil;
import org.deftserver.web.AsyncCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class JMXDebuggableCallbackManager implements CallbackManager, CallbackManagerMXBean {

	private final Logger logger = LoggerFactory.getLogger(JMXDebuggableCallbackManager.class);
	
	private final Object lock = new Object();
	private java.util.List<AsyncCallback> inbox = new java.util.ArrayList<AsyncCallback>();
	private java.util.List<AsyncCallback> outbox = new java.util.ArrayList<AsyncCallback>();
	private final java.util.concurrent.atomic.AtomicInteger size = new java.util.concurrent.atomic.AtomicInteger(0);
	
	{ 	// instance initialization block
		MXBeanUtil.registerMXBean(this, "CallbackManager"); 
	}
	
	/** JMX: number of callbacks currently queued. */
	@Override
	public int getNumberOfCallbacks() {
		return size.get();
	}

	/** Enqueues a callback to run on the next loop iteration. Thread-safe (the only safe cross-thread
	 *  entry point into the loop) via the underlying concurrent queue. */
	@Override
	public void addCallback(AsyncCallback callback) {
		synchronized (lock) {
			inbox.add(callback);
			size.incrementAndGet();
		}
		logger.debug("Callback added");
	}

	@Override
	public boolean execute() {
		if (size.get() == 0) {
			return false;
		}
		synchronized (lock) {
			java.util.List<AsyncCallback> temp = inbox;
			inbox = outbox;
			outbox = temp;
			size.addAndGet(-outbox.size());
		}
		try {
			int batchSize = outbox.size();
			for (int i = 0; i < batchSize; i++) {
				AsyncCallback cb = outbox.get(i);
				try {
					cb.onCallback();
				} catch (RuntimeException | StackOverflowError | LinkageError e) {
					logger.error("{} in scheduled callback — skipping and continuing",
						e.getClass().getSimpleName(), e);
				}
				if (logger.isDebugEnabled()) {
					logger.debug("Callback executed");
				}
			}
		} finally {
			outbox.clear();
		}
		return size.get() > 0;
	}
	

}
