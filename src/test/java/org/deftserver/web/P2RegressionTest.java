package org.deftserver.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.deftserver.io.IOLoop;
import org.deftserver.io.callback.PeriodicCallback;
import org.deftserver.io.timeout.JMXDebuggableTimeoutManager;
import org.deftserver.util.DateUtil;
import org.deftserver.util.HttpUtil;
import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.http.HttpException;
import org.deftserver.web.http.HttpRequest;
import org.deftserver.web.http.HttpResponse;
import org.deftserver.web.http.client.AsynchronousHttpClient;
import org.deftserver.web.http.client.Response;
import org.deftserver.web.http.http2.Hpack;
import org.deftserver.web.http.http2.Http2Frame;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

public class P2RegressionTest {

	private static HttpServer server;
	private static int port;

	@BeforeClass
	public static void setUp() throws Exception {
		Map<String, RequestHandler> handlers = new HashMap<>();
		handlers.put("/partial-crash", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.setHeader("Content-Encoding", "gzip");
				response.write("partial-body-prefix");
				throw new RuntimeException("boom");
			}
		});
		handlers.put("/null-http-ex", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				throw new HttpException(400, "bad", null);
			}
		});
		handlers.put("/h2-sync", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.setHeader("X-Test", "inline");
				response.write("ok");
			}
		});
		server = new HttpServer(new Application(handlers));
		server.bind(0);
		port = server.getPort();
		server.start(1);
		TestServerSupport.awaitListening(port);
	}

	@AfterClass
	public static void tearDown() {
		if (server != null) {
			server.stop();
		}
	}

	@Test
	public void nonAsciiFilePathEtagUpdatesOnChange() throws Exception {
		Path dir = Files.createTempDirectory("dreft-p2-etag-");
		try {
			File file = dir.resolve("café-résumé-\u65e5\u672c\u8a9e.txt").toFile();
			Files.writeString(file.toPath(), "v1", StandardCharsets.UTF_8);
			String etag1 = HttpUtil.getEtag(file);
			Files.writeString(file.toPath(), "version-two-longer", StandardCharsets.UTF_8);
			file.setLastModified(file.lastModified() + 5000);
			String etag2 = HttpUtil.getEtag(file);
			assertNotEquals(etag1, etag2);
		} finally {
			try (var walk = Files.walk(dir)) {
				walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	@Test
	public void acceptEncodingZeroQAndCaseInsensitiveQRespected() {
		assertFalse(HttpUtil.isGzipAcceptable("gzip;q=0, *"));
		assertFalse(HttpUtil.isGzipAcceptable("gzip;Q=0, *"));
		assertTrue(HttpUtil.isGzipAcceptable("*;Q=0.8"));
		assertNull(HttpUtil.getPreferredCompression("gzip;q=0, *"));
		assertNull(HttpUtil.getPreferredCompression("gzip;Q=0, *;q=1.0"));
		assertEquals("gzip", HttpUtil.getPreferredCompression("br;Q=0, zstd;q=0, *"));
	}

	@Test
	public void dateUtilConcurrentFormattingConsistent() throws Exception {
		long t1 = 1_700_000_000_000L;
		long t2 = 1_700_000_060_000L;
		String expected1 = DateUtil.formatToRFC1123(t1);
		String expected2 = DateUtil.formatToRFC1123(t2);
		assertNotEquals(expected1, expected2);

		int threads = 4;
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		for (int i = 0; i < threads; i++) {
			final int idx = i;
			Thread.ofPlatform().daemon().start(() -> {
				try {
					start.await();
					for (int iter = 0; iter < 5000; iter++) {
						long ts = ((iter + idx) & 1) == 0 ? t1 : t2;
						String expected = ts == t1 ? expected1 : expected2;
						String actual = DateUtil.formatToRFC1123(ts);
						if (!expected.equals(actual)) {
							failure.compareAndSet(null, new AssertionError("Expected " + expected + " for " + ts + " but got " + actual));
							return;
						}
					}
				} catch (Throwable t) {
					failure.compareAndSet(null, t);
				} finally {
					done.countDown();
				}
			});
		}
		start.countDown();
		assertTrue(done.await(10, TimeUnit.SECONDS));
		assertNull(failure.get());
	}

	@Test
	public void periodicCallbackSelfCancelDoesNotLeakTimeout() throws Exception {
		IOLoop loop = new IOLoop();
		Thread loopThread = Thread.ofPlatform().daemon().name("p2-periodic-test").start(loop::start);
		try {
			CountDownLatch fired = new CountDownLatch(1);
			AtomicInteger runs = new AtomicInteger(0);
			AtomicReference<PeriodicCallback> ref = new AtomicReference<>();
			PeriodicCallback pcb = new PeriodicCallback(loop, () -> {
				runs.incrementAndGet();
				ref.get().cancel();
				fired.countDown();
			}, 20);
			ref.set(pcb);
			loop.addCallback(pcb::start);
			assertTrue(fired.await(3, TimeUnit.SECONDS));

			CountDownLatch settled = new CountDownLatch(1);
			AtomicInteger remainingTimeouts = new AtomicInteger(-1);
			Field tmField = IOLoop.class.getDeclaredField("tm");
			tmField.setAccessible(true);
			JMXDebuggableTimeoutManager tm = (JMXDebuggableTimeoutManager) tmField.get(loop);
			loop.addCallback(() -> {
				remainingTimeouts.set(tm.getNumberOfTimeouts());
				settled.countDown();
			});
			assertTrue(settled.await(3, TimeUnit.SECONDS));
			assertEquals(1, runs.get());
			assertEquals(0, remainingTimeouts.get());
		} finally {
			loop.addCallback(loop::dispose);
			loopThread.join(2000);
		}
	}

	@Test
	public void applicationMultipleCapturingRoutesUnderSamePrefix() {
		RequestHandler numeric = new RequestHandler() {};
		RequestHandler alpha = new RequestHandler() {};
		Map<String, RequestHandler> routes = new LinkedHashMap<>();
		routes.put("/items/([0-9]+)", numeric);
		routes.put("/items/([a-z]+)", alpha);
		Application app = new Application(routes);

		assertSame(numeric, app.getHandler("/items/12345"));
		assertSame(alpha, app.getHandler("/items/abcde"));
	}

	@Test
	public void requestHandlerOverriddenHeadAnnotationsAndNullVerb() {
		RequestHandler h = new RequestHandler() {
			@Override
			@Asynchronous
			@Authenticated
			public void head(HttpRequest request, HttpResponse response) {
			}

			@Override
			public void get(HttpRequest request, HttpResponse response) {
			}
		};
		assertTrue(h.isMethodAsynchronous(HttpVerb.HEAD));
		assertTrue(h.isMethodAuthenticated(HttpVerb.HEAD));
		assertFalse(h.isMethodAsynchronous(HttpVerb.GET));
		assertFalse(h.isMethodAuthenticated(HttpVerb.GET));
		assertFalse(h.isMethodAsynchronous(null));
		assertFalse(h.isMethodAuthenticated(null));
	}

	@Test
	public void httpRequestTwoArgHeaderCaseAndNullHandling() {
		HttpRequest closeReq = new HttpRequest("GET / HTTP/1.1", Map.of("Connection", "close"));
		assertFalse(closeReq.isKeepAlive());
		assertEquals("close", closeReq.getHeader("connection"));

		HttpRequest nullReq = new HttpRequest(null, null);
		assertNull(nullReq.getHeader("Connection"));
		assertFalse(nullReq.isKeepAlive());
	}

	@Test
	public void errorPathsResetBufferedBodyAndHandleNullHttpException() throws Exception {
		try (Socket s = new Socket("127.0.0.1", port)) {
			s.setSoTimeout(5000);
			s.getOutputStream().write("GET /partial-crash HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
			s.getOutputStream().flush();
			String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
			assertTrue(resp.startsWith("HTTP/1.1 500"));
			assertFalse(resp.contains("Content-Encoding:"));
			assertFalse(resp.contains("partial-body-prefix"));
			assertTrue(resp.endsWith("Internal Server Error"));
		}

		try (Socket s = new Socket("127.0.0.1", port)) {
			s.setSoTimeout(5000);
			s.getOutputStream().write("GET /null-http-ex HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
			s.getOutputStream().flush();
			String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
			assertTrue(resp.startsWith("HTTP/1.1 400"));
		}
	}

	@Test
	public void http2RstStreamPurgesPendingDataAndSyncInlineResponseWorks() throws Exception {
		try (HttpClient client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.connectTimeout(Duration.ofSeconds(5))
				.build()) {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + port + "/h2-sync"))
					.GET()
					.build();
			java.net.http.HttpResponse<String> resp = client.send(req, BodyHandlers.ofString());
			assertEquals(200, resp.statusCode());
			assertEquals("ok", resp.body());
			assertEquals("inline", resp.headers().firstValue("x-test").orElse(null));
		}

		try (Socket s = new Socket("127.0.0.1", port)) {
			s.setSoTimeout(5000);
			OutputStream out = s.getOutputStream();
			out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_SETTINGS, 0, 0, new byte[0]));
			Hpack.Writer writer = new Hpack.Writer(4096);
			ByteArrayOutputStream hb = new ByteArrayOutputStream();
			writer.writeHeaders(hb, List.of(
				new Hpack.HeaderField(":method", "GET"),
				new Hpack.HeaderField(":scheme", "http"),
				new Hpack.HeaderField(":path", "/h2-sync"),
				new Hpack.HeaderField(":authority", "localhost")
			));
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_HEADERS, Http2Frame.FLAG_END_HEADERS, 1, hb.toByteArray()));
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_RST_STREAM, 0, 1, new byte[] { 0, 0, 0, 8 }));
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_PING, 0, 0, new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 }));
			out.flush();

			InputStream in = s.getInputStream();
			boolean gotPingAck = false;
			long deadline = System.currentTimeMillis() + 3000;
			while (!gotPingAck && System.currentTimeMillis() < deadline) {
				byte[] hdr = in.readNBytes(9);
				if (hdr.length < 9) break;
				int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
				int type = hdr[3] & 0xFF;
				int flags = hdr[4] & 0xFF;
				in.readNBytes(len);
				if (type == Http2Frame.TYPE_PING && (flags & Http2Frame.FLAG_ACK) != 0) {
					gotPingAck = true;
				}
			}
			assertTrue("expected PING ACK after RST_STREAM", gotPingAck);
		}
	}

	@Test
	public void asynchronousHttpClientQueryRoot204AndHttpsRedirectRejection() throws Exception {
		IOLoop loop = new IOLoop();
		Thread loopThread = Thread.ofPlatform().daemon().name("p2-ahttpc-test").start(loop::start);
		try (ServerSocket raw = new ServerSocket(0)) {
			int rawPort = raw.getLocalPort();
			AtomicReference<String> seenRequestLine = new AtomicReference<>();
			AtomicReference<String> seenHostHeader = new AtomicReference<>();
			Thread mockServer = Thread.ofPlatform().daemon().start(() -> {
				for (int reqIdx = 0; reqIdx < 2; reqIdx++) {
					try (Socket client = raw.accept()) {
						InputStream in = client.getInputStream();
						ByteArrayOutputStream reqBuf = new ByteArrayOutputStream();
						int b;
						while ((b = in.read()) != -1) {
							reqBuf.write(b);
							String str = reqBuf.toString(StandardCharsets.ISO_8859_1);
							if (str.endsWith("\r\n\r\n")) {
								if (reqIdx == 0) {
									String[] lines = str.split("\r\n");
									seenRequestLine.set(lines[0]);
									for (String line : lines) {
										if (line.toLowerCase(java.util.Locale.ROOT).startsWith("host:")) {
											seenHostHeader.set(line.substring(5).trim());
										}
									}
									client.getOutputStream().write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
								} else {
									client.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: https://127.0.0.1/secret\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
								}
								client.getOutputStream().flush();
								break;
							}
						}
					} catch (Exception ignored) {
					}
				}
			});

			CountDownLatch latch1 = new CountDownLatch(1);
			AtomicReference<Response> respRef = new AtomicReference<>();
			AtomicReference<Throwable> err1 = new AtomicReference<>();
			loop.addCallback(() -> {
				AsynchronousHttpClient c = new AsynchronousHttpClient(loop);
				c.fetch("http://127.0.0.1:" + rawPort + "?a=1&b=2", new AsyncResult<Response>() {
					@Override
					public void onSuccess(Response result) {
						respRef.set(result);
						latch1.countDown();
					}

					@Override
					public void onFailure(Throwable caught) {
						err1.set(caught);
						latch1.countDown();
					}
				});
			});
			assertTrue(latch1.await(5, TimeUnit.SECONDS));
			assertNull(err1.get());
			assertEquals("GET /?a=1&b=2 HTTP/1.1", seenRequestLine.get());
			assertEquals("127.0.0.1:" + rawPort, seenHostHeader.get());
			assertEquals("", respRef.get().getBody());

			CountDownLatch latch2 = new CountDownLatch(1);
			AtomicReference<Throwable> err2 = new AtomicReference<>();
			loop.addCallback(() -> {
				AsynchronousHttpClient c = new AsynchronousHttpClient(loop);
				c.fetch("http://127.0.0.1:" + rawPort + "/redirect", new AsyncResult<Response>() {
					@Override
					public void onSuccess(Response result) {
						latch2.countDown();
					}

					@Override
					public void onFailure(Throwable caught) {
						err2.set(caught);
						latch2.countDown();
					}
				});
			});
			assertTrue(latch2.await(5, TimeUnit.SECONDS));
			assertTrue("expected https redirect rejection", err2.get() != null && err2.get().getMessage().contains("Unsupported redirect scheme"));
			mockServer.join(1000);
		} finally {
			loop.addCallback(loop::dispose);
			loopThread.join(2000);
		}
	}
}
