package com.rapportai.automation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Values from the environment, then automation/stack.env. Existing environment variables win. */
final class StackConfig {

	private static final Map<String, String> FILE = load();

	private StackConfig() {
	}

	static String coreUrl() {
		return value("SUPPORT_CORE_URL", "http://127.0.0.1:8080");
	}

	static String serviceKey() {
		return required("SUPPORT_CORE_SERVICE_API_KEY");
	}

	static String dbPassword() {
		return required("SUPPORT_CORE_DB_PASSWORD");
	}

	static String jdbcUrl() {
		return "jdbc:postgresql://127.0.0.1:" + value("DB_PORT", "5433") + "/support_core";
	}

	private static String required(String key) {
		var found = value(key, "");
		if (found.isBlank()) {
			throw new IllegalStateException(key + " is not set. Source automation/stack.env.");
		}
		return found;
	}

	private static String value(String key, String fallback) {
		var fromEnv = System.getenv(key);
		if (fromEnv != null && !fromEnv.isBlank()) {
			return fromEnv;
		}
		return FILE.getOrDefault(key, fallback);
	}

	private static Map<String, String> load() {
		for (var path : List.of(Path.of("automation/stack.env"), Path.of("../stack.env"))) {
			if (Files.isRegularFile(path)) {
				return parse(path);
			}
		}
		return Map.of();
	}

	private static Map<String, String> parse(Path path) {
		try {
			var values = new HashMap<String, String>();
			for (var raw : Files.readAllLines(path)) {
				var line = raw.strip();
				if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) {
					continue;
				}
				var split = line.indexOf('=');
				values.put(line.substring(0, split), line.substring(split + 1));
			}
			return Map.copyOf(values);
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}
}
