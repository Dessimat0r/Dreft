package org.deftserver.web;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class TestTlsSupport {

	public static final String KEYSTORE_PATH = "target/test-keystore.p12";
	public static final String KEYSTORE_PASSWORD = "password";

	private TestTlsSupport() { }

	public static synchronized void ensureKeystore() throws Exception {
		File target = new File(KEYSTORE_PATH);
		if (target.isFile()) {
			return;
		}
		Path dir = target.getAbsoluteFile().getParentFile().toPath();
		Files.createDirectories(dir);
		Path tmp = Files.createTempFile(dir, "test-keystore", ".p12");
		Files.delete(tmp);
		String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
		Process p = new ProcessBuilder(keytool, "-genkeypair", "-alias", "deft", "-keyalg", "RSA", "-keysize", "2048",
				"-validity", "3650", "-dname", "CN=localhost, OU=Deft, O=DeftServer",
				"-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
				"-keystore", tmp.toString(), "-storepass", KEYSTORE_PASSWORD, "-keypass", KEYSTORE_PASSWORD)
			.redirectErrorStream(true).start();
		byte[] out = p.getInputStream().readAllBytes();
		if (p.waitFor() != 0) {
			throw new IOException("keytool failed to generate the test keystore: " + new String(out));
		}
		Files.move(tmp, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

	public static SSLContext createServerSslContext() throws Exception {
		ensureKeystore();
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
