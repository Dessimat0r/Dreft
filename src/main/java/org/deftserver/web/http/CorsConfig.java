package org.deftserver.web.http;

import java.util.Arrays;
import java.util.List;

public class CorsConfig {

	private volatile List<String> allowedOrigins = List.of();
	private volatile List<String> allowedMethods = List.of();
	private volatile List<String> allowedHeaders = List.of();
	private volatile boolean allowCredentials = false;
	private volatile Long maxAge;

	public List<String> getAllowedOrigins() {
		return allowedOrigins;
	}

	public void setAllowedOrigins(String... origins) {
		this.allowedOrigins = origins == null ? List.of() : List.copyOf(Arrays.asList(origins));
	}

	public List<String> getAllowedMethods() {
		return allowedMethods;
	}

	public void setAllowedMethods(String... methods) {
		this.allowedMethods = methods == null ? List.of() : List.copyOf(Arrays.asList(methods));
	}

	public List<String> getAllowedHeaders() {
		return allowedHeaders;
	}

	public void setAllowedHeaders(String... headers) {
		this.allowedHeaders = headers == null ? List.of() : List.copyOf(Arrays.asList(headers));
	}

	public boolean isAllowCredentials() {
		return allowCredentials;
	}

	public void setAllowCredentials(boolean allowCredentials) {
		this.allowCredentials = allowCredentials;
	}

	public Long getMaxAge() {
		return maxAge;
	}

	public void setMaxAge(Long maxAge) {
		if (maxAge != null && maxAge < 0) {
			throw new IllegalArgumentException("maxAge must be non-negative");
		}
		this.maxAge = maxAge;
	}

	public boolean isOriginAllowed(String origin) {
		if (origin == null) return false;
		List<String> origins = allowedOrigins;
		if (origins.contains("*")) return true;
		return origins.contains(origin);
	}
}
