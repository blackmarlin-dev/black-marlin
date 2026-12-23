package dev.blackmarlin.openapi.app;

import dev.blackmarlin.annotations.ErrorStatus;

@ErrorStatus(404)
public class ArchiveMissing extends RuntimeException {
}
