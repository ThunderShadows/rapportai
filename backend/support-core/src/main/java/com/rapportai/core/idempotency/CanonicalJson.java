package com.rapportai.core.idempotency;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.ObjectMapper;

/**
 * SHA-256 of a canonical JSON form of the validated request: object keys sorted, no whitespace,
 * no floating-point numbers (money is integer cents). String values are hashed exactly as given,
 * never trimmed or normalised, so "a" and "a " are different requests. Public so a write can
 * store the same hash it was keyed with (an approval binds the exact request that was approved).
 */
public final class CanonicalJson {

	private CanonicalJson() {
	}

	public static byte[] sha256(ObjectMapper mapper, Object request) {
		var out = new StringBuilder();
		write(mapper, mapper.convertValue(request, Object.class), out);
		try {
			return MessageDigest.getInstance("SHA-256").digest(out.toString().getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is not available", ex);
		}
	}

	private static void write(ObjectMapper mapper, Object value, StringBuilder out) {
		if (value instanceof Map<?, ?> map) {
			var sorted = new TreeMap<String, Object>();
			map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
			out.append('{');
			var first = true;
			for (var entry : sorted.entrySet()) {
				out.append(first ? "" : ",").append(mapper.writeValueAsString(entry.getKey())).append(':');
				write(mapper, entry.getValue(), out);
				first = false;
			}
			out.append('}');
		}
		else if (value instanceof List<?> list) {
			out.append('[');
			for (int i = 0; i < list.size(); i++) {
				out.append(i == 0 ? "" : ",");
				write(mapper, list.get(i), out);
			}
			out.append(']');
		}
		else if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
			throw new IllegalArgumentException("Floating-point values are not allowed in a write request; use integer cents.");
		}
		else {
			out.append(mapper.writeValueAsString(value)); // string, integer, boolean or null
		}
	}
}
