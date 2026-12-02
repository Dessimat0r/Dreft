package org.deftserver.io;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SocketChannel;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.deftserver.web.AsyncCallback;
import org.deftserver.web.AsyncResult;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class AsynchronousSocketTest {

	public static final String HOST = "localhost";
	private int port;
	private IOLoop ioLoop;
	private Thread loopThread;
	private ServerSocket server;
	private AsynchronousSocket socket;
	private CountDownLatch latch;

	@Before
	public void setup() throws Exception {
		ioLoop = new IOLoop();
		SelectableChannel channel = SocketChannel.open();
		channel.configureBlocking(false);
		socket = new AsynchronousSocket(ioLoop, channel);
		latch = new CountDownLatch(3);

		CountDownLatch loopStarted = new CountDownLatch(1);
		loopThread = Thread.ofPlatform().daemon(true).start(ioLoop::start);
		ioLoop.addCallback(loopStarted::countDown);
		assertTrue(loopStarted.await(5, TimeUnit.SECONDS));

		CountDownLatch serverListening = new CountDownLatch(1);
		server = new ServerSocket(0);
		port = server.getLocalPort();
		Thread.ofPlatform().daemon(true).start(() -> {
			try {
				serverListening.countDown();
				try (Socket client = server.accept();
					BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream()));
					DataOutputStream os = new DataOutputStream(client.getOutputStream())) {
					String received = reader.readLine();
					if (received != null) {
						os.writeBytes(received.toUpperCase(Locale.ROOT));
					}
				}
			} catch (IOException ignore) {
			}
		});

		assertTrue(serverListening.await(5, TimeUnit.SECONDS));
	}

	@After
	public void tearDown() throws Exception {
		if (ioLoop != null) {
			ioLoop.addCallback(ioLoop::dispose);
		}
		if (loopThread != null) {
			loopThread.join(2000);
		}
		if (server != null && !server.isClosed()) {
			server.close();
		}
	}

	@Test
	public void connectWriteAndReadCallbackTest() throws InterruptedException, IOException {
		AsyncResult<Boolean> ccb = new AsyncResult<Boolean>() {
			public void onFailure(Throwable caught) { }
			public void onSuccess(Boolean result) { onConnect(); }
		};
		ioLoop.addCallback(() -> socket.connect(HOST, port, ccb));

		assertTrue(latch.await(5, TimeUnit.SECONDS));
		assertEquals(0, latch.getCount());
	}

	@Test
	public void connectWriteAndReadFutureTest() throws Exception {
		CountDownLatch futureLatch = new CountDownLatch(1);
		ioLoop.addCallback(() -> socket.connect(HOST, port)
			.thenCompose(res -> socket.write("roger|\r\n"))
			.thenCompose(res -> socket.readUntil("|"))
			.thenAccept(res -> {
				assertEquals("ROGER", res);
				futureLatch.countDown();
			}));
		assertTrue(futureLatch.await(5, TimeUnit.SECONDS));
	}
	
	private void onConnect() {
		latch.countDown();
		AsyncCallback wcb = new AsyncCallback() { @Override public void onCallback() { onWriteComplete(); }};
		socket.write("roger|\r\n", wcb);
	}
	
	private void onWriteComplete() {
		latch.countDown();
		AsyncResult<String> rcb = new AsyncResult<String>() { 
			@Override public void onFailure(Throwable caught) { assertTrue(false); }
			@Override public void onSuccess(String result) { onReadComplete(result); }
		};
		socket.readUntil("|", rcb);
	}
	
	private void onReadComplete(String result) {
		if ("ROGER".equals(result)) {
			latch.countDown();
		}
		assertEquals("ROGER", result);
	}
	
}
