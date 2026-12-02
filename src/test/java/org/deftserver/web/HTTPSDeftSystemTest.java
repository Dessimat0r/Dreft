package org.deftserver.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.SSLContext;

import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.http.HttpRequest;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

public class HTTPSDeftSystemTest {

	private static int PORT;
	private static HttpServer server;

	public static class HelloWorldRequestHandler extends RequestHandler {
		@Override
		public void get(HttpRequest request, org.deftserver.web.http.HttpResponse response) {
			response.write("Hello Secure World!");
		}
	}

	@BeforeClass
	public static void setup() throws Exception {
		Map<String, RequestHandler> reqHandlers = new HashMap<>();
		reqHandlers.put("/", new HelloWorldRequestHandler());
		Application application = new Application(reqHandlers);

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
		if (server != null) {
			server.stop();
		}
	}

	@Test
	public void testHTTPSGetRequest() throws Exception {
		try (HttpClient httpclient = TestTlsSupport.createTrustAllHttpClient()) {
			java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
				.uri(URI.create("https://localhost:" + PORT + "/"))
				.GET()
				.build();
			HttpResponse<String> response = httpclient.send(request, HttpResponse.BodyHandlers.ofString());
			assertEquals(200, response.statusCode());
			assertEquals("Hello Secure World!", response.body());
		}
	}
}
