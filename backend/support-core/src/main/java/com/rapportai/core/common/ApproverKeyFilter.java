package com.rapportai.core.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Guards approve and reject (/api/v1/approvals/**). The caller must hold the approver key, which
 * agent-service never has, so the agent cannot approve its own requests. X-Approver-Id names the
 * person; in Phase A it is not verified (anyone with the key can claim any id). These paths take no
 * customer: SessionCustomerFilter skips them.
 */
@Component
public class ApproverKeyFilter extends OncePerRequestFilter {

	public static final String APPROVER_KEY_HEADER = "X-Approver-Key";

	public static final String APPROVER_ID_HEADER = "X-Approver-Id";

	public static final String APPROVER_ID_ATTRIBUTE = "rapportai.approverId";

	public static final int MAX_APPROVER_ID_CHARS = 128;

	private final byte[] serviceKey;

	private final byte[] approverKey;

	public ApproverKeyFilter(@Value("${support-core.service-api-key}") String serviceKey,
			@Value("${support-core.approver-api-key}") String approverKey) {
		if (approverKey == null || approverKey.isBlank()) {
			throw new IllegalStateException("support-core.approver-api-key must be set");
		}
		this.serviceKey = bytes(serviceKey == null ? "" : serviceKey);
		this.approverKey = bytes(approverKey);
		if (MessageDigest.isEqual(this.serviceKey, this.approverKey)) {
			throw new IllegalStateException(
					"support-core.approver-api-key must differ from support-core.service-api-key");
		}
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !ApiPaths.isApproverPath(request.getRequestURI()); // same rule as SessionCustomerFilter
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		var presented = request.getHeader(APPROVER_KEY_HEADER);
		if (presented == null) {
			// The agent's own key is valid elsewhere, but never for deciding: 403, not 401.
			if (matches(serviceKey, request.getHeader(SessionCustomerFilter.SERVICE_KEY_HEADER))) {
				problem(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden",
						"The service key cannot approve or reject.");
				return;
			}
			problem(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Missing or invalid approver key.");
			return;
		}
		if (!matches(approverKey, presented)) {
			problem(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Missing or invalid approver key.");
			return;
		}

		var approverId = request.getHeader(APPROVER_ID_HEADER);
		if (approverId == null || approverId.isBlank()
				|| approverId.codePointCount(0, approverId.length()) > MAX_APPROVER_ID_CHARS) {
			problem(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized",
					"X-Approver-Id must be non-blank and at most " + MAX_APPROVER_ID_CHARS + " characters.");
			return;
		}

		request.setAttribute(APPROVER_ID_ATTRIBUTE, approverId);
		chain.doFilter(request, response);
	}

	/** Constant-time, so response timing doesn't reveal how much of a key matched. */
	private static boolean matches(byte[] expected, String presented) {
		return presented != null && MessageDigest.isEqual(expected, bytes(presented));
	}

	private static byte[] bytes(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	private static void problem(HttpServletResponse response, int status, String title, String detail)
			throws IOException {
		response.setStatus(status);
		response.setContentType("application/problem+json");
		response.getWriter()
			.write("{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status + ",\"detail\":\""
					+ detail + "\"}");
	}
}
