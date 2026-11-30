package com.rapportai.core.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Guards /api/**. The caller must prove it is agent-service (X-Service-Key) and name the session's
 * customer (X-Customer-Id). The customer ID is set by agent-service's tool layer from the ticket,
 * never by the model. Controllers read it only from the request attribute set here.
 */
@Component
public class SessionCustomerFilter extends OncePerRequestFilter {

	public static final String SERVICE_KEY_HEADER = "X-Service-Key";

	public static final String CUSTOMER_ID_HEADER = "X-Customer-Id";

	public static final String CUSTOMER_ID_ATTRIBUTE = "rapportai.sessionCustomerId";

	private final byte[] serviceKey;

	public SessionCustomerFilter(@Value("${support-core.service-api-key}") String serviceKey) {
		if (serviceKey == null || serviceKey.isBlank()) {
			throw new IllegalStateException("support-core.service-api-key must be set");
		}
		this.serviceKey = serviceKey.getBytes(StandardCharsets.UTF_8);
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !request.getRequestURI().startsWith("/api/");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		var presentedKey = request.getHeader(SERVICE_KEY_HEADER);
		// Constant-time comparison, so response timing doesn't reveal how much of the key matched.
		if (presentedKey == null
				|| !MessageDigest.isEqual(serviceKey, presentedKey.getBytes(StandardCharsets.UTF_8))) {
			unauthorized(response, "Missing or invalid service key.");
			return;
		}

		UUID customerId;
		try {
			customerId = UUID.fromString(request.getHeader(CUSTOMER_ID_HEADER));
		}
		catch (IllegalArgumentException | NullPointerException ex) {
			unauthorized(response, "Missing or malformed X-Customer-Id.");
			return;
		}

		request.setAttribute(CUSTOMER_ID_ATTRIBUTE, customerId);
		chain.doFilter(request, response);
	}

	private static void unauthorized(HttpServletResponse response, String detail) throws IOException {
		response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
		response.setContentType("application/problem+json");
		response.getWriter()
			.write("{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,\"detail\":\"" + detail + "\"}");
	}
}
