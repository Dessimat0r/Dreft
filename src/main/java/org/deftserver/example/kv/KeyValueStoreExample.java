package org.deftserver.example.kv;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.deftserver.io.IOLoop;
import org.deftserver.web.Application;
import org.deftserver.web.AsyncResult;
import org.deftserver.web.Asynchronous;
import org.deftserver.web.HttpServer;
import org.deftserver.web.handler.RequestHandler;
import org.deftserver.web.http.HttpRequest;
import org.deftserver.web.http.HttpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Example tying the {@link KeyValueStore} together with a Dreft server. Demonstration code, not part
 *  of the framework. */
public class KeyValueStoreExample {

	private final static Logger logger = LoggerFactory.getLogger(KeyValueStoreExample.class);
	private final static int PORT = 8080;
	
	private static class KeyValueStoreExampleRequestHandler extends RequestHandler {

		private final int port;
		
		/** Starts an embedded {@link KeyValueStore} and records its port. */
		public KeyValueStoreExampleRequestHandler() {
			KeyValueStore store = new KeyValueStore();
			store.start();
			port = store.getPort();
		}

		/** Asynchronously fetches a value from the store and writes it as the response. */
		@Override
		@Asynchronous
		public void get(HttpRequest request, final HttpResponse response) throws IOException {
			KeyValueStoreClient client = new KeyValueStoreClient(KeyValueStore.HOST, port);
			client.connect(new AsyncResult<Boolean>() {
				@Override
				public void onFailure(Throwable caught) {
					client.close();
					response.setStatusCode(502);
					response.write("Bad Gateway").finish();
				}

				@Override
				public void onSuccess(Boolean connected) {
					client.get("deft", new AsyncResult<String>() {
						@Override
						public void onFailure(Throwable caught) {
							client.close();
							response.setStatusCode(502);
							response.write("Bad Gateway").finish();
						}

						@Override
						public void onSuccess(String result) {
							client.close();
							response.write(result).finish();
						}
					});
				}
			});
		}
	}
	
	/** Starts a server exposing {@code /kv} backed by an embedded key-value store. */
	public static void main(String[] args) {
		Map<String, RequestHandler> handlers = new HashMap<String, RequestHandler>();
		handlers.put("/kv", new KeyValueStoreExampleRequestHandler());
		Application application = new Application(handlers);
		logger.debug("Starting up server on port: " + PORT);
		HttpServer server = new HttpServer(application);
		try {
			server.listen(PORT);
			IOLoop.INSTANCE.start();
		} catch (IOException e) {
			logger.error("Failed to start KeyValueStoreExample", e);
		}
	}

}
