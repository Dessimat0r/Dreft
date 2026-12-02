package org.deftserver.web;

import java.io.FileInputStream;
import java.net.http.HttpClient;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class TestTlsSupport {

	public static final String KEYSTORE_PATH = "src/test/resources/keystore.p12";
	public static final String KEYSTORE_PASSWORD = "password";

	private TestTlsSupport() { }

	public static SSLContext createServerSslContext() throws Exception {
		KeyStore ks = KeyStore.getInstance("PKCS12");
		try (FileInputStream fis = new FileInputStream(KEYSTORE_PATH)) {
			ks.load(fis, KEYSTORE_PASSWORD.toCharArray());
		}
		KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
		kmf.init(ks, KEYSTORE_PASSWORD.toCharArray());
		SSLContext sslContext = SSLContext.getInstance("TLS");
		sslContext.init(kmf.getKeyManagers(), null, null);
		return sslContext;
	}

	public static SSLContext createTrustAllClientSslContext() throws Exception {
		SSLContext sslContext = SSLContext.getInstance("TLS");
		TrustManager[] trustAll = new TrustManager[] {
			new X509TrustManager() {
				@Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
				@Override public void checkClientTrusted(X509Certificate[] certs, String authType) { }
				@Override public void checkServerTrusted(X509Certificate[] certs, String authType) { }
			}
		};
		sslContext.init(null, trustAll, null);
		return sslContext;
	}

	public static HttpClient createTrustAllHttpClient() throws Exception {
		return HttpClient.newBuilder()
			.sslContext(createTrustAllClientSslContext())
			.build();
	}

	public static HttpClient createTrustAllHttpClient(HttpClient.Version version) throws Exception {
		return HttpClient.newBuilder()
			.version(version)
			.sslContext(createTrustAllClientSslContext())
			.build();
	}
}
