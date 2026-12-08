package com.rapportai.core.kb;

/** One search result: the whole policy document plus its ts_rank score (higher is better). */
public record KbSearchHit(String slug, String title, String body, double score) {
}
