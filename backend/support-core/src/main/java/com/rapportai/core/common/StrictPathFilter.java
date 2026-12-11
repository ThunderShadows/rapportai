package com.rapportai.core.common;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Runs before the auth filters and refuses (400) any path that Spring could route differently
 * from how it reads, for example /api/v1/%61pprovals or /api/v1/approvals;x=1. Without this a
 * request could skip a filter's prefix check yet still reach the route behind it.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StrictPathFilter extends OncePerRequestFilter {

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (!ApiPaths.isStrict(request.getRequestURI())) {
			response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
			response.setContentType("application/problem+json");
			response.getWriter()
				.write("{\"type\":\"about:blank\",\"title\":\"Bad Request\",\"status\":400,"
						+ "\"detail\":\"Encoded characters, ';', '//' and dot segments are not allowed in the path.\"}");
			return;
		}
		chain.doFilter(request, response);
	}
}
