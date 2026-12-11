package com.rapportai.core.common;

/**
 * The one path rule every filter uses. StrictPathFilter first refuses any path that could be
 * routed differently from how it reads (encoding, ;params, //, dot segments). After that the raw
 * request URI is the path Spring routes on, so a prefix check here means what it says.
 */
public final class ApiPaths {

	public static final String API_PREFIX = "/api/";

	/** Approve and reject: ApproverKeyFilter guards these, SessionCustomerFilter skips them. */
	public static final String APPROVER_PREFIX = "/api/v1/approvals/";

	private ApiPaths() {
	}

	/** True if the path reads exactly as it routes: no %-encoding, no ';', no '//', no '.' or '..' segment. */
	public static boolean isStrict(String rawPath) {
		if (rawPath == null || !rawPath.startsWith("/") || rawPath.indexOf('%') >= 0 || rawPath.indexOf(';') >= 0
				|| rawPath.contains("//")) {
			return false;
		}
		for (String segment : rawPath.split("/", -1)) {
			if (segment.equals(".") || segment.equals("..")) {
				return false;
			}
		}
		return true;
	}

	public static boolean isApi(String strictPath) {
		return strictPath.startsWith(API_PREFIX);
	}

	public static boolean isApproverPath(String strictPath) {
		return strictPath.startsWith(APPROVER_PREFIX);
	}
}
