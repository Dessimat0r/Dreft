package org.deftserver.web;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.deftserver.io.IOLoop;
import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.http.CorsConfig;
import org.deftserver.web.http.HttpRequest;
import org.deftserver.web.http.HttpResponse;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

public class P0RegressionTest {

	private static HttpServer plainServer;
	private static int plainPort;
	private static HttpServer tlsServer;
	private static int tlsPort;
	private static SSLSocketFactory trustAllFactory;
	private static File largeTempFile;
	private static byte[] largeFileBytes;

	@BeforeClass
	public static void setUp() throws Exception {
		largeFileBytes = new byte[512 * 1024];
		for (int i = 0; i < largeFileBytes.length; i++) {
			largeFileBytes[i] = (byte) ('A' + (i % 26));
		}
		largeTempFile = Files.createTempFile("dreft-p0-tls-", ".bin").toFile();
		try (FileOutputStream fos = new FileOutputStream(largeTempFile)) {
			fos.write(largeFileBytes);
		}

		Map<String, RequestHandler> handlers = new HashMap<>();
		handlers.put("/echo", new RequestHandler() {
			@Override
			public void post(HttpRequest request, HttpResponse response) {
				String body = request.getBody();
				response.setHeader("Content-Type", "text/plain");
				response.write(body != null ? body : "");
			}
		});
		handlers.put("/echo-len", new RequestHandler() {
			@Override
			public void post(HttpRequest request, HttpResponse response) {
				String body = request.getBody();
				int len = body != null ? body.length() : 0;
				response.setHeader("Content-Type", "text/plain");
				response.write(String.valueOf(len));
			}
		});
		RequestHandler corsHandler = new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.setHeader("Content-Type", "text/plain");
				response.write("cors-ok");
			}
		};
		CorsConfig cors = new CorsConfig();
		cors.setAllowedOrigins("https://example.test");
		corsHandler.setCorsConfig(cors);
		handlers.put("/cors", corsHandler);
		handlers.put("/file", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.setHeader("Content-Type", "application/octet-stream");
				response.write(largeTempFile);
			}
		});
		handlers.put("/ping", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.write("pong");
			}
		});

		plainServer = new HttpServer(new Application(handlers));
		plainServer.bind(0);
		plainPort = plainServer.getPort();
		plainServer.start(1);
		TestServerSupport.awaitListening(plainPort);

		KeyStore ks = KeyStore.getInstance("PKCS12");
		try (FileInputStream fis = new FileInputStream("src/test/resources/keystore.p12")) {
			ks.load(fis, "password".toCharArray());
		}
		KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
		kmf.init(ks, "password".toCharArray());
		SSLContext serverCtx = SSLContext.getInstance("TLS");
		serverCtx.init(kmf.getKeyManagers(), null, null);

		tlsServer = new HttpServer(new Application(handlers));
		tlsServer.enableSSL(serverCtx);
		tlsServer.bind(0);
		tlsPort = tlsServer.getPort();
		tlsServer.start(1);
		TestServerSupport.awaitListening(tlsPort);

		SSLContext clientCtx = SSLContext.getInstance("TLS");
		clientCtx.init(null, new TrustManager[] { new X509TrustManager() {
			public void checkClientTrusted(X509Certificate[] c, String a) { }
			public void checkServerTrusted(X509Certificate[] c, String a) { }
			public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
		} }, new SecureRandom());
		trustAllFactory = clientCtx.getSocketFactory();
	}

	@AfterClass
	public static void tearDown() {
		if (plainServer != null) plainServer.stop();
		if (tlsServer != null) tlsServer.stop();
		if (largeTempFile != null) largeTempFile.delete();
	}

	@Test
	public void http2LargeRequestBodyReceivesWindowUpdate() throws Exception {
		byte[] payload = new byte[128 * 1024];
		Arrays.fill(payload, (byte) 'X');
		try (HttpClient client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.connectTimeout(Duration.ofSeconds(5))
				.build()) {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + plainPort + "/echo-len"))
					.timeout(Duration.ofSeconds(10))
					.POST(BodyPublishers.ofByteArray(payload))
					.build();
			java.net.http.HttpResponse<String> resp = client.send(req, BodyHandlers.ofString());
			assertEquals(200, resp.statusCode());
			assertEquals(String.valueOf(payload.length), resp.body());
		}
	}

	@Test
	public void http1SplitBodyStartingWithHttp2PrefaceNotHijacked() throws Exception {
		String[] bodies = { "P", "PRI", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n" };
		for (String body : bodies) {
			try (Socket s = new Socket("127.0.0.1", plainPort)) {
				s.setSoTimeout(5000);
				OutputStream out = s.getOutputStream();
				String headers = "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: "
						+ body.length() + "\r\nConnection: close\r\n\r\n";
				out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
				out.flush();
				Thread.sleep(30);
				out.write(body.getBytes(StandardCharsets.ISO_8859_1));
				out.flush();

				String response = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
				assertTrue("expected 200 OK for body=" + body + ", got: " + response, response.startsWith("HTTP/1.1 200 OK"));
				int bodyStart = response.indexOf("\r\n\r\n") + 4;
				assertEquals(body, response.substring(bodyStart));
			}
		}
	}

	@Test
	public void http2CorsVaryDoesNotRaceAndSetsVaryOrigin() throws Exception {
		try (HttpClient client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.connectTimeout(Duration.ofSeconds(5))
				.build()) {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + plainPort + "/cors"))
					.header("Origin", "https://example.test")
					.timeout(Duration.ofSeconds(5))
					.GET()
					.build();
			java.net.http.HttpResponse<String> resp = client.send(req, BodyHandlers.ofString());
			assertEquals(200, resp.statusCode());
			assertEquals("cors-ok", resp.body());
			assertTrue(resp.headers().firstValue("vary").orElse("").contains("Origin"));
		}
	}

	@Test
	public void http2FramesCoalescedAfterGoawayDoNotCrashLoop() throws Exception {
		try (Socket s = new Socket("127.0.0.1", plainPort)) {
			s.setSoTimeout(3000);
			OutputStream out = s.getOutputStream();
			byte[] preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
			byte[] goaway = new byte[] {
				0, 0, 8, 7, 0, 0, 0, 0, 0,
				0, 0, 0, 0, 0, 0, 0, 0
			};
			byte[] trailingPing = new byte[] {
				0, 0, 8, 6, 0, 0, 0, 0, 0,
				1, 2, 3, 4, 5, 6, 7, 8
			};
			ByteArrayOutputStream combined = new ByteArrayOutputStream();
			combined.write(preface);
			combined.write(goaway);
			combined.write(trailingPing);
			out.write(combined.toByteArray());
			out.flush();
			s.getInputStream().readAllBytes();
		}

		try (Socket s = new Socket("127.0.0.1", plainPort)) {
			s.setSoTimeout(3000);
			s.getOutputStream().write("GET /ping HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
			s.getOutputStream().flush();
			String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
			assertTrue(resp.startsWith("HTTP/1.1 200 OK"));
			assertTrue(resp.endsWith("pong"));
		}
	}

	@Test
	public void tlsWriteFileArrivesByteForByteComplete() throws Exception {
		try (SSLSocket s = (SSLSocket) trustAllFactory.createSocket("127.0.0.1", tlsPort)) {
			s.setSoTimeout(10000);
			s.startHandshake();
			OutputStream out = s.getOutputStream();
			out.write("GET /file HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
			out.flush();
			InputStream in = s.getInputStream();
			byte[] all = in.readAllBytes();
			int bodyStart = -1;
			for (int i = 0; i <= all.length - 4; i++) {
				if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
					bodyStart = i + 4;
					break;
				}
			}
			assertTrue("missing header terminator", bodyStart > 0);
			byte[] actualBody = Arrays.copyOfRange(all, bodyStart, all.length);
			assertArrayEquals(largeFileBytes, actualBody);
		}
	}

	@Test
	public void ioLoopExitsCleanlyOnClosedSelector() throws Exception {
		IOLoop loop = new IOLoop();
		AtomicReference<Throwable> uncaught = new AtomicReference<>();
		Thread t = Thread.ofPlatform().daemon().name("p0-closed-selector-test").start(() -> {
			try {
				loop.start();
			} catch (Throwable ex) {
				uncaught.set(ex);
			}
		});
		Thread.sleep(50);
		loop.dispose();
		t.join(2000);
		assertFalse("IOLoop thread did not exit", t.isAlive());
		assertNull("unexpected exception from IOLoop", uncaught.get());
	}
}
