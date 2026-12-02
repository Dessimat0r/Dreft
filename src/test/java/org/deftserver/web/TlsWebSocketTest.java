package org.deftserver.web;

import static org.junit.Assert.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;

import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.handler.WebSocketHandler;
import org.deftserver.web.http.WebSocketConnection;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Regression for the wss:// (WebSocket over TLS) read path. The plaintext ws:// tests never exercised
 * the SSL branch of handleWebSocketRead, which double-flipped the unwrap() result and silently dropped
 * every decrypted frame. This test upgrades over TLS and round-trips messages of varying sizes.
 */
public class TlsWebSocketTest {

	private static HttpServer server;
	private static int PORT;

	private static class EchoWs extends WebSocketHandler {
		@Override public void onOpen(WebSocketConnection c) { }
		@Override public void onMessage(WebSocketConnection c, String m) { c.write("echo:" + m); }
		@Override public void onClose(WebSocketConnection c) { }
	}

	@BeforeClass
	public static void setUp() throws Exception {
		Map<String, RequestHandler> handlers = new HashMap<>();
		handlers.put("/ws", new EchoWs());
		Application application = new Application(handlers);

		SSLContext sslContext = TestTlsSupport.createServerSslContext();

		server = new HttpServer(application);
		server.enableSSL(sslContext);
		server.bind(0);
		PORT = server.getPort();
		server.start(1);
		TestServerSupport.awaitTlsListening(PORT, TestTlsSupport.createTrustAllClientSslContext());
	}

	@AfterClass
	public static void tearDown() throws Exception {
		if (server != null) server.stop();
	}

	@Test
	public void wssEchoRoundTripsMessages() throws Exception {
		try (HttpClient client = TestTlsSupport.createTrustAllHttpClient()) {
			final java.util.List<String> received = new java.util.concurrent.CopyOnWriteArrayList<>();
			final CompletableFuture<Void> got3 = new CompletableFuture<>();

			WebSocket.Listener listener = new WebSocket.Listener() {
				private final StringBuilder buf = new StringBuilder();
				@Override public void onOpen(WebSocket ws) { ws.request(1); }
				@Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
					buf.append(data);
					if (last) {
						received.add(buf.toString());
						buf.setLength(0);
						if (received.size() >= 3) got3.complete(null);
					}
					ws.request(1);
					return null;
				}
			};

			WebSocket ws = client.newWebSocketBuilder()
					.buildAsync(URI.create("wss://localhost:" + PORT + "/ws"), listener)
					.get(5, TimeUnit.SECONDS);

			ws.sendText("hello", true).get(5, TimeUnit.SECONDS);
			ws.sendText("a second, slightly longer message", true).get(5, TimeUnit.SECONDS);
			String big = "x".repeat(40_000);
			ws.sendText(big, true).get(5, TimeUnit.SECONDS);

			got3.get(8, TimeUnit.SECONDS);
			assertEquals("echo:hello", received.get(0));
			assertEquals("echo:a second, slightly longer message", received.get(1));
			assertEquals("echo:" + big, received.get(2));

			ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(5, TimeUnit.SECONDS);
		}
	}
}
