package com.dpl.navnotam.ingest;

/**
 * What happened to one uploaded file. {@code mapLayer} says whether the GeoServer map layer already shows
 * the stored shapes: UPDATED, PENDING (it will, once GeoServer is reachable) or OFF (GeoServer not used).
 */
public record IngestResult(
        String filename,
        Status status,
        String message,
        Long documentId,
        int found,
        int created,
        int updated,
        int duplicates,
        String mapLayer) {

    public enum Status { INGESTED, DUPLICATE_FILE, NO_WARNINGS, NO_TEXT, UNSUPPORTED, FAILED }

    public IngestResult(String filename, Status status, String message, Long documentId, int found, int created, int updated, int duplicates) {
        this(filename, status, message, documentId, found, created, updated, duplicates, null);
    }

    public IngestResult withMapLayer(String layer) {
        return new IngestResult(filename, status, message, documentId, found, created, updated, duplicates, layer);
    }

    static IngestResult problem(String filename, Status status, String message) {
        return new IngestResult(filename, status, message, null, 0, 0, 0, 0);
    }
}
