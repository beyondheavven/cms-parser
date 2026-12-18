package com.vention.cmsparser;

public record DownloadPayload(
        String sha256,
        long sizeBytes,
        String contentType,
        String contentDisposition
) {

}