package org.deftserver.web;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.http.Cookie;
import org.deftserver.web.http.HttpRequest;
import org.deftserver.web.http.HttpResponse;
import org.deftserver.web.http.http2.Hpack;
import org.deftserver.web.http.http2.Http2Frame;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

public class P1RegressionTest {

	private static HttpServer server;
	private static int port;
	private static Path tempStaticDir;
	private static File largeFile;
	private static byte[] largeFileBytes;

	@BeforeClass
	public static void setUp() throws Exception {
		tempStaticDir = Files.createTempDirectory("dreft-p1-static-");
		Path subDir = Files.createDirectory(tempStaticDir.resolve("subdir"));
		Files.writeString(subDir.resolve("hello.txt"), "hello", StandardCharsets.UTF_8);

		largeFileBytes = new byte[200 * 1024];
		for (int i = 0; i < largeFileBytes.length; i++) {
			largeFileBytes[i] = (byte) ('a' + (i % 26));
		}
		largeFile = tempStaticDir.resolve("large.bin").toFile();
		try (FileOutputStream fos = new FileOutputStream(largeFile)) {
			fos.write(largeFileBytes);
		}

		Map<String, RequestHandler> handlers = new HashMap<>();
		handlers.put("/json", new RequestHandler() {
			@Override
			public void post(HttpRequest request, HttpResponse response) {
				response.setHeader("Content-Type", "application/json");
				response.write(request.getBody() != null ? request.getBody() : "");
			}
		});
		handlers.put("/cookies", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				String cookie = request.getHeader("cookie");
				response.setHeader("Content-Type", "text/plain");
				response.write(cookie != null ? cookie : "");
			}
		});
		handlers.put("/h2file", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.setHeader("Content-Type", "application/octet-stream");
				response.write(largeFile);
			}
		});
		handlers.put("/ping", new RequestHandler() {
			@Override
			public void get(HttpRequest request, HttpResponse response) {
				response.write("pong");
			}
		});

		Application app = new Application(handlers);
		app.setStaticContentDir(tempStaticDir.toAbsolutePath().toString());
		server = new HttpServer(app);
		server.bind(0);
		port = server.getPort();
		server.start(1);
		TestServerSupport.awaitListening(port);
	}

	@AfterClass
	public static void tearDown() throws Exception {
		if (server != null) server.stop();
		if (tempStaticDir != null) {
			try (var walk = Files.walk(tempStaticDir)) {
				walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
			}
		}
	}

	@Test
	public void jsonPostWithEqualsAndPercentIsNotRejected() throws Exception {
		String payload = "{\"formula\":\"x=100%\",\"other\":\"a=1&b=%ZZ\"}";
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + port + "/json"))
					.header("Content-Type", "application/json")
					.POST(BodyPublishers.ofString(payload))
					.build();
			java.net.http.HttpResponse<String> resp = client.send(req, BodyHandlers.ofString());
			assertEquals(200, resp.statusCode());
			assertEquals(payload, resp.body());
		}
	}

	@Test
	public void requestLineLeadingSpaceAndInvalidTrailersRejected() throws Exception {
		String leadingSpace = " GET /ping HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
		assertTrue(sendRawHttp(leadingSpace).startsWith("HTTP/1.1 400"));

		String obsFoldTrailer = "POST /json HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n0\r\n X-Fold: bad\r\n\r\n";
		assertTrue(sendRawHttp(obsFoldTrailer).startsWith("HTTP/1.1 400"));

		String ctlTrailer = "POST /json HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n0\r\nX-Ctl: a\u0007b\r\n\r\n";
		assertTrue(sendRawHttp(ctlTrailer).startsWith("HTTP/1.1 400"));
	}

	@Test
	public void staticMissingFileReturns404AndDirectoryReturns403ForGetAndHead() throws Exception {
		String base = tempStaticDir.toAbsolutePath().toString();
		String missingPath = base + "/does-not-exist.txt";
		String dirPath = base + "/subdir";

		assertTrue(sendRawHttp("GET " + missingPath + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 404"));
		assertTrue(sendRawHttp("HEAD " + missingPath + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 404"));
		assertTrue(sendRawHttp("GET " + dirPath + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 403"));
		assertTrue(sendRawHttp("HEAD " + dirPath + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 403"));
	}

	@Test
	public void http2SplitCookieHeadersAreMergedWithSemicolonSpace() throws Exception {
		try (Socket s = new Socket("127.0.0.1", port)) {
			s.setSoTimeout(5000);
			OutputStream out = s.getOutputStream();
			out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_SETTINGS, 0, 0, new byte[] {
				0, 1, 0, 0, 0, 0
			}));
			Hpack.Writer writer = new Hpack.Writer(0);
			ByteArrayOutputStream hb = new ByteArrayOutputStream();
			List<Hpack.HeaderField> reqHeaders = List.of(
				new Hpack.HeaderField(":method", "GET"),
				new Hpack.HeaderField(":scheme", "http"),
				new Hpack.HeaderField(":path", "/cookies"),
				new Hpack.HeaderField(":authority", "localhost"),
				new Hpack.HeaderField("cookie", "a=1"),
				new Hpack.HeaderField("cookie", "b=2")
			);
			writer.writeHeaders(hb, reqHeaders);
			out.write(Http2Frame.toBytes(Http2Frame.TYPE_HEADERS,
					Http2Frame.FLAG_END_HEADERS | Http2Frame.FLAG_END_STREAM, 1, hb.toByteArray()));
			out.flush();

			InputStream in = s.getInputStream();
			Hpack.Reader reader = new Hpack.Reader(0);
			ByteArrayOutputStream body = new ByteArrayOutputStream();
			boolean gotEndStream = false;
			while (!gotEndStream) {
				byte[] hdr = in.readNBytes(9);
				assertEquals(9, hdr.length);
				int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
				int type = hdr[3] & 0xFF;
				int flags = hdr[4] & 0xFF;
				int streamId = ((hdr[5] & 0x7F) << 24) | ((hdr[6] & 0xFF) << 16) | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
				byte[] payload = in.readNBytes(len);
				if (type == Http2Frame.TYPE_HEADERS && streamId == 1) {
					reader.readHeaders(ByteBuffer.wrap(payload));
				} else if (type == Http2Frame.TYPE_DATA && streamId == 1) {
					body.write(payload);
					if ((flags & Http2Frame.FLAG_END_STREAM) != 0) {
						gotEndStream = true;
					}
				}
			}
			assertEquals("a=1; b=2", body.toString(StandardCharsets.UTF_8));
		}
	}

	@Test
	public void http2WriteFileStreamsLargeFileOverFlowControl() throws Exception {
		try (HttpClient client = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				.connectTimeout(Duration.ofSeconds(5))
				.build()) {
			java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
					.uri(URI.create("http://127.0.0.1:" + port + "/h2file"))
					.timeout(Duration.ofSeconds(10))
					.GET()
					.build();
			java.net.http.HttpResponse<byte[]> resp = client.send(req, BodyHandlers.ofByteArray());
			assertEquals(200, resp.statusCode());
			assertArrayEquals(largeFileBytes, resp.body());
		}
	}

	@Test
	public void hpackHeaderFieldUsesUtf8LengthAndRejectsDecodedExpansionOver64KiB() throws Exception {
		Hpack.HeaderField utf8Field = new Hpack.HeaderField("x-utf8", "\u00e9");
		assertEquals(6 + 2 + 32, utf8Field.size);

		Hpack.Writer writer = new Hpack.Writer(4096);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		String bigVal = "A".repeat(2000);
		List<Hpack.HeaderField> headers = new ArrayList<>();
		for (int i = 0; i < 40; i++) {
			headers.add(new Hpack.HeaderField("x-big", bigVal));
		}
		writer.writeHeaders(out, headers);

		Hpack.Reader reader = new Hpack.Reader(4096);
		try {
			reader.readHeaders(ByteBuffer.wrap(out.toByteArray()));
			fail("Expected IOException for decoded header block > 64 KiB");
		} catch (IOException expected) {
			assertTrue(expected.getMessage().contains("64 KiB"));
		}
	}

	@Test
	public void cookieRejectsEqualsSpaceAndNonAscii() {
		String[][] invalid = {
			{ "a=b", "1" },
			{ "a b", "1" },
			{ "a", "val\u0100" },
			{ "a", "val\u007f" }
		};
		for (String[] pair : invalid) {
			try {
				new Cookie(pair[0], pair[1]);
				fail("Expected IllegalArgumentException for " + pair[0] + "=" + pair[1]);
			} catch (IllegalArgumentException expected) {
			}
		}
	}

	private String sendRawHttp(String raw) throws Exception {
		try (Socket s = new Socket("127.0.0.1", port)) {
			s.setSoTimeout(5000);
			s.getOutputStream().write(raw.getBytes(StandardCharsets.ISO_8859_1));
			s.getOutputStream().flush();
			return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
		}
	}
}
